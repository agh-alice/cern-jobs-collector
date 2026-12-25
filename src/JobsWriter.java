import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Writes the changes into the table, in a thread of its own, oldest first. Whatever the database does, it tries again, for
 * ever: the collector inherited from 2022 stops after one refused login.
 *
 * A change leaves the queue when it is committed. What was committed in the last five minutes is written once more after
 * the connection has broken: an asynchronous replica that takes over may not have had it yet. A repeat changes nothing.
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
    private final ArrayDeque<Written> recent = new ArrayDeque<>();
    private int remembered; // changes in recent
    private long askedAt;
    private long dropAt = System.nanoTime();
    private volatile long newest = -1; // of the table, milliseconds; 0: it is empty; -1: not asked yet
    private volatile boolean owes; // the connection has broken and something is to be written again
    private volatile boolean finishing;
    private volatile long confirmed = System.nanoTime(); // when everything was last found in order
    private volatile long committedAt = System.nanoTime() - Time.nanos(LATELY);

    JobsWriter(Changes changes, JobStatusTable table, CollectorMetrics metrics, int keepDays) {
        this.changes = changes;
        this.table = table;
        this.metrics = metrics;
        this.keepDays = keepDays;
    }

    /** Never returns. */
    void run() throws InterruptedException {
        boolean broke = false;
        String said = "";
        for (double wait = 1;;) {
            Pulse.beat();
            try {
                long began = System.nanoTime();
                if (broke) writeAgain();
                broke = false;
                owes = false;
                // Before anything is written: what is there now was there before us.
                if (newest < 0 || System.nanoTime() - askedAt >= Time.nanos(ASK)) ask();
                List<Changes.Change> batch = changes.head(BATCH);
                if (!batch.isEmpty()) {
                    write(batch, true);
                    changes.done(batch.size());
                }
                if (finishing) {
                    if (committedLately()) ask(); // the connection has to answer once more
                    confirmed = began;
                }
                if (keepDays > 0 && System.nanoTime() - dropAt >= 0) {
                    metrics.partitionsDropped(table.dropOlderThan(keepDays));
                    dropAt = System.nanoTime() + Time.nanos(DROP);
                }
                if (!said.isEmpty()) Log.line("the database takes rows again");
                said = "";
                wait = 1;
                // A full batch means there is more: at once.
                if (batch.size() < BATCH) changes.await(BATCH, Time.nanos(EVERY));
            } catch (SQLException e) {
                table.close();
                broke = true;
                owes = !recent.isEmpty();
                metrics.writeFailed();
                if (!String.valueOf(e.getMessage()).equals(said)) {
                    said = String.valueOf(e.getMessage());
                    Log.line("the database takes no rows, trying again: %s", said);
                }
                pause(finishing ? 1 : wait);
                wait = Math.min(LONGEST_WAIT, wait * 2);
            }
        }
    }

    /** The end wakes it: it does not sit out its wait then. */
    private void pause(double seconds) throws InterruptedException {
        boolean was = finishing;
        long end = System.nanoTime() + Time.nanos(seconds);
        for (long left; finishing == was && (left = end - System.nanoTime()) > 0;) Pulse.sleep(Math.min(left, Time.nanos(0.1)));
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
        int again = 0;
        int missing = 0;
        for (Written w : recent) {
            again += w.changes.size();
            missing += write(w.changes, false);
        }
        Log.line("written again after the break: %d changes, %d of their rows had been missing", again, missing);
    }

    /**
     * Writes a batch. If the database refuses a row for what is in it, the batch is halved until that one is found; the
     * others are written, and that one is counted. If it refuses every one of a batch, nothing is given up.
     *
     * @return how many rows are new
     */
    private int write(List<Changes.Change> batch, boolean first) throws SQLException {
        List<Changes.Change> refused = new ArrayList<>();
        List<String> why = new ArrayList<>();
        int added = write(batch, first, refused, why);
        if (first && batch.size() >= ALL_OF_THEM && refused.size() == batch.size()) {
            throw new SQLException("every one of " + batch.size() + " changes is refused, so the table is at fault: " + why.get(0), "XX000");
        }
        for (int i = 0; i < refused.size(); i++) Log.line("the database refuses a change of job %d: %s", refused.get(i).job, why.get(i));
        if (first) metrics.refused("by_database", refused.size());
        return added;
    }

    private int write(List<Changes.Change> batch, boolean first, List<Changes.Change> refused, List<String> why) throws SQLException {
        // Many batches follow one another after a break, or in the search for a refused row: none of that is hanging.
        Pulse.beat();
        table.prepare(batch);
        long began = System.nanoTime();
        try {
            long[] added = table.write(batch);
            metrics.reached();
            metrics.wrote((System.nanoTime() - began) / 1e9, added, batch.size() - added.length);
            if (first) remember(batch);
            return added.length;
        } catch (SQLException e) {
            if (!refusesTheRow(e)) throw e;
            if (batch.size() > 1) {
                int half = batch.size() / 2;
                return write(batch.subList(0, half), first, refused, why) + write(batch.subList(half, batch.size()), first, refused, why);
            }
            refused.add(batch.get(0));
            why.add(e.getMessage());
            return 0;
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
    private static boolean refusesTheRow(SQLException e) {
        String state = String.valueOf(e.getSQLState());
        return state.startsWith("22") || state.startsWith("23") || state.startsWith("54");
    }
}
