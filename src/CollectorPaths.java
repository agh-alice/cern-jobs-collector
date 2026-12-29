import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * The paths of the collector (docs/decisions/0014): a span for each batch of changes that is written, and one for each rare
 * thing. All of it is called by the thread that writes. What happens on the other threads, MonALISA's among them, is only
 * counted there, as before, and told from the counts. Nothing is done for a single change, and where paths are off nothing at
 * all. Nothing that goes wrong in here reaches the writer: paths are turned off then.
 *
 * A span covers work only. How long the changes had waited is said in attributes: a wait that is meant is not slow.
 */
final class CollectorPaths {
    /** At most this often is told what the other threads have counted, so that a stream of odd results costs little. */
    private static final double TELL = 10;
    /** Of the changes that are refused, those that are told; the alert JobsCollectorRefuses has the same, and by_database. */
    private static final String[] REFUSED = {"malformed", "too_old", "other_cluster"};
    private static final String POSTGRESQL = "postgresql";

    private final Changes changes;
    private final CollectorMetrics metrics;
    private final JobInfo jobInfo; // null: switched off
    private CollectorMetrics.Rare told; // the counts as they were last told
    private long toldAt = System.nanoTime() - Time.nanos(TELL);
    private Spans.Span doing = Spans.Span.NONE; // what is under way; a failure of the database ends it with its error
    private long[] before; // the tally when the batch under way was taken

    CollectorPaths(Changes changes, CollectorMetrics metrics, JobInfo jobInfo) {
        this.changes = changes;
        this.metrics = metrics;
        this.jobInfo = jobInfo;
        told = metrics.rare();
    }

    /** The changes that are to be written: a span for that, until written(). */
    void taken(List<Changes.Change> batch) {
        if (!Spans.on()) return;
        try {
            doing = Spans.consume("write " + MonalisaSource.CLUSTER);
            before = metrics.tally();
            if (!doing.recorded()) return;
            doing.set(Spans.Key.MESSAGING_SYSTEM, "monalisa").set(Spans.Key.MESSAGING_OPERATION, "write").set(Spans.Key.MESSAGING_TYPE, "process")
                    .set(Spans.Key.MESSAGING_DESTINATION, MonalisaSource.CLUSTER).set(Spans.Key.MESSAGING_COUNT, batch.size())
                    .set(Spans.Key.CHANGES_WAITING, changes.waiting());
            ages(batch);
        } catch (Throwable e) {
            Spans.stop(e);
        }
    }

    /** How old the oldest and the newest of the batch are: since CERN, and since they were heard. */
    private void ages(List<Changes.Change> batch) {
        long first = Long.MAX_VALUE;
        long last = Long.MIN_VALUE;
        for (Changes.Change c : batch) {
            first = Math.min(first, c.time);
            last = Math.max(last, c.time);
        }
        long today = System.currentTimeMillis();
        long now = System.nanoTime();
        doing.set(Spans.Key.OLDEST_AGE, Math.max(0, today - first) / 1000.0).set(Spans.Key.NEWEST_AGE, Math.max(0, today - last) / 1000.0)
                // in the order of arrival
                .set(Spans.Key.OLDEST_WAITED, (now - batch.get(0).arrived) / 1e9).set(Spans.Key.NEWEST_WAITED, (now - batch.get(batch.size() - 1).arrived) / 1e9);
    }

    /** The batch is in the table: what has become of it, job_info with it. */
    void written() {
        if (doing == Spans.Span.NONE) return;
        try {
            long[] after = metrics.tally();
            doing.set(Spans.Key.WRITE_ROWS, after[0] - before[0]).set(Spans.Key.WRITE_REPEATED, after[1] - before[1])
                    .set(Spans.Key.WRITE_REFUSED, after[2] - before[2]);
            if (jobInfo != null) doing.set(Spans.Key.JOB_INFO_ROWS, after[3] - before[3]);
            // of the two that can go wrong, job_info's is said last: its error and the database's code belong together
            if (after[2] > before[2]) doing.failed("refused");
            ofJobInfo();
        } catch (Throwable e) {
            Spans.stop(e);
        }
        end();
    }

    /** What job_info has made of it, into what is under way: the changes are written without it then, so it is said here. */
    private void ofJobInfo() {
        if (jobInfo == null) return;
        SQLException failure = jobInfo.newFailure();
        doing.set(Spans.Key.JOB_INFO_OWED, jobInfo.waiting());
        if (failure == null) return;
        if (failure.getSQLState() != null) doing.set(Spans.Key.DB_STATUS, failure.getSQLState());
        doing.failed("job_info_failed", failure);
    }

    /** The span of one statement that writes changes, below what is under way. */
    @SuppressWarnings("try") // the scope is there to be closed
    Spans.Span statement() {
        if (!Spans.on()) return Spans.Span.NONE;
        try (Spans.In in = doing.in()) {
            return Spans.call("database write").set(Spans.Key.DB_SYSTEM, POSTGRESQL).set(Spans.Key.DB_TABLE, "job_status_changes");
        } catch (Throwable e) {
            Spans.stop(e);
            return Spans.Span.NONE;
        }
    }

    void statementDone(Spans.Span statement, int added) {
        try {
            statement.set(Spans.Key.WRITE_ROWS, added).end();
        } catch (Throwable e) {
            Spans.stop(e);
        }
    }

    /** Called while the writer holds the exception that says what to do next: nothing in here may take its place. */
    void statementFailed(Spans.Span statement, SQLException e) {
        try {
            inDatabase(statement, e);
            statement.end();
        } catch (Throwable also) {
            Spans.stop(also);
        }
    }

    /** With the status that the database gives, and its sort; never its message. */
    private static void inDatabase(Spans.Span span, SQLException e) {
        if (e.getSQLState() != null) span.set(Spans.Key.DB_STATUS, e.getSQLState());
        span.failed(e);
    }

    /** What was committed lately is written again after a break, until writtenAgain(). */
    void again() {
        if (!Spans.on()) return;
        try {
            doing = Spans.begin("write again");
        } catch (Throwable e) {
            Spans.stop(e);
        }
    }

    /** @param missing how many of their rows had not been there */
    void writtenAgain(int again, int missing) {
        if (doing == Spans.Span.NONE) return;
        try {
            doing.set(Spans.Key.MESSAGING_COUNT, again).set(Spans.Key.WRITE_ROWS, missing);
            ofJobInfo();
        } catch (Throwable e) {
            Spans.stop(e);
        }
        end();
    }

    /** job_info is about to be given what it is owed: until owed(). */
    void owing() {
        if (!Spans.on()) return;
        try {
            before = metrics.tally();
            doing = Spans.call("write owed job_info").set(Spans.Key.DB_SYSTEM, POSTGRESQL).set(Spans.Key.DB_TABLE, "job_info");
        } catch (Throwable e) {
            Spans.stop(e);
        }
    }

    void owed() {
        if (doing == Spans.Span.NONE) return;
        try {
            doing.set(Spans.Key.JOB_INFO_ROWS, metrics.tally()[3] - before[3]);
            ofJobInfo();
        } catch (Throwable e) {
            Spans.stop(e);
        }
        end();
    }

    /** CERN's counts are about to be written, until counted(). */
    void counting() {
        if (!Spans.on()) return;
        try {
            doing = countsSpan(System.nanoTime());
        } catch (Throwable e) {
            Spans.stop(e);
        }
    }

    private static Spans.Span countsSpan(long began) {
        return Spans.call("write counts", began).set(Spans.Key.DB_SYSTEM, POSTGRESQL).set(Spans.Key.DB_TABLE, "job_counts");
    }

    void counted(int added, int repeated, int refused) {
        if (doing == Spans.Span.NONE) return;
        try {
            doing.set(Spans.Key.WRITE_ROWS, added).set(Spans.Key.WRITE_REPEATED, repeated).set(Spans.Key.WRITE_REFUSED, refused);
            if (refused > 0) doing.failed("refused");
        } catch (Throwable e) {
            Spans.stop(e);
        }
        end();
    }

    /** @param began when the try began, if there is no span of it yet: also the table may be what cannot be made */
    void countsFailed(Exception e, long began) {
        if (!Spans.on()) {
            doing = Spans.Span.NONE; // turned off in the middle: nothing of it is taken up again
            return;
        }
        try {
            if (doing == Spans.Span.NONE) doing = countsSpan(began);
            if (e instanceof SQLException) inDatabase(doing, (SQLException) e);
            else doing.failed(e);
        } catch (Throwable also) {
            Spans.stop(also);
        }
        end();
    }

    /**
     * The database has failed the writer: what was under way ends with the error, or a span of its own says it.
     *
     * @param began when the step began that has failed, for that span: what had ended well before it is not under it
     */
    void failed(SQLException e, long began) {
        if (!Spans.on()) {
            doing = Spans.Span.NONE;
            return;
        }
        try {
            if (doing == Spans.Span.NONE) doing = Spans.call("write failed", began).set(Spans.Key.DB_SYSTEM, POSTGRESQL);
            doing.set(Spans.Key.CHANGES_WAITING, changes.waiting());
            inDatabase(doing, e);
            // what job_info made of the same turn is not told of a later one
            if (jobInfo != null) jobInfo.newFailure();
        } catch (Throwable also) {
            Spans.stop(also);
        }
        end();
    }

    void partitionsDropped(int partitions, long began) {
        if (partitions == 0 || !Spans.on()) return;
        try {
            doing = Spans.call("drop old partitions", began).set(Spans.Key.DB_SYSTEM, POSTGRESQL).set(Spans.Key.DB_TABLE, "job_status_changes")
                    .set(Spans.Key.PARTITIONS, partitions);
        } catch (Throwable e) {
            Spans.stop(e);
        }
        end();
    }

    private void end() {
        doing.end();
        doing = Spans.Span.NONE;
    }

    /** What the threads have counted since this was last told: a span for each sort of thing that has happened. */
    void tell() {
        if (!Spans.on() || System.nanoTime() - toldAt < Time.nanos(TELL)) return;
        try {
            CollectorMetrics.Rare now = metrics.rare();
            tell(told, now);
            told = now;
            toldAt = System.nanoTime();
        } catch (Throwable e) {
            Spans.stop(e);
        }
    }

    private void tell(CollectorMetrics.Rare was, CollectorMetrics.Rare now) {
        if (now.reconnects > was.reconnects) {
            Spans.begin("ask for another proxy").set(Spans.Key.SILENCE_SECONDS, now.silentSeconds).set(Spans.Key.SILENCE_DEAF, now.deaf).failed("silence").end();
        }
        if (now.gapSeconds > was.gapSeconds) Spans.begin("gap").set(Spans.Key.GAP_SECONDS, now.gapSeconds - was.gapSeconds).failed("gap").end();
        long ambiguous = since(was.refused, now.refused, "ambiguous");
        if (now.pastJoined > was.pastJoined || ambiguous > 0) {
            Spans.begin("join the past").set(Spans.Key.PAST_JOINED, now.pastJoined - was.pastJoined).set(Spans.Key.PAST_AMBIGUOUS, ambiguous).end();
        }
        if (now.unresolved > was.unresolved) Spans.begin("changes lost").set(Spans.Key.CHANGES_LOST, now.unresolved - was.unresolved).failed("unresolved").end();
        if (now.dropped > was.dropped) {
            Spans.begin("changes dropped").set(Spans.Key.CHANGES_DROPPED, now.dropped - was.dropped).set(Spans.Key.CHANGES_WAITING, changes.waiting()).failed("dropped").end();
        }
        // by_database: the span of the batch says it
        for (String reason : REFUSED) {
            long n = since(was.refused, now.refused, reason);
            if (n == 0) continue;
            Spans.Span span = Spans.begin("changes refused").set(Spans.Key.REFUSED_REASON, reason).set(Spans.Key.REFUSED_COUNT, n);
            if (!reason.equals("other_cluster")) span.failed("refused"); // as the alert has it
            span.end();
        }
        for (String reason : now.countsRefused.keySet()) {
            long n = since(was.countsRefused, now.countsRefused, reason);
            if (n == 0 || reason.equals("by_database")) continue; // the span of the write says it
            Spans.Span span = Spans.begin("counts refused").set(Spans.Key.REFUSED_REASON, reason).set(Spans.Key.REFUSED_COUNT, n);
            if (!reason.equals("incomplete")) span.failed("refused");
            span.end();
        }
    }

    private static long since(Map<String, Long> was, Map<String, Long> now, String reason) {
        return now.get(reason) - was.get(reason);
    }
}
