import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The only way out to CERN, for all connections together.
 *
 * The limit holds by construction: a request is written to its connection while holding `turn`, and
 * the next one waits there until its time has come. So neither a pause of the JVM nor many threads
 * waking up at once can send a burst.
 *
 * There are two limits: the most in a second, and the mean over a day. Where the first is above the second, what goes out
 * above the mean comes from an allowance (Allowance), and once that is used up, what fills it is the speed. It only ever
 * holds a request back: everything else here stays as it is.
 *
 * It lets nothing through without a lease: the right to ask, which ends by itself, by this program's own clock, unless
 * the database has just confirmed that no other fetcher is at work (Fetcher.hold).
 *
 * On top of that it slows down by itself: half the speed when answers take three times as long as
 * usual, or when more than 1% fail; then back up in small steps. Half of what it really sends: with the allowance used up
 * that is less than the most in a second, and so are the speed it starts with and the slowest one.
 */
final class Brake {
    interface Sending {
        void send() throws IOException;
    }

    /**
     * The most in a second and on average over a day. CERN has been told of 120 requests a second; we read that as the mean,
     * with peaks of up to 200 (docs/decisions/0008). More of either needs their answer, and then another version of this program.
     */
    static final int MOST_REQUESTS = 200;
    static final int MOST_ON_AVERAGE = 120;

    /**
     * 5% slower than allowed, and a request that was sent late may be followed by the next up to 10 ms sooner. So the
     * requests of a full second always take at least 1.04 seconds, and delays of up to 40 ms on the way do no harm.
     */
    private static final double MARGIN = 1.05;
    private static final long LATE = 10_000_000;
    /** Shares of what the two limits leave. A program that keeps crashing never gets beyond the first. */
    private static final double FIRST_SPEED = 0.25;
    private static final double LOWEST_SPEED = 1 / 64.0;
    private static final double TOO_SLOW = 3;
    private static final double TOO_MANY_FAILURES = 0.01;
    /**
     * What counts as usual creeps up this much per window, so that a CERN slower for good is accepted after an hour or two. It
     * comes down faster, but not at once, nor below what is quick anyway, in seconds: a few answers from a cache do not make
     * all the others slow.
     */
    private static final double GETTING_USED_TO = 1.01;
    private static final double AND_BACK = 0.9;
    private static final double QUICK = 0.02;
    /** Fewer answers, or failures, in one window say nothing. */
    private static final int ENOUGH = 5;

    private final double limit;
    private final double mean;
    private final Allowance allowance; // null: the limit is not above the mean, and nothing is to be saved up
    private final Path stopFile;
    private final long window = Time.nanos(30);
    private final ReentrantLock turn = new ReentrantLock(true);
    private long next = System.nanoTime(); // guarded by turn
    private volatile long[] lease; // from, until, by System.nanoTime(); null: none
    private volatile double speed; // of the limit

    private final Map<Kind, List<Double>> times = new EnumMap<>(Kind.class);
    private final Map<Kind, Double> usual = new EnumMap<>(Kind.class);
    private int failures;
    private long windowEnd = System.nanoTime() + window;

    /** One number for both limits: nothing is saved up. */
    Brake(double limit, Path stopFile) {
        this(limit, limit, stopFile);
    }

    /**
     * @param limit the most requests a second
     * @param mean  the most on average over a day; 0 for either means none at all
     */
    Brake(double limit, double mean, Path stopFile) {
        if (!(limit >= 0 && limit <= MOST_REQUESTS)) throw new IllegalArgumentException(limit + " requests a second: 0 to " + MOST_REQUESTS + " are allowed");
        if (!(mean >= 0 && mean <= MOST_ON_AVERAGE)) throw new IllegalArgumentException(mean + " requests a second on average: 0 to " + MOST_ON_AVERAGE + " are allowed");
        this.limit = limit;
        this.mean = mean;
        this.stopFile = stopFile;
        if (mean > 0 && mean < 1 && limit > mean) {
            throw new IllegalArgumentException(mean + " requests a second on average: below 1, nothing can be saved up above it");
        }
        allowance = mean > 0 && limit > mean ? new Allowance(limit, mean, stopFile.resolveSibling("allowance"), Time::sinceStartOfMachine) : null;
        speed = FIRST_SPEED * share();
    }

    void lease(long from, long until) {
        lease = new long[] {from, until};
    }

    void endLease() {
        lease = null;
    }

    boolean leased() {
        return whichLease() != 0;
    }

    /** 0 without a lease; else its beginning, which is another one after every interruption. */
    long whichLease() {
        long[] l = lease;
        long now = System.nanoTime();
        return l != null && now - l[0] >= 0 && l[1] - now > 0 ? l[0] : 0;
    }

    /** Requests a second allowed at this moment. */
    double inForce() {
        return unwritable() ? 0 : Math.min(paced(), ceiling());
    }

    /** Whether what is left of the allowance cannot be written down, or the time not read: then nothing is sent. */
    boolean unwritable() {
        return allowance != null && allowance.stuck();
    }

    /** What the two limits leave, as a share of the limit: 1, or less while the allowance is used up. */
    private double share() {
        return allowance == null ? 1 : ceiling() / limit;
    }

    /** How fast they may follow one another. The allowance holds them back beyond that. */
    private double paced() {
        return leased() && mean > 0 && !Files.exists(stopFile) ? limit * speed : 0;
    }

    /** The most a second by the two limits at this moment, however well CERN answers. */
    double ceiling() {
        if (mean == 0) return 0;
        return allowance != null && allowance.spent() ? allowance.refill : limit;
    }

    double limit() {
        return limit;
    }

    double mean() {
        return mean;
    }

    /** Requests that may still go out above the mean; NaN where nothing is saved up. */
    double allowance() {
        return allowance == null ? Double.NaN : allowance.left();
    }

    /** Waits for its turn, however long that takes, and sends. */
    void send(Sending request) throws IOException, InterruptedException {
        Pulse.lock(turn);
        try {
            double allowed;
            for (;;) {
                allowed = paced();
                long wait = next - System.nanoTime();
                if (allowed > 0 && wait <= 0) {
                    // asked last, when nothing else holds the request back: what is taken is sent
                    wait = allowance == null ? 0 : allowance.take();
                    if (wait == 0) break;
                }
                // short naps, so that a stop or a new speed is noticed
                TimeUnit.NANOSECONDS.sleep(allowed > 0 ? Math.min(wait, 200_000_000L) : 200_000_000L);
                // No sign of life while what is left cannot be written down: after ten minutes of that the kubelet starts the
                // program anew, which empties the directory but for that file.
                if (!unwritable()) Pulse.beat();
            }
            try {
                request.send();
            } finally {
                long earliest = System.nanoTime() - LATE;
                next = (next - earliest > 0 ? next : earliest) + (long) (MARGIN / allowed * 1e9);
            }
        } finally {
            turn.unlock();
        }
    }

    synchronized void answered(Kind kind, double seconds) {
        times.computeIfAbsent(kind, k -> new ArrayList<>()).add(seconds);
        judge();
    }

    synchronized void failed() {
        if (!leased()) return; // that was us, hanging up at the end of the lease
        failures++;
        judge();
    }

    private void judge() {
        if (System.nanoTime() - windowEnd < 0) return;
        int answers = 0;
        boolean slow = false;
        for (Map.Entry<Kind, List<Double>> e : times.entrySet()) {
            List<Double> all = e.getValue();
            answers += all.size();
            // a question about the status is for 1 to 500 jobs: how long it takes says little
            if (all.size() < ENOUGH || e.getKey() == Kind.STATUS) continue;
            Collections.sort(all);
            double median = all.get(all.size() / 2);
            double last = usual.getOrDefault(e.getKey(), median);
            double normal = Math.max(QUICK, Math.min(Math.max(median, last * AND_BACK), last * GETTING_USED_TO));
            usual.put(e.getKey(), normal);
            slow |= median > TOO_SLOW * normal;
        }
        boolean failing = failures >= ENOUGH && failures > TOO_MANY_FAILURES * (answers + failures);
        double before = speed;
        // Of what it really sends, which with the allowance used up is less than `speed` of the limit. Slowing down never
        // raises it: a speed found with the allowance used up may be below the slowest one of a full allowance.
        double share = share();
        if (slow || failing) speed = Math.min(speed, Math.max(LOWEST_SPEED * share, Math.min(speed, share) / 2));
        else if (answers > 0) speed = Math.min(1, speed * 1.5);
        if (speed < before) {
            Log.line("slowing down to %.1f requests a second: %d answers, %d failures, %s", limit * speed, answers, failures,
                    slow ? "answers take more than " + (int) TOO_SLOW + " times as long as usual" : "too many failures");
        } else if (speed == 1 && before < 1) {
            Log.line("at full speed, %.1f requests a second", ceiling());
        }
        times.clear();
        failures = 0;
        windowEnd = System.nanoTime() + window;
    }
}
