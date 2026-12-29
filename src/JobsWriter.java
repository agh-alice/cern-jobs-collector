import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes the changes into the table, in a thread of its own, oldest first. Whatever the database does, it tries again, for
 * ever: the collector inherited from 2022 stops after one refused login.
 *
 * A change leaves the queue when it is committed. What was committed in the last five minutes is written once more after
 * the connection has broken: an asynchronous replica that takes over may not have had it yet. A repeat changes nothing.
 *
 * CERN's counts of jobs are written over the same connection, once a minute and only when no full batch of changes waits:
 * whatever becomes of that, the changes go on. So it is with job_info, which goes with the changes and has its own way back
 * if it fails: JobInfo.
 */
final class JobsWriter {
    private static final int BATCH = 5000;
    private static final double EVERY = 1;
    private static final double LONGEST_WAIT = 10;
    private static final double REMEMBER = 300;
    private static final int MOST_REMEMBERED = 200_000;
    /** How often the table is asked for its newest change, which also tells whether it can be reached. */
    private static final double ASK = 10;
    private static final double DROP = 3600;
    /** At the end: what was committed within this time is trusted only if the database answers once more. */
    private static final double LATELY = 60;
    /** So long one call may take. A write into a dead connection can hang in the kernel for a quarter of an hour. */
    private static final double STUCK = 60;
    /** A batch of so many of which none goes in is the table's fault, not the rows'. */
    private static final int ALL_OF_THEM = 10;
    /** So long after a past what it could not name is looked for: the other collector has written it by then. */
    private static final double SETTLED = 10;
    private static final int PORTION = 1000;
    private static final int MOST_LOOKED_FOR = 100_000;
    private static final double COUNTS_EVERY = 60;

    /** A change that is known to have happened, by its job and time, but not what it was. */
    private static final class Unnamed {
        final long job;
        final long time;
        final long since = System.nanoTime();

        Unnamed(long job, long time) {
            this.job = job;
            this.time = time;
        }
    }

    private static final class Written {
        final List<Changes.Change> changes;
        final long at = System.nanoTime();

        Written(List<Changes.Change> changes) {
            this.changes = changes;
        }
    }

    private final Changes changes;
    private final JobStatusTable table;
    private final CollectorMetrics metrics;
    private final int keepDays;
    private final JobCounts counts; // null: switched off
    private final CollectorPaths paths;
    private final JobCountsTable countsTable = new JobCountsTable();
    private long countsAt = System.nanoTime();
    private String countsSaid = "";
    private final ArrayDeque<Written> recent = new ArrayDeque<>();
    private final ArrayDeque<Unnamed> unnamed = new ArrayDeque<>(); // guarded by itself
    private int remembered; // changes in recent
    private long askedAt;
    private long dropAt = System.nanoTime();
    private volatile long newest = -1; // of the table, milliseconds; 0: it is empty; -1: not asked yet
    private volatile boolean owes; // the connection has broken and something is to be written again
    private volatile boolean finishing;
    private volatile long confirmed = System.nanoTime(); // when everything was last found in order
    private volatile long committedAt = System.nanoTime() - Time.nanos(LATELY);

    JobsWriter(Changes changes, JobStatusTable table, CollectorMetrics metrics, int keepDays, JobCounts counts, CollectorPaths paths) {
        this.changes = changes;
        this.table = table;
        this.metrics = metrics;
        this.keepDays = keepDays;
        this.counts = counts;
        this.paths = paths;
    }

    /** Never returns. */
    void run() throws InterruptedException {
        boolean broke = false;
        String said = "";
        for (double wait = 1;;) {
            Pulse.beat();
            paths.tell(); // here, so that it is told while the database is away, too
            long began = System.nanoTime();
            long step = began; // when what is tried now began: for a path of its failure, where it has no span of its own
            try {
                if (broke) writeAgain();
                broke = false;
                owes = false;
                // Before anything is written: what is there now was there before us.
                if (newest < 0 || System.nanoTime() - askedAt >= Time.nanos(ASK)) {
                    step = System.nanoTime();
                    ask();
                }
                List<Changes.Change> batch = changes.head(BATCH);
                if (!batch.isEmpty()) {
                    paths.taken(batch);
                    write(batch, true);
                    paths.written(); // before done(): from then on the program may end, and the span with it
                    changes.done(batch.size());
                }
                step = System.nanoTime();
                if (batch.size() < BATCH) lookForUnnamed(); // caught up: what came before is in the table
                if (finishing) {
                    step = System.nanoTime();
                    if (committedLately()) ask(); // the connection has to answer once more
                    confirmed = began;
                }
                if (keepDays > 0 && System.nanoTime() - dropAt >= 0) {
                    step = System.nanoTime();
                    int dropped = table.dropOlderThan(keepDays);
                    metrics.partitionsDropped(dropped);
                    paths.partitionsDropped(dropped, step);
                    dropAt = System.nanoTime() + Time.nanos(DROP);
                }
                if (!said.isEmpty()) Log.line("the database takes rows again");
                said = "";
                wait = 1;
                // The changes first, always: not while a full batch of them waits, nor on the way to the end.
                if (batch.size() < BATCH && !finishing) {
                    if (table.owedDue()) { // asked once, so that what is done and what a path says of it go together
                        paths.owing();
                        table.writeOwed(); // what job_info is still owed, a portion at a time
                        paths.owed();
                    }
                    writeCounts();
                }
                // A full batch means there is more: at once.
                if (batch.size() < BATCH) changes.await(BATCH, Time.nanos(EVERY));
            } catch (SQLException e) {
                table.close();
                broke = true;
                owes = !recent.isEmpty();
                metrics.writeFailed();
                paths.failed(e, step);
                String answer = String.valueOf(Log.said(e));
                if (!answer.equals(said)) {
                    said = answer;
                    Log.line("the database takes no rows, trying again: %s", said);
                }
                pause(finishing ? 1 : wait);
                wait = Math.min(LONGEST_WAIT, wait * 2);
            }
        }
    }

    /**
     * At most one batch of counts, once a minute, or a second later if there are more. What fails here is the counts'
     * alone: it is counted and said, and what is not written stays for the next time. A connection that has broken is left
     * broken, for the changes to see.
     */
    private void writeCounts() {
        if (counts == null || System.nanoTime() - countsAt < 0) return;
        countsAt = System.nanoTime() + Time.nanos(COUNTS_EVERY);
        Pulse.beat();
        long began = System.nanoTime();
        try {
            table.use(countsTable::create); // also with nothing to write yet: whoever reads finds it
            List<JobCounts.Row> batch = counts.head(BATCH);
            if (!batch.isEmpty()) {
                paths.counting();
                writeCounts(batch);
                counts.done(batch.size());
                if (!counts.head(1).isEmpty()) countsAt = System.nanoTime() + Time.nanos(EVERY);
            }
            if (!countsSaid.isEmpty()) Log.line("the database takes counts again");
            countsSaid = "";
        } catch (SQLException | RuntimeException e) {
            countsTable.forget();
            metrics.countsWriteFailed();
            paths.countsFailed(e, began);
            String answer = e instanceof SQLException ? String.valueOf(Log.said((SQLException) e)) : Log.sort(e);
            if (!answer.equals(countsSaid)) Log.line("the database takes no counts, trying again in a minute: %s", answer);
            countsSaid = answer;
        }
    }

    private void writeCounts(List<JobCounts.Row> batch) throws SQLException {
        Map<JobCounts.Row, String> refused = new LinkedHashMap<>();
        int added = countsTable.write(table, batch, refused);
        for (String row : refused.values()) Log.line("the database refuses the counts of %s", row);
        metrics.countsRefused("by_database", refused.size());
        metrics.countsWrote(added, batch.size() - added - refused.size());
        paths.counted(added, batch.size() - added - refused.size(), refused.size());
        for (JobCounts.Row row : batch) if (!refused.containsKey(row)) metrics.countsInTable(row.ofAllJobs, row.time);
    }

    /** The end wakes it: it does not sit out its wait then. */
    private void pause(double seconds) throws InterruptedException {
        boolean was = finishing;
        long end = System.nanoTime() + Time.nanos(seconds);
        for (long left; finishing == was && (left = end - System.nanoTime()) > 0;) Pulse.sleep(Math.min(left, Time.nanos(0.1)));
    }

    /** Jobs and times of changes that could not be named, to be looked for in the table. */
    void lookFor(List<long[]> changesOfAPast) {
        synchronized (unnamed) {
            for (long[] jobAndTime : changesOfAPast) {
                if (unnamed.size() < MOST_LOOKED_FOR) unnamed.add(new Unnamed(jobAndTime[0], jobAndTime[1]));
                else metrics.unresolved(1);
            }
        }
    }

    /**
     * What a past could not name is no loss if the table has it, from the other collector or from before. What it does not
     * have happened and is missing: counted, and told.
     */
    private void lookForUnnamed() throws SQLException {
        long missing = 0;
        long first = Long.MAX_VALUE;
        long last = Long.MIN_VALUE;
        while (true) {
            List<long[]> portion = new ArrayList<>();
            synchronized (unnamed) {
                for (Unnamed u : unnamed) {
                    if (portion.size() == PORTION || System.nanoTime() - u.since < Time.nanos(SETTLED)) break;
                    portion.add(new long[] {u.job, u.time});
                }
            }
            if (portion.isEmpty()) break;
            Pulse.beat();
            for (long time : table.missing(portion)) {
                missing++;
                first = Math.min(first, time);
                last = Math.max(last, time);
            }
            synchronized (unnamed) {
                for (int i = 0; i < portion.size(); i++) unnamed.poll();
            }
        }
        if (missing == 0) return;
        metrics.unresolved(missing);
        Log.line("%d changes from %s to %s are lost: the past has them, but not which status is whose, and the table lacks them", missing,
                Instant.ofEpochMilli(first), Instant.ofEpochMilli(last));
    }

    private void ask() throws SQLException {
        newest = table.newest();
        askedAt = System.nanoTime();
        metrics.reached();
    }

    /** The newest change in the table, whoever has written it; 0 if it is empty, -1 before the first answer. */
    long newestInTable() {
        return newest;
    }

    /** From now on, or no more: the end is near, so everything is to be written and the database to be asked once more. */
    void finish(boolean near) {
        finishing = near;
    }

    /**
     * Whether nothing would be lost if the program ended: nothing waits, nothing is to be written again, and what was
     * committed lately is known to be there, because the database has answered since `since`.
     */
    boolean finishedSince(long since) {
        return changes.waiting() == 0 && !owes && (!committedLately() || confirmed - since >= 0);
    }

    private boolean committedLately() {
        return System.nanoTime() - committedAt < Time.nanos(LATELY);
    }

    /** To be called by another thread, often. */
    void breakOffIfStuck() {
        table.breakOffAfter(Time.nanos(STUCK));
    }

    private void writeAgain() throws SQLException {
        if (recent.isEmpty()) return;
        paths.again();
        int again = 0;
        int missing = 0;
        for (Written w : recent) {
            again += w.changes.size();
            missing += write(w.changes, false);
        }
        paths.writtenAgain(again, missing);
        Log.line("written again after the break: %d changes, %d of their rows had been missing", again, missing);
    }

    /**
     * Writes a batch. If the database refuses a row for what is in it, the batch is halved until that one is found; the
     * others are written, and that one is counted. If it refuses every one of a batch, nothing is given up.
     *
     * @return how many rows are new
     */
    private int write(List<Changes.Change> batch, boolean first) throws SQLException {
        Search search = new Search(batch, first);
        int added = write(batch, search);
        for (int i = 0; i < search.refused.size(); i++) Log.line("the database refuses a change of job %d: %s", search.refused.get(i).job, search.why.get(i));
        if (first) metrics.refused("by_database", search.refused.size());
        return added;
    }

    /** What the halving of one batch has found. */
    private static final class Search {
        final List<Changes.Change> whole;
        final boolean first;
        final List<Changes.Change> refused = new ArrayList<>();
        final List<String> why = new ArrayList<>();
        boolean accepted; // something of it has gone in

        Search(List<Changes.Change> whole, boolean first) {
            this.whole = whole;
            this.first = first;
        }
    }

    private int write(List<Changes.Change> batch, Search search) throws SQLException {
        // Many batches follow one another after a break, or in the search for a refused row: none of that is hanging.
        Pulse.beat();
        try {
            int added = writeAll(batch, search.first);
            search.accepted = true;
            return added;
        } catch (SQLException e) {
            if (!refusesTheRow(e)) throw e;
            if (batch.size() > 1) {
                int half = batch.size() / 2;
                return write(batch.subList(0, half), search) + write(batch.subList(half, batch.size()), search);
            }
            search.refused.add(batch.get(0));
            search.why.add(Log.said(e));
            if (search.first && !search.accepted && search.refused.size() == ALL_OF_THEM) stopIfTheTableIsAtFault(search);
            return 0;
        }
    }

    private int writeAll(List<Changes.Change> batch, boolean first) throws SQLException {
        table.prepare(batch);
        Spans.Span statement = paths.statement();
        long began = System.nanoTime();
        long[] added;
        try {
            added = table.write(batch);
        } catch (SQLException e) {
            paths.statementFailed(statement, e);
            throw e;
        }
        paths.statementDone(statement, added.length);
        metrics.reached();
        metrics.wrote((System.nanoTime() - began) / 1e9, batch, added, batch.size() - added.length);
        if (first) remember(batch);
        return added.length;
    }

    /**
     * The first ten rows are refused and nothing has gone in. If the last one of the batch does not go in either, it is
     * the table and not the rows: the batch is kept, and tried again after a while.
     */
    private void stopIfTheTableIsAtFault(Search search) throws SQLException {
        try {
            writeAll(List.of(search.whole.get(search.whole.size() - 1)), false);
            search.accepted = true;
        } catch (SQLException e) {
            if (!refusesTheRow(e)) throw e;
            throw new SQLException("every change tried of " + search.whole.size() + " is refused, so the table is at fault: " + search.why.get(0), "XX000");
        }
    }

    private void remember(List<Changes.Change> batch) {
        committedAt = System.nanoTime();
        recent.add(new Written(List.copyOf(batch)));
        remembered += batch.size();
        while (!recent.isEmpty() && (remembered > MOST_REMEMBERED || System.nanoTime() - recent.peek().at > Time.nanos(REMEMBER))) {
            remembered -= recent.poll().changes.size();
        }
    }

    /** Bad or too much data, or a constraint: another try would end the same way. */
    static boolean refusesTheRow(SQLException e) {
        String state = String.valueOf(e.getSQLState());
        return state.startsWith("22") || state.startsWith("23") || state.startsWith("54");
    }
}
