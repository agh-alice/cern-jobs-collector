import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

/**
 * The failure of job_info that the paths are to tell is forgotten once job_info is written again. With the test's database,
 * whose port and name are given: job_info is held for the first write and free for the second.
 */
public final class CollectorJobInfoForgets {
    public static void main(String[] args) throws Exception {
        // paths that record nothing: without any, no failure is kept at all
        Spans.recordWith(new Spans.Recorder() {
            @Override
            Spans.Span begin(String name, boolean client, Spans.Span parent, long nanos, List<Spans.Span> links) {
                return Spans.Span.NONE;
            }

            @Override
            long[] counts() {
                return new long[3];
            }

            @Override
            void stop(Throwable why) {
            }
        });
        String url = "jdbc:postgresql://127.0.0.1:" + args[0] + "/" + args[1];
        JobInfo jobInfo = new JobInfo(new CollectorMetrics(new Changes(1), false, true));
        JobInfo.Insert nothing = (together, also) -> new long[0]; // changes that are all there already
        try (Connection db = DriverManager.getConnection(url, "mon_user", "unused");
                Connection other = DriverManager.getConnection(url, "mon_user", "unused");
                Statement holding = other.createStatement()) {
            other.setAutoCommit(false);
            holding.execute("LOCK TABLE job_info IN EXCLUSIVE MODE");
            jobInfo.write(db, nothing);
            other.rollback();
            Thread.sleep(500); // past the ten seconds until it is tried again, a hundred times faster
            jobInfo.write(db, nothing);
        }
        Exception kept = jobInfo.newFailure();
        if (kept != null) throw new AssertionError("a failure from before the last success is kept: " + Log.sort(kept));
    }
}
