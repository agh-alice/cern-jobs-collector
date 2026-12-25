import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The collector: every change of status of every ALICE job, as CERN's central service reports it to MonALISA, becomes a
 * row of job_status_changes. It may be killed at any moment, run twice at the same time, and lose its database for hours:
 * docs/architecture.md.
 *
 * The threads: the source's own (which call StatusStream), one that writes (JobsWriter), and this one, which watches that
 * something arrives.
 */
final class JobsCollector {
    /** So long after the start without anything, another proxy is asked for. */
    private static final double NOTHING_YET = 60;
    /** So long after that it is given time. */
    private static final double PATIENCE = 60;
    /** So many in a row without a change in between, then a new Java machine may help where the library does not. */
    private static final int TRIES = 5;
    /** So long SIGTERM waits for what is not in the database yet. */
    private static final double LAST_WORDS = 20;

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
    private final JobsWriter writer;
    private volatile boolean subscribed;

    JobsCollector(Settings settings, Source source) {
        this.settings = settings;
        this.source = source;
        changes = new Changes(settings.mostChanges);
        metrics = new CollectorMetrics(changes);
        stream = new StatusStream(changes, metrics, settings.keepDays);
        writer = new JobsWriter(changes, new JobStatusTable(settings.url, settings.user, settings.secret), metrics, settings.keepDays);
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
            public void start(lia.Monitor.monitor.DataReceiver receiver) {
                Log.line("MONALISA_LOOKUP is 'none': subscribed to nothing, so it never becomes ready");
            }

            @Override
            public void otherProxy() {
            }
        };
    }

    void run() throws IOException, InterruptedException {
        // A thread that dies unexpectedly would leave a program that looks alive and does nothing.
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            e.printStackTrace();
            Runtime.getRuntime().halt(1);
        });
        Logger.getLogger("").setLevel(Level.WARNING);
        metrics.serve(settings.metricsPort, () -> subscribed && stream.results() > 0 && metrics.reachedWithin(30));
        new Thread(() -> {
            Pulse.beat();
            try {
                writer.run();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e); // nobody does that
            }
        }, "write").start();
        Runtime.getRuntime().addShutdownHook(new Thread(this::stop, "stop"));
        new Thread(() -> {
            try {
                source.start(stream);
                subscribed = true;
            } catch (Exception e) {
                throw new IllegalStateException("the subscription has failed", e);
            }
        }, "source").start();
        watch();
    }

    /**
     * A subscription that is lost gives no error: silence is the only sign of it. So after a silence it asks for another
     * proxy, which subscribes anew, and ends only when that does not help. Meanwhile everything else goes on.
     */
    private void watch() throws InterruptedException {
        long before = 0; // results at the last look
        long again = System.nanoTime(); // not before this
        int tries = 0;
        boolean said = false;
        for (;; Pulse.sleep(Time.nanos(0.5))) {
            stream.settle(false);
            long now = System.nanoTime();
            long results = stream.results();
            if (results > before) {
                tries = 0;
                again = now;
            }
            before = results;
            double limit = results == 0 ? NOTHING_YET : settings.silence;
            if (stream.silentNanos() < Time.nanos(limit) || now - again < 0) continue;
            if (tries < TRIES) {
                tries++;
                again = now + Time.nanos(PATIENCE);
                metrics.reconnected();
                Log.line("nothing for %.0f s: asking for another proxy, try %d of %d", stream.silentNanos() / 1e9, tries, TRIES);
                source.otherProxy();
                continue;
            }
            stream.settle(true);
            if (changes.waiting() == 0) {
                Log.line("still nothing after %d other proxies: ending, a new start may help", TRIES);
                Runtime.getRuntime().halt(1);
            }
            // Ending now would throw away what waits, and a new start cannot write it either.
            if (!said) Log.line("still nothing after %d other proxies: ending once the database has taken the %d changes that wait", TRIES, changes.waiting());
            said = true;
        }
    }

    /** SIGTERM: what has been received is written, then it ends well. */
    private void stop() {
        stream.close();
        stream.settle(true);
        long end = System.nanoTime() + Time.nanos(LAST_WORDS);
        try {
            while (changes.waiting() > 0 && System.nanoTime() - end < 0) Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int left = changes.waiting();
        if (left > 0) Log.line("ending with %d changes that the database has not taken", left);
        else Log.line("everything received is written: ending");
        Runtime.getRuntime().halt(0);
    }
}
