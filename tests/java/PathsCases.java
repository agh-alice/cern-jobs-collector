import alien.taskQueue.Job;
import alien.taskQueue.JobStatus;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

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

    /**
     * An answer asked for in another lease ends at once, as dropped, and has no span of a write; the one of this lease is
     * written. Then a write of which every answer is dropped: it has its own span, which says so.
     */
    static void aDroppedAnswerIsNotWritten(String[] args) throws Exception {
        Recording paths = Recording.start();
        long job = Long.parseLong(args[3]);
        Work.Missing jdls = new Work.Missing(Kind.JDL, false, 0), traces = new Work.Missing(Kind.TRACE, false, 0);
        Work work = new Work(jdls, traces);
        Brake brake = leased(args);
        Writer writer = new Writer(landing(args), work, brake, new Metrics(brake));
        List<Work.Job> forJdl = asked(work, jdls, job), forTrace = asked(work, traces, job);
        Spans.Span jdl = Spans.begin("question jdl"), trace = Spans.begin("question trace");
        writer.write(new Writer.Answer(brake.whichLease(), Instant.now(), Kind.JDL, forJdl, new Object[] {job, "a type", "{}"}, null, null, null, jdl));
        writer.write(new Writer.Answer(brake.whichLease() + 1, Instant.now(), Kind.TRACE, forTrace, null, null, null, null, trace));
        writing(writer);
        ended(jdl, trace);
        Recording.Kept dropped = (Recording.Kept) trace, statement = paths.named("database write").get(0);
        check("lease_ended".equals(dropped.error) && ((Recording.Kept) jdl).error == null, "the one of the other lease", jdl, trace);
        check(paths.below(trace).stream().map(span -> span.name).collect(Collectors.toList()).equals(List.of("wait for the writer")), "no write", paths.below(trace));
        check(dropped.end <= statement.start, "ended at once, not after the others are written", dropped.end - statement.start);
        check(paths.below(jdl).stream().anyMatch(span -> span.name.equals("write")), "the other is written", paths.below(jdl));

        brake.endLease(); // now every answer that comes is of another lease
        Spans.Span late = Spans.begin("question jdl");
        writer.write(new Writer.Answer(1, Instant.now(), Kind.JDL, forJdl, null, null, null, null, late));
        ended(late);
        for (long until = System.nanoTime() + 30_000_000_000L; paths.named("write answers").stream().anyMatch(span -> span.end == 0); Thread.sleep(20)) {
            check(System.nanoTime() < until, "the write does not end");
        }
        Recording.Kept whole = paths.named("write answers").get(1);
        check(whole.said.containsKey(Spans.Key.WRITE_DROPPED) && whole.links.equals(List.of(late)), "a write that says what it dropped", whole.said);
        check(paths.below(late).stream().noneMatch(span -> span.name.equals("write")), "no write", paths.below(late));
    }

    /** A status that the database refuses is counted by its write, also where the lease ends before the next one. */
    static void aRefusalBeforeTheLeaseEndsIsCounted(String[] args) throws Exception {
        Recording paths = Recording.start();
        long job = Long.parseLong(args[3]);
        Work.Missing one = new Work.Missing(Kind.STATUS, true, 0), other = new Work.Missing(Kind.STATUS, true, 0);
        Work work = new Work(one);
        Brake brake = new Brake(1, Path.of(args[2], "stop"));
        brake.lease(System.nanoTime() - 1, System.nanoTime() + 1_500_000_000L); // the database takes 3 s to refuse the first
        Writer writer = new Writer(landing(args), work, brake, new Metrics(brake));
        List<Work.Job> first = asked(work, one, job), second = asked(new Work(other), other, job + 1);
        Spans.Span refused = Spans.begin("question status"), dropped = Spans.begin("question status");
        writer.write(new Writer.Answer(brake.whichLease(), Instant.now(), Kind.STATUS, first, null, null, null, Map.of(job, expired(job)), refused));
        writer.write(new Writer.Answer(brake.whichLease(), Instant.now(), Kind.STATUS, second, null, null, null, Map.of(job + 1, expired(job + 1)), dropped));
        writing(writer);
        ended(refused, dropped);
        for (long until = System.nanoTime() + 30_000_000_000L; paths.named("write answers").get(0).end == 0; Thread.sleep(20)) {
            check(System.nanoTime() < until, "the write does not end");
        }
        check("refused".equals(((Recording.Kept) refused).error) && "lease_ended".equals(((Recording.Kept) dropped).error), "both", refused, dropped);
        Object counted = paths.named("write answers").get(0).said.get(Spans.Key.WRITE_REFUSED);
        check(Long.valueOf(1).equals(counted), "the one that was refused", counted);
    }

    private static Job expired(long id) throws ReflectiveOperationException {
        Job job = new Job();
        job.queueId = id;
        Field status = Job.class.getDeclaredField("status");
        status.setAccessible(true);
        status.set(job, JobStatus.EXPIRED);
        return job;
    }

    /** A course that cannot be read is an error of the reading; the row of trace is written all the same. */
    static void aCourseThatCannotBeReadIsAnErrorOfTheReading(String[] args) {
        Recording paths = Recording.start();
        Spans.Span reading = Spans.begin("read the answer");
        Usage course = Fetcher.course(1, null, new Metrics(new Brake(1, Path.of("stop"))), reading); // no text at all: not from CERN
        check(course == Usage.NONE, "without a course");
        check("java.lang.NullPointerException".equals(((Recording.Kept) reading).error), "said", paths.spans);
    }

    /** A trace read again that replaces nothing: nothing was to be written beside it, so nothing is missed. */
    static void aTraceThatReplacesNothingMissesNothing(String[] args) throws Exception {
        Recording paths = Recording.start();
        long job = Long.parseLong(args[3]);
        String text = "100 [trace     ]: Job inserted by central.example [Masterjob is 7]\n"
                + "200 [state     ]: Job state transition from ASSIGNED to STARTED\n"
                + "300 [proc      ]: 00:01:40 100 95.00 1.00 95.00 500.00 500.00 8 6 2000 1.00 500.00 500.00 1 1\n"
                + "400 [state     ]: Job state transition from SAVING to DONE |=| procinfotime: 400 \n";
        Object[] row = new Rows(Path.of(args[2], "traces")).trace(job, text, false);
        Landing db = landing(args);
        db.keepUsage(new Usage.Counts() {
            @Override
            public void courses(long rows, long lines) {
            }

            @Override
            public void coursesRefused(long traces) {
            }
        });
        db.writeWhile(() -> true);
        Spans.Span path = Spans.begin("question trace");
        List<Long> refused = new ArrayList<>();
        int written = db.writeDetails(Kind.TRACE, Map.of(job, row), Map.of(job, Instant.now()), Map.of(job, Usage.of(text)), Map.of(), refused::add, one -> path);
        check(written == 0 && refused.isEmpty(), "nothing is replaced", written, refused);
        check(((Recording.Kept) path).error == null, "and nothing is missed", path, paths.spans);
    }

    /** Below a root that is not recorded the recorder is not asked again, in another thread either. */
    @SuppressWarnings("try") // a scope is there to be closed
    static void belowARootThatIsNotRecordedNothingIsAsked(String[] args) throws Exception {
        AtomicInteger asked = new AtomicInteger();
        Spans.recordWith(new Spans.Recorder() {
            @Override
            Spans.Span begin(String name, boolean client, Spans.Span parent, long nanos, List<Spans.Span> links) {
                asked.incrementAndGet();
                return Spans.Span.UNSAMPLED;
            }

            @Override
            long[] counts() {
                return null;
            }

            @Override
            void stop(Throwable why) {
                throw new AssertionError("paths are stopped", why);
            }
        });
        Spans.Span root = Spans.begin("question made up");
        List<Spans.Span> below = new ArrayList<>();
        Thread text = new Thread(() -> {
            try (Spans.In in = root.in()) {
                below.add(Spans.begin("mask and pack the text"));
            }
        });
        text.start();
        text.join();
        try (Spans.In in = root.in()) {
            check(Spans.current() == root, "the current one, so that what begins next is below it", Spans.current());
            below.add(Spans.begin("wait for the brake"));
            below.add(Spans.call("GetJDL"));
            below.add(root.child("write"));
        }
        check(below.stream().allMatch(span -> span == Spans.Span.UNSAMPLED) && asked.get() == 1, "asked once", asked.get());
    }

    /** OpenTelemetry's recorder says so of a path that the sampler does not choose. */
    static void aPathThatIsNotChosenIsNotRecorded(String[] args) {
        Spans.open(System.getenv());
        check(Spans.begin("question made up") == Spans.Span.UNSAMPLED, "not chosen");
    }
}
