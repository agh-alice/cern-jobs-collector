import alien.taskQueue.JobStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The table job_info, from which the job details fetcher takes its work (docs/decisions/0010). A job that has started, or was on
 * a machine, gets a row, and from then on every change of it moves last_update. Changes and rows go in with one statement: both
 * are there or neither, and of two collectors only the one that has added a change touches the row.
 *
 * The changes never wait for job_info. If the one statement fails for it (see write), the changes are written alone for a
 * while, the jobs of those that are new and have run are remembered, and those are written into job_info, tried every ten
 * seconds, until it takes them. A program that ends before that loses them; a job with a later change gets in all the same.
 *
 * Everything but waiting() is for the thread that writes.
 */
final class JobInfo {
    private static final double AGAIN = 10;
    /** So many owed jobs go into one statement, between two batches of changes. */
    private static final int PORTION = 10_000;
    /** At 50 new jobs a second more than five hours of them; some 80 MB. */
    private static final int MOST_OWED = Integer.getInteger("collector.mostOwed", 1_000_000);
    /** CERN's numbers of the states of a job that is on a machine, and of those a job ends with. */
    private static final Set<Integer> ON_A_MACHINE = numbers(List.of(JobStatus.STARTED, JobStatus.RUNNING, JobStatus.SAVING));
    private static final Set<Integer> FINAL = numbers(JobStatus.finalStates());
    /** Whether a change says that its job has started or was on a machine. */
    private static final String RAN = "(status_id IN (" + list(ON_A_MACHINE) + ") OR host IS NOT NULL AND status_id IN (" + list(FINAL) + "))";
    /** Before the rows: a table that is held, gone or not ours is found here, within a second, and can be nobody else's fault. */
    private static final String TAKE = "SET LOCAL lock_timeout = '1s'; LOCK TABLE job_info IN ROW EXCLUSIVE MODE";
    /** What follows with the changes waits for locks as long as theirs alone do: perhaps for the other collector's. */
    private static final String TAKE_FOR_THE_CHANGES = TAKE + "; SET LOCAL lock_timeout TO DEFAULT";
    private static final String OWED = upsert("unnest(?::bigint[]) AS owed (job_id)");

    /** Reads what else a row of the answer to the changes' statement says, after the time of the change. */
    interface Also {
        void read(ResultSet row) throws SQLException;
    }

    /** The changes' insert of one batch: with job_info in the same statement (together), or by itself (alone). */
    interface Insert {
        long[] run(boolean together, Also also) throws SQLException;
    }

    private final CollectorMetrics metrics;
    private final Set<Long> owed = new LinkedHashSet<>(); // jobs that have run and whose row is not written, the oldest first
    private volatile int waiting; // how many those are
    private boolean failing; // the last try has failed
    private long retryAt;
    private boolean full; // some have found no room
    private String said = "";
    private SQLException failure; // the latest one that the paths have not asked for

    JobInfo(CollectorMetrics metrics) {
        this.metrics = metrics;
    }

    /**
     * The statement that writes the changes, around which this one is made: the jobs of the rows it adds go on into job_info.
     * In the order of job_id, so that two that write cannot lock each other out; one row for each job, as ON CONFLICT may not
     * touch a row twice (https://www.postgresql.org/docs/current/sql-insert.html).
     *
     * @param changes the INSERT of the changes, without its RETURNING
     * @return for every change that is new, its time in milliseconds, and how many rows of job_info were written
     */
    static String together(String changes) {
        return "WITH added AS (" + changes + " RETURNING job_id, status_time, " + RAN + " AS ran), "
                // a job that has a row gets its last_update moved by any change: so also by an end that names no host
                + "touched AS (" + upsert("(SELECT job_id, bool_or(ran) AS ran FROM added GROUP BY job_id) job "
                        + "WHERE ran OR EXISTS (SELECT FROM job_info there WHERE there.job_id = job.job_id)") + " RETURNING 1) "
                + "SELECT (extract(epoch FROM status_time) * 1000)::bigint, (SELECT count(*) FROM touched) FROM added";
    }

    /** The changes by themselves, saying of each that is new which job it is and whether that has run: see alone(Insert). */
    static String alone(String changes) {
        return changes + " RETURNING (extract(epoch FROM status_time) * 1000)::bigint, job_id, " + RAN;
    }

    /** By the database's clock, like MLClient. A row that is there gets nothing else touched. */
    private static String upsert(String from) {
        return "INSERT INTO job_info (job_id, last_update) SELECT job_id, now() FROM " + from + " ORDER BY job_id "
                + "ON CONFLICT (job_id) DO UPDATE SET last_update = excluded.last_update";
    }

    private static Set<Integer> numbers(Collection<JobStatus> states) {
        return states.stream().map(JobStatus::getAliEnLevel).collect(Collectors.toUnmodifiableSet());
    }

    private static String list(Set<Integer> numbers) {
        return numbers.stream().sorted().map(String::valueOf).collect(Collectors.joining(", "));
    }

    /** The failure of job_info since this was last asked, or null: what a path says of it. */
    SQLException newFailure() {
        SQLException latest = failure;
        failure = null;
        return latest;
    }

    /** How many jobs wait to be written into job_info. */
    int waiting() {
        return waiting;
    }

    /**
     * Writes a batch of changes, with the rows of job_info if that can be done. What it throws is the changes' own trouble. A
     * statement that fails after job_info has been taken is job_info's doing, unless it is the changes' (see theChangesOwn); of
     * a deadlock, which somebody who writes many rows of job_info can cause, it is tried once more first. What a refused change
     * does comes out by itself: the changes alone fail, too.
     */
    long[] write(Connection db, Insert insert) throws SQLException {
        // While it fails, only writeOwed tries it: unless there is nothing owed to try it with.
        if (failing && !(owed.isEmpty() && System.nanoTime() - retryAt >= 0)) return alone(insert);
        for (boolean first = true;; first = false) {
            boolean[] taken = {false};
            long[] rows = {0};
            try {
                long[] added = holding(db, TAKE_FOR_THE_CHANGES, () -> {
                    taken[0] = true;
                    return insert.run(true, row -> rows[0] = row.getLong(2));
                });
                took(rows[0]);
                return added;
            } catch (SQLException e) {
                if (db.isClosed() || taken[0] && theChangesOwn(e)) throw e;
                if (first && "40P01".equals(e.getSQLState())) continue;
                long[] added = alone(insert); // if this fails, too, it was not job_info, and this is what is thrown
                failed(e);
                return added;
            }
        }
    }

    /** The changes by themselves; the jobs of those that are new, so added by this program, and have run are owed to job_info. */
    private long[] alone(Insert insert) throws SQLException {
        List<Long> ran = new ArrayList<>();
        long[] added = insert.run(false, row -> {
            if (row.getBoolean(3)) ran.add(row.getLong(2));
        });
        owe(ran);
        return added;
    }

    /**
     * Once job_info is taken: a wait for a lock that PostgreSQL does not name job_info for, such as for the other collector's
     * changes, and a statement that has run out of time.
     */
    private static boolean theChangesOwn(SQLException e) {
        return "55P03".equals(e.getSQLState()) && !String.valueOf(e.getMessage()).contains("job_info") || "57014".equals(e.getSQLState());
    }

    boolean due() {
        return !owed.isEmpty() && (!failing || System.nanoTime() - retryAt >= 0);
    }

    /**
     * One portion of what is owed. What fails is job_info's, and nothing of it holds a lock up for longer than a second; a
     * connection that is gone is thrown on, for the writer of the changes to see.
     */
    void writeOwed(Connection db) throws SQLException {
        List<Long> some = new ArrayList<>(Math.min(PORTION, owed.size()));
        for (Iterator<Long> i = owed.iterator(); i.hasNext() && some.size() < PORTION;) some.add(i.next());
        Pulse.beat();
        try {
            int rows = holding(db, TAKE, () -> {
                try (PreparedStatement s = db.prepareStatement(OWED)) {
                    s.setArray(1, db.createArrayOf("bigint", some.toArray(new Long[0])));
                    return s.executeUpdate();
                }
            });
            some.forEach(owed::remove);
            waiting = owed.size();
            metrics.jobInfoOwed(waiting);
            if (owed.isEmpty()) full = false;
            took(rows);
        } catch (SQLException e) {
            if (db.isClosed()) throw e;
            failed(e);
        }
    }

    private interface Work<T> {
        T run() throws SQLException;
    }

    /** In one transaction, which takes job_info first. */
    private static <T> T holding(Connection db, String take, Work<T> work) throws SQLException {
        db.setAutoCommit(false);
        boolean committed = false;
        try (Statement s = db.createStatement()) {
            s.execute(take);
            T result = work.run();
            db.commit();
            committed = true;
            return result;
        } finally {
            if (!db.isClosed()) leave(db, committed);
        }
    }

    /** Back as the changes expect it, or closed: a transaction left open would keep its locks, and take in what comes next. */
    private static void leave(Connection db, boolean committed) {
        try {
            if (!committed) db.rollback();
            db.setAutoCommit(true);
        } catch (SQLException e) {
            Log.line("closing the connection, as its transaction cannot be ended: %s", Log.said(e));
            try {
                db.close();
            } catch (SQLException also) {
                // it is gone either way
            }
        }
    }

    private void took(long rows) {
        metrics.jobInfoWrote(rows);
        failure = null; // what no span has said by now is past
        if (!failing) return;
        failing = false;
        said = "";
        Log.line("job_info is written again; %d jobs still wait to be", owed.size());
    }

    private void failed(SQLException e) {
        failing = true;
        retryAt = System.nanoTime() + Time.nanos(AGAIN);
        metrics.jobInfoFailed();
        if (Spans.on()) failure = e;
        String answer = String.valueOf(Log.said(e));
        if (answer.equals(said)) return;
        said = answer;
        Log.line("job_info is not written, the changes are written without it: %s", said);
    }

    /** @param ran the job of every change that has run and is not in job_info: once for each change */
    private void owe(List<Long> ran) {
        long left = 0;
        for (Long job : ran) {
            if (owed.contains(job)) continue;
            if (owed.size() < MOST_OWED) owed.add(job);
            else left++;
        }
        waiting = owed.size();
        metrics.jobInfoOwed(waiting);
        if (left == 0) return;
        metrics.jobInfoLeftOut(left);
        if (!full) Log.line("%d jobs wait to be written into job_info, and no more are remembered: it will not have the rest", owed.size());
        full = true;
    }
}
