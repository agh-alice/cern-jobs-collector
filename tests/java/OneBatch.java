import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Writes traces with the fetcher's own Landing, so many in one batch: what no run of the fetcher makes for certain. Two
 * batches of jobs, then the first one again, as an answer that replaces nothing. Every second trace has a line of its course.
 * After each batch a line with the rows of trace written, and with how many Landing has told of as refused until then.
 * Arguments: the database's port and name, a directory for the parser, the first job, how many in a batch.
 */
final class OneBatch {
    private static long refused;

    public static void main(String[] args) throws Exception {
        Properties login = new Properties();
        login.setProperty("user", "mon_user");
        Landing db = new Landing("jdbc:postgresql://127.0.0.1:" + args[0] + "/" + args[1], login, 30);
        db.keepUsage(new Usage.Counts() {
            @Override
            public void courses(long rows, long lines) {
            }

            @Override
            public void coursesRefused(long traces) {
                refused += traces;
            }
        });
        db.writeWhile(() -> true);
        Rows rows = new Rows(Path.of(args[2]));
        long first = Long.parseLong(args[3]);
        int size = Integer.parseInt(args[4]);
        Instant sent = Instant.now();
        for (long from : new long[] {first, first + size, first}) {
            Map<Long, Object[]> batch = new LinkedHashMap<>();
            Map<Long, Instant> at = new HashMap<>();
            Map<Long, Usage> courses = new HashMap<>();
            for (long job = from; job < from + size; job++) {
                String text = "100 [trace     ]: Job inserted by central.example [Masterjob is 7]\n"
                        + "200 [state     ]: Job state transition from ASSIGNED to STARTED\n"
                        + (job % 2 == 0 ? "300 [proc      ]: 00:01:40 100 95.00 1.00 95.00 500.00 500.00 8 6 2000 1.00 500.00 500.00 1 1\n" : "")
                        + "400 [state     ]: Job state transition from SAVING to DONE |=| procinfotime: 400 \n";
                batch.put(job, rows.trace(job, text));
                at.put(job, sent);
                courses.put(job, Usage.of(text));
            }
            int written = db.writeDetails(Kind.TRACE, batch, at, courses, null);
            Log.line("written %d refused %d", written, refused);
        }
        System.exit(0);
    }
}
