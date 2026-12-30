import alien.api.ServerException;
import alien.api.taskQueue.GetJDL;
import alien.api.taskQueue.GetPS;
import alien.api.taskQueue.GetTraceLog;
import alien.taskQueue.Job;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Asks CERN's JAliEn for the details of the jobs the collector has recorded, over several connections:
 * the JDL of every new job, the status of jobs that have gone silent, the trace of those that have ended, and that
 * once more when a job has reported since. It takes the place of the collector's own three loops and writes the same rows.
 * docs/operations/job-details-fetcher.md says how to run it.
 *
 * Its classes have no package because the image's Trace has none, and Java cannot import that from one.
 */
final class Fetcher {
    /**
     * The collector's own limit. The nightly ingest counts on it: after a failover it reads the jobs of the
     * last days again, by `last_update`, which for the same reason is never written here.
     */
    private static final String LAST_DAY = "last_update > now() - '1 day'::interval";
    /** Running jobs mostly report every two minutes to MLClient; the new collector hears only when their status changes. */
    private static final double SILENT = 300;
    /**
     * Of the jobs whose last report is 7 to 60 minutes old: how many, and which share of them, of 1, has each detail. `make verify`
     * asks the same (scripts/sql/complete.sql), and tests/test_completeness.py holds the two together. A job without a status or a
     * submit time lacks it: an avg would leave a NULL out, and say nearly 100% where most have none. Only a job that has its trace,
     * or whose status says so, has ended.
     */
    private static final String RECENT = "SELECT count(*), avg(jdl_set::int), avg((status IS NOT NULL)::int), avg((coalesce(job_submit_timestamp, 0) > 0)::int), "
            + "avg(trace_set::int) FILTER (WHERE trace_set OR status NOT IN ('WAITING', 'ASSIGNED', 'STARTED', 'RUNNING', 'SAVING', 'ZOMBIE')) "
            + "FROM job_info WHERE last_update BETWEEN now() - interval '60 minutes' AND now() - interval '7 minutes'";

    /**
     * How long, in seconds, a confirmation that no other fetcher is at work counts. The one that has it stops by its own
     * clock after that, whatever has become of the database, and the next one waits longer than that before it begins.
     *
     * With two primaries, each would have a lock to give. Why there is no second fetcher in that minute:
     * docs/operations/job-details-fetcher.md, section 2.
     */
    private static final double LEASE = 15;
    private static final double BEFORE_THE_FIRST = LEASE + 5;
    /** So many answers in a row without enough memory for them: then it is not one huge trace. */
    private static final int OUT_OF_MEMORY = 3;
    /** A first question that comes so many seconds after its job had become due is late, as the alert JobDetailsLate has it. */
    private static final double LATE = 1200;
    /** A computing element as CERN names one: only what has this shape goes into a path, as a trace holds what jobs print. */
    private static final Pattern ELEMENT = Pattern.compile("ALICE::[\\w-]{1,40}::[\\w-]{1,40}");

    /** Something done over and over: every so many seconds, and more seldom, but at least every minute, when it takes long. */
    private static class Turn {
        final double every;
        long next = System.nanoTime();

        Turn(double every) {
            this.every = every;
        }

        boolean due() {
            return System.nanoTime() - next >= 0;
        }

        /**
         * With millions of jobs a look takes seconds. Neither this program nor the database is to spend much more than 5% of its
         * time on it. One that failed is tried again after 15 seconds.
         */
        void done(long began, boolean well) {
            long took = System.nanoTime() - began;
            next = began + Time.nanos(well ? every : Math.min(every, 15));
            if (took > 1_000_000_000L) next = Math.max(next, began + took + Math.min(20 * took, Time.nanos(60)));
        }
    }

    /** One question to the database. */
    private static final class Look extends Turn {
        final String name; // in its span: "look " and this
        final Work.Missing missing;
        final String query;

        Look(String name, Work.Missing missing, double every, String query) {
            super(every);
            this.name = name;
            this.missing = missing;
            this.query = query;
        }
    }

    private final Map<String, String> env = System.getenv();
    /**
     * So long, in seconds, a job that has been seen to run is left alone; 0: not at all, its status is asked for again after
     * 1, 2, 4 minutes and so on. The chart gives an hour where MLClient is off: the new collector tells the end of a job, which
     * moves last_update, so that only an end that it does not hear is left to find by asking. MLClient's reports only stop, and
     * may long before a job ends: there asking is the only way to learn of it.
     */
    private final double runningAsk = env.getOrDefault("RUNNING_ASK_SECONDS", "").isEmpty() ? 0 : number("RUNNING_ASK_SECONDS");
    private final String longSilent = " AND last_update < now() - interval '" + Time.millis(SILENT) + " ms'";
    private final String silent = longSilent + " AND " + LAST_DAY;
    /** Its status, read after its last report and less than runningAsk ago, was not a final one: it runs. */
    private final String seenRunning = "(status_read_at > last_update AND status_read_at > now() - interval '" + Time.millis(runningAsk)
            + " ms' AND status NOT IN (" + Rows.FINAL + "))";
    /** Its status, read after its last report, is a final one: it has ended. */
    private static final String ENDED = "(status_read_at > last_update AND status IN (" + Rows.FINAL + ")) IS TRUE";
    /** What a look says of each job: its number, how long it has been silent, and whether it has ended. */
    private final String silentSince = "SELECT job_id, extract(epoch FROM now() - last_update)::int, " + ENDED + " FROM job_info WHERE ";
    /** The first three have a partial index each, which the chart creates. */
    private final Look[] looks = {
        new Look("jdl", new Work.Missing(Kind.JDL, false, 0), 0, "SELECT job_id, 0, false FROM job_info WHERE jdl_set IS FALSE AND " + LAST_DAY),
        new Look("status", new Work.Missing(Kind.STATUS, true, 900), 0, silentSince + "trace_set IS FALSE" + silent + (runningAsk > 0 ? " AND " + seenRunning + " IS NOT TRUE" : "")),
        // Failed jobs can be started again, and end differently: Work.Missing. This one reads those of all the days in the table,
        // and the first question comes an hour after the last report.
        // Those that have reported since are the next look's.
        new Look("status of failed", new Work.Missing(Kind.STATUS, false, 900), 1800, silentSince + "trace_set IS TRUE AND status IS DISTINCT FROM 'DONE'"
                + " AND (trace_read_at < last_update) IS NOT TRUE" + silent),
        // Those that have reported since their trace was asked for, and those found DONE since: a job that failed and is DONE has
        // run again, also if it never reported. Work.Missing. No index can serve this, as none may name last_update
        // (job-details-indexes.sql): it reads the whole table, as measure() does.
        new Look("traces again", Work.Missing.reread(), 600, silentSince + "trace_set IS TRUE AND (trace_read_at < last_update"
                + " OR status = 'DONE' AND status_read_at > coalesce(trace_read_at, '-infinity'))" + silent),
        // The rows from before trace_read_at whose job has reported long after their trace ended: each comes until it has its
        // note. A job that has started again after that looks the same, so its status comes first, as above. CERN keeps a trace
        // for five days, so this one, unlike all others, goes that far back.
        new Look("old traces", Work.Missing.old(), 1800, "SELECT job_id, extract(epoch FROM now() - last_update)::int, " + ENDED + " FROM job_info JOIN trace USING (job_id) "
                + "WHERE trace_set IS TRUE AND trace_read_at IS NULL AND finalTimestamp < 1000 * (extract(epoch FROM last_update::timestamptz) - 1800)"
                + longSilent + " AND last_update > now() - '5 days'::interval"),
    };
    private final Work work = new Work(runningAsk, Arrays.stream(looks).map(look -> look.missing).toArray(Work.Missing[]::new));
    private final Brake brake = new Brake(number("MAX_REQUESTS_PER_SECOND"), mean(), Paths.get(need("STATE_DIR"), "stop"));
    private final Metrics metrics = new Metrics(brake);
    /** Whether the course of each job's CPU, memory and disk is kept (Usage). On unless it says false. */
    private final boolean usage = unlessFalse("KEEP_USAGE");
    /** The text of each trace, masked and packed (TraceText); null where KEEP_TEXT says false. */
    private final Texts texts;
    private final Writer writer;
    private final BooleanSupplier coursesWritten; // whether they reach trace_usage
    private final Rows rows = new Rows(Paths.get(need("STATE_DIR"), "traces"));
    private final String url = "jdbc:postgresql://" + need("POSTGRES_HOST") + ":" + need("POSTGRES_PORT") + "/" + need("POSTGRES_DB");
    private final Properties login = new Properties();
    private final AtomicInteger outOfMemory = new AtomicInteger(); // in a row

    private Fetcher() throws IOException {
        login.setProperty("user", need("POSTGRES_USER"));
        login.setProperty("password", need("POSTGRES_PASSWORD"));
        Landing answers = new Landing(url, login, 10); // as in hold(): a database this slow ends the lease, too
        if (runningAsk > 0) answers.noteWhenSeenRunning();
        if (usage) answers.keepUsage(metrics);
        boolean text = unlessFalse("KEEP_TEXT");
        if (text) answers.keepTexts(metrics);
        writer = new Writer(answers, work, brake, metrics);
        coursesWritten = answers::writesCourses;
        texts = text ? new Texts(metrics, writer) : null;
        if (texts != null) metrics.textsWaiting(texts::waiting);
    }

    private String need(String name) {
        String value = env.get(name);
        if (value == null || value.isEmpty()) throw new IllegalArgumentException(name + " is not set");
        return value;
    }

    /** Digits only, so that this program and the chart that checks the limits read the same. Else it stops here, and asks nothing. */
    private double number(String name) {
        if (!need(name).matches("\\d+(\\.\\d+)?")) throw new IllegalArgumentException(name + " is not a number: '" + need(name) + "'");
        return Double.parseDouble(need(name));
    }

    /** A switch that is on: "true" or "false", nothing else, so that a mistake does not pass for one of them. Unset is on. */
    private boolean unlessFalse(String name) {
        String value = env.getOrDefault(name, "");
        if (!value.matches("|true|false")) throw new IllegalArgumentException(name + " is not true or false: '" + value + "'");
        return !value.equals("false");
    }

    /** The most requests a second on average over a day. Unset: as many as may be, or the most in a second if that is less. */
    private double mean() {
        String name = "MEAN_REQUESTS_PER_SECOND"; // the one setting that may be left out
        return env.getOrDefault(name, "").isEmpty() ? Math.min(number("MAX_REQUESTS_PER_SECOND"), Brake.MOST_ON_AVERAGE) : number(name);
    }

    public static void main(String[] args) throws Exception {
        // A thread that dies unexpectedly would leave a program that looks alive and does nothing.
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            Log.line("a thread has died, %s: %s", thread.getName(), Log.way(e));
            Runtime.getRuntime().halt(1);
        });
        Logger.getLogger("").setLevel(Level.WARNING); // the library and Trace write job details at INFO
        Fetcher fetcher;
        try {
            fetcher = new Fetcher();
        } catch (IllegalArgumentException e) {
            // a setting that will not do: said in full, as nothing of CERN's has been read yet that it could quote
            Log.line("ending: %s", e.getMessage());
            Runtime.getRuntime().halt(1);
            return;
        }
        fetcher.run();
    }

    private void run() throws Exception {
        double connections = number("MAX_CONNECTIONS");
        if (connections > Jalien.MOST_CONNECTIONS || connections != Math.rint(connections)) {
            throw new IllegalArgumentException(connections + " connections: 0 to " + Jalien.MOST_CONNECTIONS + " are allowed");
        }
        String server = need("JALIEN_SERVER"); // no default: nothing may reach CERN by accident
        Jalien.loadKey();
        Spans.open(env); // before the threads, whose first spans it records
        Log.line("at most %s requests a second over %.0f connections", env.get("MAX_REQUESTS_PER_SECOND"), connections);
        if (runningAsk > 0) Log.line("the ends of jobs are told: one that is seen to run is asked about again after %.0f s", runningAsk);
        metrics.serve(Integer.parseInt(need("METRICS_PORT")));
        start("hold", () -> hold(new Landing(url, login, 10)));
        start("look", () -> look(new Landing(url, login, 90)));
        start("measure", () -> measure(new Landing(url, login, 40)));
        start("write", writer::run);
        start("watch", () -> Jalien.watch(brake));
        for (int i = 0; i < Texts.THREADS && texts != null; i++) start("text-" + i, texts::make);
        boolean asks = brake.limit() > 0 && brake.mean() > 0; // else a thread would take jobs and hold them for ever
        for (int i = 0; i < connections && asks; i++) start("fetch-" + i, () -> fetch(new Jalien(server, brake, metrics)));
    }

    interface Endless {
        void run() throws InterruptedException;
    }

    static void start(String name, Endless task) {
        new Thread(() -> {
            Pulse.beat(); // from here on it is expected to turn
            try {
                task.run();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e); // nobody does that
            }
        }, name).start();
    }

    /**
     * Keeps this the only fetcher at work, so that two of them can never use the limit twice. The lock in the database
     * is not enough for that: after a failover, or when the network is cut, the database gives it to the next one while this
     * one still believes it has it. So a yes from the database counts for LEASE seconds from when it was asked, and whoever
     * gets the lock waits until any yes given before has run out.
     */
    private void hold(Landing db) throws InterruptedException {
        String said = "";
        boolean had = false;
        long from = 0;
        for (;; Pulse.sleep(Time.steady(2))) {
            long asked = System.nanoTime();
            String say;
            try {
                boolean yes = db.only();
                if (yes && !had) from = System.nanoTime() + Time.steady(BEFORE_THE_FIRST);
                if (yes) brake.lease(from, asked + Time.steady(LEASE));
                else brake.endLease();
                had = yes;
                say = yes ? "no other fetcher is at work: this one begins after " + (int) BEFORE_THE_FIRST + " seconds" : "another fetcher is at work: waiting for it to end";
            } catch (SQLException e) {
                brake.endLease();
                had = false;
                db.close();
                say = "no database, so no requests: " + e.getMessage();
            }
            if (!say.equals(said)) Log.line("%s", say);
            said = say;
        }
    }

    /** Finds out what is missing, over and over. */
    private void look(Landing db) throws InterruptedException {
        Turn lineUp = new Turn(0);
        long dictionary = System.nanoTime(); // when to look for a newer one
        // every second while it is not known whether there is one: the traces meanwhile are without their texts
        for (;; Pulse.sleep(Time.nanos(texts != null && !texts.known() ? 1 : 5))) {
            if (!brake.leased()) {
                work.stop();
                continue;
            }
            // before the looks, so that the first trace of this run has its text
            if (texts != null && System.nanoTime() - dictionary >= 0) {
                texts.takeUp(db);
                dictionary = System.nanoTime() + Time.nanos(texts.known() ? 60 : 1);
            }
            for (Look look : looks) if (look.due() && brake.leased()) lookAt(look, db);
            if (!lineUp.due() || !brake.leased()) continue;
            long began = System.nanoTime();
            work.lineUp();
            metrics.looked(work.summary(), writer.waiting());
            lineUp.done(began, true);
        }
    }

    private void lookAt(Look look, Landing db) {
        long began = System.nanoTime();
        boolean well = false;
        int[] found = new int[1];
        try (Spans.Span span = looking(look.name)) {
            try {
                db.read(look.query, (job, seconds, ended) -> {
                    found[0]++;
                    work.found(look.missing, began, job, seconds, ended);
                });
                work.foundAll(look.missing, began);
                well = true;
                span.set(Spans.Key.LOOK_JOBS, found[0]);
            } catch (SQLException e) {
                // The others go on, and this one is tried again soon: JobDetailsLooksFail counts.
                Landing.failed(span, e);
                db.close();
                metrics.lookFailed();
                Log.line("a look at the database failed, %s: %s", look.query, Landing.said(e));
            }
        }
        look.done(began, well);
    }

    private static Spans.Span looking(String name) {
        return Spans.call("look " + name).set(Spans.Key.LOOK, name).set(Spans.Key.DB_SYSTEM, "postgresql").set(Spans.Key.DB_TABLE, "job_info");
    }

    /**
     * How complete the recent jobs are, by the rows and not by what this program remembers. last_update has no index, and is
     * not to get one, so this reads the whole table: every ten minutes, at most 30 seconds, and in a thread and over a
     * connection of its own, so that no look waits for it. One that fails is tried again ten minutes later, not sooner.
     */
    private void measure(Landing db) throws InterruptedException {
        for (long next = System.nanoTime();; Pulse.sleep(Time.nanos(5))) {
            if (!brake.leased() || System.nanoTime() - next < 0) continue;
            next = System.nanoTime() + Time.nanos(600);
            try (Spans.Span span = looking("measure")) {
                try {
                    double[] recent = db.row(RECENT, 30);
                    metrics.measured(recent);
                    span.set(Spans.Key.LOOK_JOBS, (long) recent[0]);
                } catch (SQLException e) {
                    Landing.failed(span, e);
                    metrics.lookFailed();
                    Log.line("a look at the database failed, %s: %s", RECENT, Landing.said(e));
                } finally {
                    db.close(); // ten minutes later it could be dead without anybody having noticed
                }
            }
        }
    }

    /** One connection to CERN: take a question, ask it, hand the answer to the writer. */
    private void fetch(Jalien cern) throws InterruptedException {
        for (;; Pulse.beat()) {
            List<Work.Job> jobs = work.next();
            if (jobs != null) fetch(jobs, cern);
            else cern.tidy();
        }
    }

    @SuppressWarnings("try") // a scope is there to be closed
    private void fetch(List<Work.Job> jobs, Jalien cern) throws InterruptedException {
        Kind kind = jobs.get(0).next;
        Spans.Span path = question(kind, jobs);
        boolean handedOn = false; // the writer ends the path then
        try {
            try (Spans.In in = path.in()) {
                handedOn = kind == Kind.STATUS ? statuses(jobs, cern, path) : details(jobs, kind, cern, path);
            }
            metrics.asked(kind, "ok");
            outOfMemory.set(0);
        } catch (LinkageError e) {
            throw e; // the program does not fit the image: no job is to blame, and it ends
        } catch (Rows.Nothing e) {
            metrics.asked(kind, "in_vain");
            path.set(Spans.Key.RESULT, "in_vain").set(Spans.Key.IN_VAIN, e.sort);
            inVain(jobs, kind, e, jobs.size() > 1, false, path);
        } catch (IOException | ServerException | RuntimeException | Error e) { // Error: too deep for the parser, or too large
            // One huge trace must not restart the program for ever: it is given up. A memory that stays full must.
            if (e instanceof OutOfMemoryError && outOfMemory.incrementAndGet() >= OUT_OF_MEMORY) throw (OutOfMemoryError) e;
            // Whatever CERN fails to do counts, however often for the same job. That we cannot read an answer does not.
            if (e instanceof ServerException || e instanceof IOException && !(e instanceof Jalien.NoConnection || e instanceof Jalien.Unreadable)) brake.failed();
            metrics.asked(kind, "failed");
            path.set(Spans.Key.RESULT, "failed").failed(e);
            inVain(jobs, kind, e, true, true, path);
        } finally {
            if (!handedOn) path.end();
        }
    }

    /**
     * The first span of the path of a question: which jobs it is about, and how long they have waited. Nothing that goes wrong
     * with it may cost the question: then paths are off, and the question is asked.
     */
    private Spans.Span question(Kind kind, List<Work.Job> jobs) {
        try {
            return described(kind, jobs);
        } catch (Throwable e) { // what the recorder does not catch: the list of the jobs, with the memory full
            Spans.stop(e);
            return Spans.Span.NONE;
        }
    }

    private Spans.Span described(Kind kind, List<Work.Job> jobs) {
        Spans.Span path = Spans.begin("question " + kind.label);
        if (!path.recorded()) return path;
        long now = System.nanoTime();
        int attempt = 1;
        double waited = -1;
        boolean late = false;
        for (Work.Job job : jobs) {
            attempt = Math.max(attempt, job.vain + 1);
            double unasked = job.unasked(now);
            waited = Math.max(waited, unasked);
            late |= !job.backlog && unasked * 1e9 > Time.nanos(LATE);
        }
        path.set(Spans.Key.KIND, kind.label).set(Spans.Key.JOBS, jobs.size()).set(Spans.Key.ATTEMPT, attempt)
                .set(Spans.Key.REREAD, jobs.stream().anyMatch(job -> job.reread)).set(Spans.Key.BACKLOG, jobs.stream().anyMatch(job -> job.backlog));
        if (jobs.size() == 1) path.set(Spans.Key.JOB, jobs.get(0).id);
        else path.set(Spans.Key.JOB_IDS, jobs.stream().mapToLong(job -> job.id).toArray());
        if (waited >= 0) path.set(Spans.Key.WAITED, waited);
        if (late) path.failed("late");
        return path;
    }

    /** Our own words, and those about a connection, as they are; of anything else only the sort (Log.sort). */
    private static String said(Throwable why) {
        if (why instanceof Rows.Nothing) return why.getMessage();
        boolean connection = why instanceof Jalien.NoConnection || why instanceof IOException && !(why instanceof Jalien.Unreadable);
        return connection ? why.toString() : Log.sort(why);
    }

    private void inVain(List<Work.Job> jobs, Kind kind, Throwable why, boolean tell, boolean oneOfThem, Spans.Span path) {
        int givenUp = work.inVain(jobs, oneOfThem);
        if (givenUp > 0) path.set(Spans.Key.GIVEN_UP, givenUp).failed("given_up", why);
        // A later run's trace that is not to be had, for whatever reason: the row stays, and so does trace_read_at.
        if (kind == Kind.TRACE && givenUp > 0 && jobs.get(0).reread) metrics.readAgain(0, 0, 1);
        if (!tell && givenUp == 0) return;
        Log.line("%s of %d%s: %s%s%s", kind.label, jobs.get(0).id, jobs.size() > 1 ? " and " + (jobs.size() - 1) + " others" : "", said(why),
                givenUp > 0 ? ". Giving up on " + givenUp : "", path.ids());
    }

    /** @return whether the answer is on its way to the writer, which ends the path then */
    @SuppressWarnings("try") // the span of reading is there to be closed
    private boolean details(List<Work.Job> one, Kind kind, Jalien cern, Spans.Span path) throws Rows.Nothing, IOException, ServerException, InterruptedException {
        long job = one.get(0).id;
        Object[] row;
        String text = null; // of a trace
        String jdl = null;
        if (kind == Kind.JDL) jdl = cern.ask(kind, user -> new GetJDL(user, job, true)).getJDL();
        else text = cern.ask(kind, user -> new GetTraceLog(user, job)).getTraceLog();
        boolean traced;
        Usage course;
        try (Spans.Span reading = Spans.begin("read the answer")) {
            row = kind == Kind.JDL ? rows.jdl(job, jdl) : rows.trace(job, text, one.get(0).takenAsItIs());
            // Read again: without a row it would only be noted as read, and the row of the earlier run would pass for this one's.
            // And while a later run goes on that the log does not call a resubmission, the row would be a mixture of the two.
            // (A first reading keeps such a row: better than none.)
            if (kind == Kind.TRACE && one.get(0).reread) {
                if (row == null) throw new Rows.Nothing("no_row", "no row can be made of this trace");
                if (Rows.goesOn(row)) throw new Rows.Nothing("goes_on", "the trace has no end yet: a run goes on");
            }
            // only now: a trace of which a run goes on is not read for its course
            traced = kind == Kind.TRACE && row != null;
            course = traced && usage ? course(job, text, metrics, reading) : null;
        }
        // by CERN's name of it: the site is named in the database
        String element = kind == Kind.TRACE && path.recorded() ? Rows.element(row) : null;
        if (element != null && ELEMENT.matcher(element).matches()) path.set(Spans.Key.ELEMENT, element);
        // the lines of the course leave the text only where they are written elsewhere
        List<String> given = course != null && coursesWritten.getAsBoolean() ? course.given : List.of();
        Usage lists = course == null ? null : course.withoutText(); // an answer that waits holds no text of the trace
        long lease = cern.lease();
        Instant sent = cern.sent();
        Function<TraceText, Writer.Answer> answer = words -> new Writer.Answer(lease, sent, kind, one, row, lists, words, null, path);
        path.set(Spans.Key.RESULT, "ok"); // before it is handed on: then it is the writer's
        if (traced && texts != null) texts.write(job, text, given, answer);
        else writer.write(answer.apply(null));
        return true;
    }

    /** The course in the trace. Nothing that is wrong with reading it may cost the job its row of trace. */
    static Usage course(long job, String text, Metrics metrics, Spans.Span reading) {
        try {
            Usage course = Usage.of(text);
            if (course.lines == 0) metrics.noCourse();
            return course;
        } catch (RuntimeException | StackOverflowError e) {
            reading.failed(e);
            Log.line("trace of %d: its course cannot be read: %s%s", job, Log.sort(e), reading.ids());
            return Usage.NONE;
        }
    }

    /** @return as details */
    @SuppressWarnings("try")
    private boolean statuses(List<Work.Job> jobs, Jalien cern, Spans.Span path) throws Rows.Nothing, IOException, ServerException, InterruptedException {
        List<Long> ids = jobs.stream().map(j -> j.id).collect(Collectors.toList());
        List<Job> answer = cern.ask(Kind.STATUS, user -> new GetPS(user, null, null, null, null, null, ids, null, ids.size())).returnPS();
        Map<Long, Job> known = new HashMap<>();
        Map<Boolean, List<Work.Job>> listed;
        try (Spans.Span reading = Spans.begin("read the answer")) {
            if (answer == null) answer = List.of(); // no list at all is as good as an empty one
            for (Job job : answer) if (job.status() != null) known.put(job.queueId, job);
            known.keySet().retainAll(new HashSet<>(ids)); // nobody else's
            listed = jobs.stream().collect(Collectors.partitioningBy(j -> known.containsKey(j.id)));
        }
        metrics.listed(listed.get(true).size(), listed.get(false).size());
        metrics.queued(known.values());
        path.set(Spans.Key.LISTED, listed.get(true).size()).set(Spans.Key.NOT_LISTED, listed.get(false).size());
        if (listed.get(true).isEmpty() && jobs.size() > 1) throw new Rows.Nothing("none_listed", "CERN lists none of these jobs");
        work.notListed(listed.get(false));
        path.set(Spans.Key.RESULT, "ok");
        if (listed.get(true).isEmpty()) return false;
        writer.write(new Writer.Answer(cern.lease(), cern.sent(), Kind.STATUS, listed.get(true), null, null, null, known, path));
        return true;
    }
}
