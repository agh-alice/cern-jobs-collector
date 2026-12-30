import lia.Monitor.monitor.DataReceiver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The collector: every change of status of every ALICE job, as CERN's central service reports it to MonALISA, becomes a
 * row of job_status_changes. CERN's own counts of jobs by site, every two minutes, become rows of job_counts, unless they
 * are switched off. With JOB_INFO=on the jobs that run get their rows in job_info, too, from which the job details fetcher
 * takes its work. It may be killed at any moment, run twice at the same time, and lose its database for hours:
 * docs/architecture.md.
 *
 * The threads: the source's own (which call StatusStream and JobCounts), one that writes (JobsWriter), and this one, which
 * watches that changes arrive.
 */
final class JobsCollector {
    /** So long after the start without anything, it counts as silent. */
    private static final double NOTHING_YET = 60;
    /** So often a deaf one, which hears nothing while the other one does, asks for another proxy; times chance. */
    private static final double DEAF = 60;
    /** So long SIGTERM waits for what is not in the database yet. */
    private static final double LAST_WORDS = 20;
    /** Rows of counts that may wait for the database: two days of all sites. */
    private static final int MOST_COUNTS = Integer.getInteger("collector.mostCounts", 100_000);

    /** From the environment. A wrong or missing one ends the program, saying which. */
    static final class Settings {
        final Map<String, String> env;
        final String url;
        final String user;
        final String secret; // of the database
        final Path stateDir;
        final String lookup;
        final String group;
        final int metricsPort;
        final int history;
        final int silence;
        final int keepDays;
        final int mostChanges;
        final boolean counts;
        final int countsHistory;
        final boolean jobInfo;

        Settings(Map<String, String> env) {
            this.env = env;
            url = "jdbc:postgresql://" + need("POSTGRES_HOST") + ":" + number("POSTGRES_PORT", null, 1, 65_535) + "/" + need("POSTGRES_DB");
            user = need("POSTGRES_USER");
            secret = need("POSTGRES_PASSWORD");
            stateDir = Paths.get(need("STATE_DIR"));
            if (!Files.isDirectory(stateDir) || !Files.isWritable(stateDir)) throw new IllegalArgumentException("STATE_DIR is not a directory to write into: " + stateDir);
            lookup = env.getOrDefault("MONALISA_LOOKUP", "monalisa.cern.ch");
            group = env.getOrDefault("MONALISA_GROUP", "alice");
            if (lookup.isBlank()) throw new IllegalArgumentException("MONALISA_LOOKUP is empty; 'none' subscribes to nothing");
            if (group.isBlank()) throw new IllegalArgumentException("MONALISA_GROUP is empty");
            metricsPort = number("METRICS_PORT", "9405", 1, 65_535);
            history = number("HISTORY_SECONDS", "960", 0, 86_400);
            silence = number("SILENCE_SECONDS", "30", 1, 86_400);
            keepDays = number("KEEP_DAYS", "7", 0, 36_500);
            mostChanges = number("MAX_CHANGES_IN_MEMORY", "2000000", 1, 100_000_000);
            counts = onOrOff("COUNTS", "on");
            jobInfo = onOrOff("JOB_INFO", "off");
            // More than CERN delivers for the sites: 10,000 values a predicate, so 10,000 / (68 sites x 6 names) sets of
            // 2 minutes, some 49 minutes. For all jobs the hour comes whole.
            countsHistory = number("COUNTS_HISTORY_SECONDS", "3600", 0, 86_400);
        }

        private boolean onOrOff(String name, String byDefault) {
            String value = env.getOrDefault(name, byDefault);
            if (!value.equals("on") && !value.equals("off")) throw new IllegalArgumentException(name + " is neither 'on' nor 'off': '" + value + "'");
            return value.equals("on");
        }

        private String need(String name) {
            String value = env.get(name);
            if (value == null || value.isEmpty()) throw new IllegalArgumentException(name + " is not set");
            return value;
        }

        private int number(String name, String byDefault, int least, int most) {
            String value = byDefault == null ? need(name) : env.getOrDefault(name, byDefault);
            if (!value.matches("\\d{1,9}") || Integer.parseInt(value) < least || Integer.parseInt(value) > most) {
                throw new IllegalArgumentException(name + " is not a number from " + least + " to " + most + ": '" + value + "'");
            }
            return Integer.parseInt(value);
        }
    }

    private final Settings settings;
    private final Source source;
    private final Changes changes;
    private final CollectorMetrics metrics;
    private final StatusStream stream;
    private final DataReceiver receiver; // of everything that MonALISA sends
    private final JobCounts counts; // null: switched off
    private final JobInfo jobInfo; // null: switched off
    private final JobsWriter writer;
    private final Set<Thread> ours = ConcurrentHashMap.newKeySet(); // a death among these ends the program
    /** Two that run side by side are not to act in the same second. `-Dcollector.seed` fixes it for a test. */
    private final Random chance = Long.getLong("collector.seed") == null ? new Random() : new Random(Long.getLong("collector.seed"));
    private volatile boolean subscribed;
    private volatile boolean wasReady;

    JobsCollector(Settings settings, Source source) {
        this.settings = settings;
        this.source = source;
        changes = new Changes(settings.mostChanges);
        metrics = new CollectorMetrics(changes, settings.counts, settings.jobInfo);
        counts = settings.counts ? new JobCounts(metrics, MOST_COUNTS) : null;
        jobInfo = settings.jobInfo ? new JobInfo(metrics) : null;
        JobStatusTable table = new JobStatusTable(settings.url, settings.user, settings.secret, jobInfo);
        writer = new JobsWriter(changes, table, metrics, settings.keepDays, counts, new CollectorPaths(changes, metrics, jobInfo, settings.lookup));
        stream = new StatusStream(changes, metrics, settings.keepDays, writer::newestInTable, writer::lookFor);
        receiver = counts == null ? stream : counts.before(stream);
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        Settings settings = new Settings(System.getenv());
        // Before any class of MonALISA's library is loaded.
        Source source = settings.lookup.equals("none") ? nobody() : new MonalisaSource(settings);
        new JobsCollector(settings, source).run();
    }

    /** For a start that is to reach nobody, as when the image is tried out. */
    private static Source nobody() {
        return new Source() {
            @Override
            public void start(DataReceiver receiver) {
                Log.line("MONALISA_LOOKUP is 'none': subscribed to nothing, so it never becomes ready");
            }

            @Override
            public void otherProxy() {
            }
        };
    }

    void run() throws IOException, InterruptedException {
        // A thread of ours that dies unexpectedly would leave a program that looks alive and does nothing. One of the
        // library's may die and the changes still come: it is counted, and silence would end us if they did not.
        ours.add(Thread.currentThread());
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            boolean one = ours.contains(thread);
            try {
                if (!one) metrics.libraryError();
                Log.line("a thread of %s has died, %s: %s", one ? "ours" : "the library", thread.getName(), Log.way(e));
            } finally {
                if (one) Runtime.getRuntime().halt(1);
            }
        });
        Logger.getLogger("").setLevel(Level.WARNING);
        Log.onlyOurs(); // the library prints hundreds of lines about its connections to standard output
        // After the logging is set up, and before the threads, whose first spans it records; sent at the end by stop().
        Spans.open(settings.env, "jobs-collector", false);
        metrics.serve(settings.metricsPort, this::ready, task -> {
            Thread thread = new Thread(task, "pages");
            thread.setDaemon(true);
            ours.add(thread);
            return thread;
        });
        start("write", () -> {
            try {
                writer.run();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e); // nobody does that
            }
        });
        Runtime.getRuntime().addShutdownHook(new Thread(this::stop, "stop"));
        start("source", () -> {
            try {
                source.start(receiver);
                subscribed = true;
            } catch (Exception e) {
                throw new IllegalStateException("the subscription has failed", e);
            }
        });
        watch();
    }

    private void start(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        ours.add(thread);
        thread.start();
    }

    /**
     * From the first time that it has heard something and reached the table, and then for good: nobody sends us requests,
     * and "not ready" only tells Kubernetes that it may take the pod away, with all that waits in its memory.
     */
    private boolean ready() {
        if (!wasReady) wasReady = subscribed && stream.heard() > 0 && metrics.everReached();
        return wasReady;
    }

    private double between(double least, double most) {
        return least + chance.nextDouble() * (most - least);
    }

    /**
     * A subscription that is lost gives no error: silence is the only sign of it. Only a change newer than all before
     * breaks a silence; the past that comes with a new proxy does not. If the table has something newer than we have, the
     * other collector hears and we are deaf: another proxy at once, then every minute. If it has not, CERN is silent, or
     * both of us are deaf: the connection is kept for some minutes before another proxy is tried. Only after a quarter of
     * an hour does it end, to begin anew: longer than the 10 minutes after which Kubernetes forgets its back-off.
     */
    private void watch() throws InterruptedException {
        double end = between(15, 20) * 60;
        long heard = 0;
        long asked = 0; // when another proxy was last asked for in this silence; 0: not yet
        boolean askedAsDeaf = false;
        double pause = 0;
        double patience = 0; // while nobody hears anything
        long ending = 0; // since when, or 0
        for (;; Pulse.sleep(Time.nanos(0.5))) {
            stream.settle(false);
            stream.checkGap();
            if (counts != null) counts.settle(); // here: also while the database is away
            writer.breakOffIfStuck();
            long now = System.nanoTime();
            long heardNow = stream.heard();
            long silent = stream.silentNanos();
            if (heardNow > heard || silent < Time.nanos(heardNow == 0 ? NOTHING_YET : settings.silence)) {
                heard = heardNow;
                asked = 0;
                askedAsDeaf = false;
                patience = 0;
                if (ending != 0) writer.finish(false);
                ending = 0;
                continue;
            }
            if (silent >= Time.nanos(end)) {
                if (ending == 0) {
                    Log.line("nothing for %.0f minutes: ending once everything is written, a new start may help", end / 60);
                    ending = now;
                    stream.settle(true);
                    writer.finish(true);
                }
                if (writer.finishedSince(ending)) halt(1);
                continue;
            }
            boolean deaf = writer.newestInTable() > stream.newestHeard();
            if (patience == 0) patience = between(2, 4) * 60;
            boolean due;
            if (deaf) due = !askedAsDeaf || now - asked >= Time.nanos(pause);
            else due = asked == 0 ? silent >= Time.nanos(patience) : now - asked >= Time.nanos(patience);
            if (!due) continue;
            asked = now;
            askedAsDeaf = deaf;
            pause = DEAF * between(0.75, 1.25);
            metrics.reconnected(silent / 1e9, deaf);
            Log.line("nothing for %.0f s, %s: asking for another proxy", silent / 1e9, deaf ? "while the table has newer changes" : "and nothing newer in the table either");
            source.otherProxy();
        }
    }

    /** SIGTERM: what has been received is written, then it ends well. If something had to be left, it says so and ends with 1. */
    private void stop() {
        long since = System.nanoTime();
        stream.close();
        stream.settle(true);
        writer.finish(true);
        try {
            while (!writer.finishedSince(since) && System.nanoTime() - since < Time.nanos(LAST_WORDS)) Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (jobInfo != null && jobInfo.waiting() > 0) Log.line("ending with %d jobs that job_info has not got", jobInfo.waiting());
        if (writer.finishedSince(since)) {
            Log.line("everything received is written: ending");
            halt(0);
        }
        Log.line("ending with %d changes that the database has not taken, and what was written lately may not be there", changes.waiting());
        halt(1);
    }

    /** Ends the program; the paths that wait are sent first, for a moment at most. */
    private static void halt(int status) {
        Spans.end();
        Runtime.getRuntime().halt(status);
    }
}
