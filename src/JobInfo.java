import alien.taskQueue.JobStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

/**
 * The table job_info, from which the job details fetcher takes its work (docs/decisions/0010). A job that has started, or was on
 * a machine, gets a row, and from then on every change of it moves last_update. Changes and rows go in with one statement: both
 * are there or neither, and of two collectors only the one that has added a change touches the row.
 *
 * The changes never wait for job_info. If the one statement fails and theirs alone does not, it was job_info: the jobs that have
 * run are remembered, the changes are written alone for a while, and those jobs are written into job_info, tried every ten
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
    /** Whether a change says that its job has started or was on a machine. The same as ran(). */
    private static final String RAN = "(status_id IN (" + list(ON_A_MACHINE) + ") OR host IS NOT NULL AND status_id IN (" + list(FINAL) + "))";
    /**
     * Before the rows: a table that is held, gone or not ours is found here, within a second, and can be nobody else's fault.
     * What follows waits for locks as long as the changes alone do, as it may have to wait for the other collector's changes.
     */
    private static final String TAKE = "SET LOCAL lock_timeout = '1s'; LOCK TABLE job_info IN ROW EXCLUSIVE MODE; SET LOCAL lock_timeout TO DEFAULT";
    private static final String OWED = upsert("unnest(?::bigint[]) AS owed (job_id)");

    /** The changes' insert of one batch: by itself, or with job_info in the same statement, which says how many rows it wrote. */
    interface Insert {
        long[] run(boolean together, LongConsumer rows) throws SQLException;
    }

    private final CollectorMetrics metrics;
    private final Set<Long> owed = new LinkedHashSet<>(); // jobs that have run and whose row is not written, the oldest first
    private volatile int waiting; // how many those are
    private boolean failing; // the last try has failed
    private long retryAt;
    private boolean full; // some have found no room
    private String said = "";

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

    private static boolean ran(Changes.Change c) {
        return ON_A_MACHINE.contains(c.statusId) || c.host != null && FINAL.contains(c.statusId);
    }

    /** How many jobs wait to be written into job_info. */
    int waiting() {
        return waiting;
    }

    /** Writes a batch of changes, with the rows of job_info if that can be done. What it throws is the changes' own trouble. */
    long[] write(Connection db, Changes.Change[] changes, Insert insert) throws SQLException {
        // While it fails, only writeOwed tries it: unless there is nothing owed to try it with.
        if (!failing || owed.isEmpty() && System.nanoTime() - retryAt >= 0) {
            long[] rows = {0};
            try {
                long[] added = holding(db, () -> insert.run(true, n -> rows[0] = n));
                took(rows[0]);
                return added;
            } catch (SQLException e) {
                if (db.isClosed() || waitedForChanges(e)) throw e;
                long[] added = insert.run(false, null); // if this fails, too, it was not job_info, and this is what is thrown
                failed(e);
                owe(changes);
                return added;
            }
        }
        long[] added = insert.run(false, null);
        owe(changes);
        return added;
    }

    /**
     * The other collector writes the same changes, and whoever comes second waits until the first has committed. A batch that
     * gives up on that has not been kept waiting by job_info: PostgreSQL names the table it was at.
     */
    private static boolean waitedForChanges(SQLException e) {
        return "55P03".equals(e.getSQLState()) && String.valueOf(e.getMessage()).contains("job_status_changes");
    }

    boolean due() {
        return !owed.isEmpty() && (!failing || System.nanoTime() - retryAt >= 0);
    }

    /** One portion of what is owed. It has its own errors: none of them is the changes'. */
    void writeOwed(Connection db) {
        List<Long> some = new ArrayList<>(Math.min(PORTION, owed.size()));
        for (Iterator<Long> i = owed.iterator(); i.hasNext() && some.size() < PORTION;) some.add(i.next());
        Pulse.beat();
        try {
            int rows = holding(db, () -> {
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
            failed(e);
        }
    }

    private interface Work<T> {
        T run() throws SQLException;
    }

    /** In one transaction, which takes job_info first. */
    private static <T> T holding(Connection db, Work<T> work) throws SQLException {
        db.setAutoCommit(false);
        boolean committed = false;
        try (Statement s = db.createStatement()) {
            s.execute(TAKE);
            T result = work.run();
            db.commit();
            committed = true;
            return result;
        } finally {
            if (!db.isClosed()) {
                if (!committed) db.rollback();
                db.setAutoCommit(true);
            }
        }
    }

    private void took(long rows) {
        metrics.jobInfoWrote(rows);
        if (!failing) return;
        failing = false;
        said = "";
        Log.line("job_info is written again; %d jobs still wait to be", owed.size());
    }

    private void failed(SQLException e) {
        failing = true;
        retryAt = System.nanoTime() + Time.nanos(AGAIN);
        metrics.jobInfoFailed();
        if (String.valueOf(e.getMessage()).equals(said)) return;
        said = String.valueOf(e.getMessage());
        Log.line("job_info is not written, the changes are written without it: %s", said);
    }

    private void owe(Changes.Change[] changes) {
        long left = 0;
        for (Changes.Change c : changes) {
            if (!ran(c) || owed.contains(c.job)) continue;
            if (owed.size() < MOST_OWED) owed.add(c.job);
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
