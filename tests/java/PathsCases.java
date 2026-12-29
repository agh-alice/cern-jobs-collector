import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/**
 * Cases of the paths that a run of the fetcher does not make for certain. test_paths.py runs each method by its name, in a
 * program of its own; that ends as Fetcher.main does when a thread dies, with 7.
 */
final class PathsCases {
    public static void main(String[] args) throws Exception {
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            e.printStackTrace();
            Runtime.getRuntime().halt(7);
        });
        PathsCases.class.getDeclaredMethod(args[0], String[].class).invoke(null, (Object) Arrays.copyOfRange(args, 1, args.length));
        System.exit(0);
    }

    private static void check(boolean ok, String what, Object... values) {
        if (!ok) throw new AssertionError(what + " " + Arrays.toString(values));
    }

    /** A memory that is full while a span is filled turns paths off, and the program goes on. With 64 MB of heap. */
    static void aMemoryThatIsFullInThePaths(String[] args) {
        Spans.open(System.getenv());
        check(Spans.counts() != null, "paths are on");
        long[] many = new long[3_000_000]; // 24 MB; boxed, 48 MB more and the list
        Arrays.setAll(many, i -> 1000 + i); // small numbers are boxed once for all
        Spans.Span path = Spans.begin("question made up");
        path.set(Spans.Key.JOB_IDS, many);
        path.end();
        check(Spans.counts() == null, "paths are off");
        check(!Spans.begin("look made up").recorded(), "nothing is recorded any more");
    }

    // --- The writer, against a real database. Arguments of each: its port and name, a directory, a job's number.

    /** What Log has said: to be called before anything is logged. */
    private static ByteArrayOutputStream listen() {
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        System.setOut(new PrintStream(said, true));
        return said;
    }

    private static Landing landing(String[] args) {
        Properties login = new Properties();
        login.setProperty("user", "mon_user");
        return new Landing("jdbc:postgresql://127.0.0.1:" + args[0] + "/" + args[1], login, 30);
    }

    private static Brake leased(String[] args) {
        Brake brake = new Brake(1, Path.of(args[2], "stop"));
        brake.lease(System.nanoTime() - 1, System.nanoTime() + 3_600_000_000_000L);
        return brake;
    }

    /** A job that lacks this, as handed out to be asked about. */
    private static List<Work.Job> asked(Work work, Work.Missing missing, long job) throws InterruptedException {
        long began = System.nanoTime();
        work.found(missing, began, job, 400, false);
        work.foundAll(missing, began);
        work.lineUp();
        for (;;) {
            List<Work.Job> question = work.next();
            if (question != null) return question;
        }
    }

    private static Thread writing(Writer writer) {
        Thread thread = new Thread(() -> {
            try {
                writer.run();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void ended(Spans.Span... paths) throws InterruptedException {
        for (long until = System.nanoTime() + 30_000_000_000L; Arrays.stream(paths).anyMatch(p -> ((Recording.Kept) p).end == 0);) {
            check(System.nanoTime() < until, "the paths have not ended", (Object[]) paths);
            Thread.sleep(20);
        }
    }

    /** The description of a job and its trace in one write: what the database says of one goes to the path of that one. */
    static void twoAnswersAboutOneJobInOneWrite(String[] args) throws Exception {
        ByteArrayOutputStream said = listen();
        Recording paths = Recording.start();
        long job = Long.parseLong(args[3]);
        Work.Missing jdls = new Work.Missing(Kind.JDL, false, 0), traces = new Work.Missing(Kind.TRACE, false, 0);
        Work work = new Work(jdls, traces);
        Brake brake = leased(args);
        Writer writer = new Writer(landing(args), work, brake, new Metrics(brake));
        List<Work.Job> forJdl = asked(work, jdls, job), forTrace = asked(work, traces, job);
        Spans.Span jdl = Spans.begin("question jdl"), trace = Spans.begin("question trace");
        // the description first: then the trace's path is the later one of this job's
        writer.write(new Writer.Answer(brake.whichLease(), Instant.now(), Kind.JDL, forJdl, new Object[] {job, "a type", "{}"}, null, null, null, jdl));
        writer.write(new Writer.Answer(brake.whichLease(), Instant.now(), Kind.TRACE, forTrace, null, null, null, null, trace));
        writing(writer);
        ended(jdl, trace);
        check(paths.named("write answers").size() == 1, "one write", paths.spans);
        check("refused".equals(((Recording.Kept) jdl).error), "the description was refused", jdl, trace);
        check(((Recording.Kept) trace).error == null, "the trace was not", jdl, trace);
        check(said.toString().contains("noted as done without a row, as the collector does with one it cannot write" + jdl.ids() + "\n"), "its line", said);
    }

    /** A connection of the case's own to the same database. */
    private static Connection own(String[] args) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + args[0] + "/" + args[1], "mon_user", null);
    }

    /** Ends the server's side of the writer's statement, once that waits for a lock. */
    private static void endTheWaitingStatement(Connection db) throws SQLException, InterruptedException {
        String end = "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'job-details-fetcher' AND wait_event_type = 'Lock'";
        for (long until = System.nanoTime() + 30_000_000_000L;; Thread.sleep(20)) {
            try (Statement s = db.createStatement(); ResultSet r = s.executeQuery(end)) {
                if (r.next()) return;
            }
            check(System.nanoTime() < until, "no statement waits");
        }
    }

    /** One description, whose write fails once: the path of its question and the span of the statement. */
    private static Recording.Kept[] writtenAfterAFailure(String[] args, boolean leaseEnds) throws Exception {
        Recording paths = Recording.start();
        long job = Long.parseLong(args[3]);
        Work.Missing jdls = new Work.Missing(Kind.JDL, false, 0);
        Work work = new Work(jdls);
        Brake brake = leased(args);
        Writer writer = new Writer(landing(args), work, brake, new Metrics(brake));
        List<Work.Job> forJdl = asked(work, jdls, job);
        Spans.Span jdl = Spans.begin("question jdl");
        try (Connection lock = own(args); Connection other = own(args)) {
            lock.setAutoCommit(false);
            try (Statement s = lock.createStatement()) {
                s.execute("LOCK TABLE job_info IN EXCLUSIVE MODE");
            }
            writer.write(new Writer.Answer(brake.whichLease(), Instant.now(), Kind.JDL, forJdl, new Object[] {job, "a type", "{}"}, null, null, null, jdl));
            writing(writer);
            endTheWaitingStatement(other);
            if (leaseEnds) brake.endLease(); // before the next try, a second later
            lock.rollback();
        }
        ended(jdl);
        check(paths.named("database write").size() == 1, "one statement", paths.spans);
        return new Recording.Kept[] {(Recording.Kept) jdl, paths.named("database write").get(0)};
    }

    static void aWriteThatSucceedsAtTheSecondTry(String[] args) throws Exception {
        Recording.Kept[] found = writtenAfterAFailure(args, false);
        check(found[0].error == null && found[1].error == null, "no error", (Object[]) found);
        check(found[1].said.get(Spans.Key.WRITE_ATTEMPTS).equals(2L), "two tries", found[1].said);
    }

    static void aWriteThatIsNoLongerAllowed(String[] args) throws Exception {
        Recording.Kept[] found = writtenAfterAFailure(args, true);
        check("lease_ended".equals(found[0].error) && "lease_ended".equals(found[1].error), "dropped", (Object[]) found);
    }
}
