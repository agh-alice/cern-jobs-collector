import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

/** Tests of single classes. test_units.py runs each method by its name, in a program of its own. */
final class Units {
    public static void main(String[] args) throws Exception {
        Units.class.getDeclaredMethod(args[0], Path.class).invoke(null, Path.of(args[1]));
        System.exit(0);
    }

    private static void check(boolean ok, String what, Object... values) {
        if (!ok) throw new AssertionError(what + " " + Arrays.toString(values));
    }

    // --- Brake. These run with -Dfetcher.faster=60: a window of 30 s is half a second.

    private static final AtomicInteger SENT = new AtomicInteger();

    private static List<Long> hammer(Brake brake, int threads, double seconds) throws Exception {
        List<Long> sent = Collections.synchronizedList(new ArrayList<>());
        SENT.set(0);
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    while (true) {
                        brake.send(() -> sent.add(System.nanoTime()));
                        SENT.incrementAndGet();
                    }
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            t.setDaemon(true);
            t.start();
        }
        Thread.sleep((long) (seconds * 1000));
        return new ArrayList<>(sent);
    }

    private static Brake brake(double limit, Path dir) {
        Brake brake = new Brake(limit, dir.resolve("stop"));
        brake.lease(System.nanoTime(), System.nanoTime() + 3_600_000_000_000L);
        return brake;
    }

    static void theLimitHolds(Path dir) throws Exception {
        for (int limit : new int[] {50, 120}) {
            Brake brake = brake(limit, dir);
            for (int i = 0; i < 10; i++) { // up to full speed
                Thread.sleep(510);
                brake.answered(Kind.JDL, 0.05);
            }
            check(brake.inForce() == limit, "full speed", brake.inForce());
            List<Long> sent = hammer(brake, 16, 5);
            check(sent.size() > 4.6 * limit, "it does send", sent.size());
            for (int i = limit; i < sent.size(); i++) check(sent.get(i) - sent.get(i - limit) > 1_000_000_000L, "one too many within a second, at", i);
            Files.createFile(dir.resolve("stop"));
            Thread.sleep(50);
            int before = SENT.get(); // by the 16 threads, which are still at it
            Thread.sleep(1000);
            check(SENT.get() == before, "sent after the stop", SENT.get() - before);
            Files.delete(dir.resolve("stop"));
            Thread.sleep(500);
            check(SENT.get() > before, "goes on afterwards");
            brake.endLease();
        }
    }

    static void nothingIsSentWithoutALimitOrALease(Path dir) throws Exception {
        check(hammer(brake(0, dir), 4, 0.5).isEmpty(), "sent with a limit of 0");
        for (double limit : new double[] {-1, 120.5, 500, Double.NaN, Double.POSITIVE_INFINITY}) {
            try {
                brake(limit, dir);
            } catch (IllegalArgumentException e) {
                continue;
            }
            check(false, "accepted a limit of", limit);
        }
        Brake brake = new Brake(100, dir.resolve("stop"));
        check(hammer(brake, 4, 0.3).isEmpty(), "sent before the database was asked");
        long now = System.nanoTime();
        brake.lease(now + 500_000_000L, now + 1_000_000_000L);
        Thread.sleep(400);
        check(SENT.get() == 0, "sent before the lease begins");
        Thread.sleep(400);
        int during = SENT.get();
        check(during > 0, "sent nothing during the lease");
        Thread.sleep(250);
        int end = SENT.get();
        Thread.sleep(500);
        check(SENT.get() == end, "sent after the lease, which nobody ended");
    }

    static void aThreadThatHangsIsNoticed(Path dir) throws Exception {
        Pulse.beat();
        Thread hangs = new Thread(Pulse::beat); // once, and never again
        hangs.start();
        Pulse.sleep(8_000_000_000L); // eight minutes in fast motion
        check(Pulse.allTurn(), "too early");
        Pulse.sleep(3_000_000_000L);
        check(!Pulse.allTurn(), "not noticed after eleven minutes");
    }

    static void aThreadThatHangsFromTheBeginningIsNoticed(Path dir) throws Exception {
        Fetcher.start("hangs", () -> Thread.sleep(3_600_000));
        Pulse.sleep(8_000_000_000L);
        check(Pulse.allTurn(), "too early");
        Pulse.sleep(3_000_000_000L);
        check(!Pulse.allTurn(), "not noticed after eleven minutes");
    }

    private static void window(Brake brake, int answers, double seconds, int failures) throws Exception {
        for (int i = 1; i < answers; i++) queue(brake, seconds);
        for (int i = 0; i < failures; i++) brake.failed();
        Thread.sleep(510);
        brake.answered(Kind.JDL, seconds); // the first after the end of a window judges it
    }

    private static void queue(Brake brake, double seconds) throws Exception {
        java.lang.reflect.Field times = Brake.class.getDeclaredField("times");
        times.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Map<Kind, List<Double>> all = (java.util.Map<Kind, List<Double>>) times.get(brake);
        all.computeIfAbsent(Kind.JDL, k -> new ArrayList<>()).add(seconds);
    }

    static void itSlowsDownByItself(Path dir) throws Exception {
        Brake brake = brake(100, dir);
        check(brake.inForce() == 25, "starts at a quarter", brake.inForce());
        for (int i = 0; i < 4; i++) window(brake, 100, 0.05, 0);
        check(brake.inForce() == 100, "never more than the limit", brake.inForce());
        window(brake, 100, 0.14, 0);
        check(brake.inForce() == 100, "less than three times as long", brake.inForce());
        window(brake, 100, 0.17, 0);
        check(brake.inForce() == 50, "more than three times as long", brake.inForce());
        window(brake, 100, 0.05, 0);
        check(brake.inForce() == 75, "back in steps", brake.inForce());
        window(brake, 100, 0.05, 0);
        window(brake, 1000, 0.05, 10);
        check(brake.inForce() == 100, "1% failures", brake.inForce());
        window(brake, 1000, 0.05, 11);
        check(brake.inForce() == 50, "more than 1%", brake.inForce());
        window(brake, 10, 0.05, 4);
        check(brake.inForce() == 75, "four failures say nothing", brake.inForce());
        window(brake, 100, 0.05, 0);
        window(brake, 5, 0.002, 0); // a few answers from a cache
        window(brake, 100, 0.05, 0);
        check(brake.inForce() == 100, "the usual ones are not slow because of that", brake.inForce());
        for (int i = 0; i < 30; i++) window(brake, 5, 0.002, 0); // for a quarter of an hour
        window(brake, 100, 0.05, 0);
        check(brake.inForce() == 100, "nor then", brake.inForce());
        for (int i = 0; i < 10; i++) window(brake, 1, 0.05, 5);
        check(brake.inForce() == 100 / 64.0, "all fail: a trickle is left, to notice when it is over", brake.inForce());
    }

    // --- The allowance. Its clock is handed in. With -Dfetcher.faster=60 its six hours are six minutes, a day is 1440
    // seconds, and the file is written every second: 200 in a second and 120 on average make 28,800 requests, filled with 100.

    private static final double DAY = 86_400 / 60.0, HOUR = 3600 / 60.0;

    /** Since the start of the machine: the only clock the allowance has. */
    private static final class Clock {
        long nanos = 1_000_000_000L;

        void pass(double seconds) {
            nanos += Math.round(seconds * 1e9);
        }

        long millis() {
            return nanos / 1_000_000;
        }

        /** A program that begins, with whatever the one before has left in the directory. */
        Allowance start(double most, double mean, Path dir) {
            return new Allowance(most, mean, dir.resolve("allowance"), () -> nanos);
        }
    }

    /** What the program before has left, at this moment. */
    private static void left(Path dir, double requests) throws Exception {
        Files.writeString(dir.resolve("allowance"), (long) requests + " " + Time.sinceStartOfMachine() / 1_000_000);
    }

    /**
     * What the brake does when there is more to ask than it may: at most `most` a second, as often as the allowance gives.
     * Notes in `each` how many left in each second since the clock began. @return how many left
     */
    private static int ask(Allowance allowance, Clock clock, double seconds, int[] each) {
        int sent = 0;
        for (long i = Math.round(seconds * 200); i > 0; i--, clock.pass(0.005)) {
            if (allowance.take() != 0) continue;
            sent++;
            if (each != null) each[(int) (clock.nanos / 1_000_000_000L)]++;
        }
        return sent;
    }

    static void theAllowanceIsWhatTheMeanLeavesAboveItself(Path dir) throws Exception {
        // the most, the mean; then what it holds, and what fills it
        double[][] all = {{200, 120, 28_800, 100}, {130, 120, 3_600, 117.5}, {200, 40, 9_600, 40 - 9_600 / DAY}, {121, 120, 360, 119.75}};
        for (double[] one : all) {
            Allowance allowance = new Clock().start(one[0], one[1], Files.createDirectory(dir.resolve(one[0] + "-" + one[1])));
            check(Math.abs(allowance.full - one[2]) < 1e-6 && Math.abs(allowance.refill - one[3]) < 1e-6, "holds, and is filled with", one[0], one[1], allowance.full, allowance.refill);
            check(allowance.full + DAY * allowance.refill <= DAY * one[1] + 1e-6, "more in a day than the mean", one[0], one[1]);
            check(allowance.left() == allowance.full, "a new pod begins full", allowance.left());
            check(!allowance.spent(), "a full one is not spent");
        }
    }

    static void aPeakGoesAtTheMostUntilTheAllowanceIsSpentAndAnIdleHourFillsItAgain(Path dir) throws Exception {
        Clock clock = new Clock();
        Allowance allowance = clock.start(200, 120, dir);
        check(ask(allowance, clock, 287, null) == 287 * 200, "the most, until it is spent after 288 s");
        ask(allowance, clock, 2, null);
        check(allowance.spent(), "not spent", allowance.left());
        int then = ask(allowance, clock, 100, null);
        check(Math.abs(then - 100 * 100) <= 1, "when it is empty, what fills it is the speed", then);
        clock.pass(HOUR);
        check(Math.abs(allowance.left() - 100 * HOUR) < 2 && !allowance.spent(), "an idle hour fills it", allowance.left());
        check(ask(allowance, clock, 30, null) == 30 * 200, "the most again");
        clock.pass(2 * DAY);
        check(allowance.left() == allowance.full, "never more than it holds", allowance.left());
    }

    static void noDayGetsMoreThanTheMeanAllowsAlsoOverTenCrashes(Path dir) throws Exception {
        Clock clock = new Clock();
        int[] each = new int[(int) (30 * DAY)];
        Allowance allowance = clock.start(200, 120, dir);
        int first = ask(allowance, clock, DAY, each);
        check(first >= 120 * DAY - 2 && first <= 120 * DAY, "a day of peak gets all that the mean allows", first);
        clock.pass(DAY / 2);
        Random chance = new Random(1);
        for (int crash = 0; crash < 10; crash++) {
            // just before the file is written again: what was sent since it was is not in it
            ask(allowance, clock, chance.nextInt(100) + 0.995, each);
            double had = allowance.left(), down = crash % 3 * 20;
            clock.pass(down);
            allowance = clock.start(200, 120, dir);
            check(allowance.left() <= Math.min(allowance.full, had + allowance.refill * down) + 1e-6, "begins with more than it had", crash, had, down, allowance.left());
            check(allowance.left() >= Math.min(allowance.full, had + allowance.refill * down) - 201, "lost more than a minute of the most", crash, had, down, allowance.left());
        }
        while (clock.nanos / 1e9 < 25 * DAY) { // peaks, pauses and crashes, as they come
            ask(allowance, clock, chance.nextDouble() * 500, each);
            if (chance.nextInt(3) == 0) clock.pass(chance.nextDouble() * 500);
            if (chance.nextInt(4) == 0) allowance = clock.start(200, 120, dir);
        }
        long inTheDay = 0, most = 0, all = 0;
        for (int second = 0; second < each.length; second++) {
            all += each[second];
            inTheDay += each[second] - (second >= DAY ? each[second - (int) DAY] : 0);
            most = Math.max(most, inTheDay);
        }
        check(most <= 120 * DAY, "more in a day than the mean allows", most, 120 * DAY);
        check(most > 0.99 * 120 * DAY && all > 1_000_000, "and it does send", most, all);
    }

    static void onlyNoFileAtAllMeansFullAndOneThatCannotBeTrustedMeansNothing(Path dir) throws Exception {
        Path file = dir.resolve("allowance");
        Clock clock = new Clock();
        clock.pass(1_000_000); // the machine has run for a while
        long now = clock.millis();
        check(clock.start(200, 120, dir).left() == 28_800, "a new pod begins full");
        String[] broken = {"", "nonsense", "100", "100 x", "x " + now, "NaN " + now, "Infinity " + now, "100 " + now + " 7", "100 " + (now + 1), "28800 " + (now + 3_600_000), "1000000000 " + now, "0 -9000000000000000000", "\0\0\0"};
        for (String says : broken) {
            Files.writeString(file, says);
            check(clock.start(200, 120, dir).left() == 0, "something is there after", says);
        }
        Files.write(file, new byte[] {(byte) 0xff, (byte) 0xfe, 0});
        check(clock.start(200, 120, dir).left() == 0, "something is there after bytes that are no text");
        // what it says, and what has come since, also while the machine was suspended: the clock goes on then
        double[][] good = {{100, 0, 100}, {100, -10_000, 1_100}, {-500, 0, 0}, {-500, -10_000, 500}, {28_800, 0, 28_800}, {100, -999_000_000, 28_800}};
        for (double[] one : good) {
            Files.writeString(file, (long) one[0] + " " + (now + (long) one[1]) + "\n");
            double left = clock.start(200, 120, dir).left();
            check(Math.abs(left - one[2]) < 1e-6, "left of", one[0], one[1], left);
        }
        Files.delete(file);
        Files.createDirectories(file.resolve("a directory in its place"));
        Allowance allowance = clock.start(200, 120, dir);
        check(allowance.left() == 0, "a file that cannot be read", allowance.left());
        clock.pass(1);
        check(allowance.take() > 0 && allowance.stuck(), "nor can it be written");
    }

    static void nothingIsTakenWhileTheTimeCannotBeRead(Path dir) throws Exception {
        Clock clock = new Clock();
        boolean[] gone = {false};
        Allowance allowance = new Allowance(200, 120, dir.resolve("allowance"), () -> {
            if (gone[0]) throw new java.io.UncheckedIOException(new java.io.IOException("too many open files"));
            return clock.nanos;
        });
        check(allowance.take() == 0, "it takes");
        gone[0] = true;
        check(allowance.take() > 0 && allowance.stuck() && allowance.left() == 28_799, "taken without knowing the time");
        gone[0] = false;
        check(allowance.take() == 0 && !allowance.stuck(), "not gone on");
    }

    static void nothingIsTakenWhileTheFileCannotBeWritten(Path dir) throws Exception {
        Clock clock = new Clock();
        Path state = dir.resolve("not there yet");
        Allowance allowance = clock.start(200, 120, state);
        check(allowance.take() > 0 && allowance.stuck() && allowance.left() == 28_800, "taken without being written down");
        Files.createDirectory(state);
        check(allowance.take() == 0 && !allowance.stuck(), "not gone on");
        check(Files.readString(state.resolve("allowance")).startsWith("28600 "), "what is left, less a minute of the most", Files.readString(state.resolve("allowance")));
        clock.pass(0.9);
        Files.delete(state.resolve("allowance"));
        Files.createDirectories(state.resolve("allowance").resolve("in the way"));
        check(allowance.take() == 0, "the file says enough for a minute");
        clock.pass(0.2);
        check(allowance.take() > 0 && allowance.stuck(), "taken after a minute without being written down");
    }

    // --- Brake with an allowance, by the real clock: its six hours are six minutes here, too.

    private static Brake brake(double limit, double mean, Path dir) {
        Brake brake = new Brake(limit, mean, dir.resolve("stop"));
        brake.lease(System.nanoTime(), System.nanoTime() + 3_600_000_000_000L);
        return brake;
    }

    /** How many a second left, over about a second: a sleep may well be longer than asked for. */
    private static double inASecond() throws Exception {
        long from = System.nanoTime();
        int before = SENT.get();
        Thread.sleep(1000);
        return (SENT.get() - before) * 1e9 / (System.nanoTime() - from);
    }

    static void slowingDownBitesAlsoWhenTheAllowanceIsSpent(Path dir) throws Exception {
        left(dir, 0);
        Brake brake = brake(200, 120, dir);
        hammer(brake, 8, 0.1);
        for (int i = 0; i < 6; i++) window(brake, 100, 0.05, 0);
        for (int i = 0; i < 10 && brake.ceiling() != 100; i++) window(brake, 100, 0.05, 0); // what came in while it climbed
        check(brake.inForce() == 100 && brake.limit() == 200, "with it spent, what fills it", brake.inForce());
        double sent = inASecond();
        check(sent >= 90 && sent <= 115, "with it spent", sent);
        window(brake, 100, 0.17, 0);
        check(brake.inForce() == 50, "slow answers halve what it really asks, and not only the limit", brake.inForce());
        sent = inASecond();
        check(sent >= 42 && sent <= 52, "half", sent);
        Thread.sleep(2000); // meanwhile it has saved up again
        check(brake.inForce() == 50 && brake.ceiling() == 200, "and it stays slow", brake.inForce(), brake.ceiling());
        window(brake, 100, 0.05, 0);
        check(brake.inForce() == 75, "back in steps", brake.inForce());
    }

    static void theSlowStartAndTheSlowestSpeedAreSharesOfWhatTheLimitsLeave(Path dir) throws Exception {
        left(dir, 0);
        Brake brake = brake(200, 1, dir); // with the allowance used up it may ask 0.83 a second: far below 1/64 of 200
        double ceiling = brake.ceiling();
        check(Math.abs(ceiling - (1 - 240 / DAY)) < 1e-9, "used up", ceiling);
        check(Math.abs(brake.inForce() - ceiling / 4) < 1e-9, "starts at a quarter of what is left to it", brake.inForce());
        for (int i = 0; i < 4; i++) window(brake, 100, 0.05, 0);
        check(brake.inForce() == ceiling, "full speed", brake.inForce());
        window(brake, 100, 0.17, 0);
        check(Math.abs(brake.inForce() - ceiling / 2) < 1e-9, "slow answers halve it", brake.inForce());
        for (int i = 0; i < 6; i++) window(brake, 1, 0.05, 5);
        check(Math.abs(brake.inForce() - ceiling / 64) < 1e-9, "all fail: 1/64 of it is left", brake.inForce());
        check(brake.ceiling() == ceiling, "the test has taken too long: it has saved up again");
    }

    static void noSignOfLifeWhileTheAllowanceCannotBeWritten(Path dir) throws Exception {
        Files.createFile(dir.resolve("stop"));
        Brake brake = brake(200, 120, dir);
        hammer(brake, 2, 0.1);
        Thread.sleep(11_000); // more than the ten minutes after which a thread counts as hanging
        check(Pulse.allTurn() && SENT.get() == 0, "stopped is no reason to restart");
        Files.createDirectory(dir.resolve("allowance.new")); // the next write fails, as with a full directory
        Files.delete(dir.resolve("stop"));
        Thread.sleep(11_000);
        check(SENT.get() == 0 && brake.inForce() == 0 && brake.unwritable(), "sent without writing it down", SENT.get());
        check(!Pulse.allTurn(), "it stands still and looks healthy");
        Files.delete(dir.resolve("allowance.new"));
        Thread.sleep(1_000);
        check(SENT.get() > 0 && !brake.unwritable() && Pulse.allTurn(), "goes on once it can");
    }

    static void theMostTheStopAndTheLeaseHoldWithAFullAllowance(Path dir) throws Exception {
        Brake brake = brake(200, 120, dir);
        for (int i = 0; i < 6; i++) window(brake, 100, 0.05, 0);
        check(brake.inForce() == 200 && brake.ceiling() == 200, "full speed", brake.inForce(), brake.ceiling());
        List<Long> sent = hammer(brake, 16, 5);
        check(sent.size() > 4 * 200, "it does send", sent.size()); // 950 at best: a busy machine sends late, and loses that
        for (int i = 200; i < sent.size(); i++) check(sent.get(i) - sent.get(i - 200) > 1_000_000_000L, "one too many within a second, at", i);
        Files.createFile(dir.resolve("stop"));
        Thread.sleep(250);
        check(inASecond() == 0 && brake.inForce() == 0, "sent after the stop");
        long from = System.nanoTime();
        int before = SENT.get();
        Files.delete(dir.resolve("stop"));
        Thread.sleep(300);
        int burst = SENT.get() - before;
        double seconds = (System.nanoTime() - from) / 1e9;
        check(burst <= 200 * seconds + 1, "a burst after a pause", burst, seconds);
        brake.endLease();
        Thread.sleep(250);
        check(inASecond() == 0, "sent without a lease");
        String[] says = Files.readString(dir.resolve("allowance")).trim().split(" ");
        long since = Time.sinceStartOfMachine() / 1_000_000 - Long.parseLong(says[1]);
        check(since >= 0 && since < 60_000, "not the time since the machine started", since);
    }

    static void theMeanIsAtMost120AndWithoutMoreThanItNothingIsSavedUp(Path dir) throws Exception {
        for (double[] two : new double[][] {{201, 120}, {200, 120.5}, {200, -1}, {200, Double.NaN}, {121, 121}, {200, 0.5}, {2, 0.99}, {1, 1e-9}}) {
            try {
                brake(two[0], two[1], dir);
            } catch (IllegalArgumentException e) {
                continue;
            }
            check(false, "accepted", two[0], two[1]);
        }
        check(hammer(brake(200, 0, dir), 4, 0.5).isEmpty(), "sent with a mean of 0");
        for (double[] two : new double[][] {{120, 120}, {50, 120}, {0.5, 0.5}}) { // one number below 1 saves nothing up
            Brake brake = brake(two[0], two[1], dir);
            check(!hammer(brake, 4, 0.5).isEmpty() && brake.ceiling() == two[0] && Double.isNaN(brake.allowance()), "an allowance", two[0], two[1]);
            brake.endLease();
        }
        check(Files.notExists(dir.resolve("allowance")), "written without need");
    }

    // --- Work

    private static List<long[]> rows(long... jobs) {
        List<long[]> rows = new ArrayList<>();
        for (long job : jobs) rows.add(new long[] {job, 400});
        return rows;
    }

    private static void found(Work work, Work.Missing missing, long began, List<long[]> rows) {
        for (long[] row : rows) work.found(missing, began, row[0], (int) row[1], false);
        work.foundAll(missing, began);
    }

    private static List<Long> drain(Work work) throws Exception {
        List<Long> order = new ArrayList<>();
        for (List<Work.Job> q; (q = work.next()) != null;) for (Work.Job j : q) order.add(j.id);
        return order;
    }

    private static Work.Job one(Work work) throws Exception {
        List<Work.Job> question = work.next();
        check(question != null && question.size() == 1, "one job", question);
        return question.get(0);
    }

    /** The next question, waited for longer than lies between two questions about the status, 15 s. */
    private static List<Work.Job> eventually(Work work) throws Exception {
        List<Work.Job> question = null;
        for (int i = 0; question == null && i < 5; i++) question = work.next(); // each waits 100 ms when there is none
        return question;
    }

    static void jobsThatEndedThenNewOnesThenTheRest(Path dir) throws Exception {
        Work.Missing jdl = new Work.Missing(Kind.JDL, false, 0);
        Work.Missing trace = new Work.Missing(Kind.STATUS, true, 900 * 60);
        Work work = new Work(jdl, trace);
        found(work, jdl, System.nanoTime(), rows(10, 30, 20));
        work.lineUp();
        found(work, jdl, System.nanoTime(), rows(10, 30, 20, 5, 25)); // 5 and 25 are new
        List<long[]> ended = rows(4, 7);
        ended.add(new long[] {40, 80_000});
        found(work, trace, System.nanoTime(), ended);
        work.lineUp();
        List<Work.Job> statuses = work.next();
        check(statuses.size() == 3, "the statuses are asked for together", statuses.size());
        for (Work.Job job : statuses) work.status(job, true, true);
        work.lineUp();
        check(drain(work).equals(List.of(7L, 4L, 25L, 5L, 40L, 30L, 20L, 10L)), "order");
        work.lineUp();
        check(drain(work).isEmpty(), "what is being asked is not asked again");
    }

    static void ofManyTheFirstStandInLineAndInOrder(Path dir) throws Exception {
        Work.Missing jdl = new Work.Missing(Kind.JDL, false, 0);
        Work.Missing trace = new Work.Missing(Kind.STATUS, true, 900 * 60);
        Work work = new Work(jdl, trace);
        List<long[]> jobs = new ArrayList<>();
        for (long i = 0; i < 100_000; i++) jobs.add(new long[] {3_500_000_000L + i * 7919 % 100_003, i % 3 == 0 ? 400 : 80_000});
        found(work, trace, System.nanoTime(), jobs); // a third fresh, the others backlog
        found(work, jdl, System.nanoTime(), jobs.subList(0, 90_000)); // all backlog
        found(work, jdl, System.nanoTime(), jobs); // and 10,000 new ones
        List<Long> ended = new ArrayList<>();
        work.lineUp();
        for (int i = 0; i < 4; i++) {
            Thread.sleep(300); // it asks about the status now and then
            for (Work.Job job : work.next()) {
                ended.add(job.id);
                work.status(job, true, true);
            }
        }
        List<Long> fresh = new ArrayList<>();
        for (long[] job : jobs) if (job[1] == 400) fresh.add(job[0]);
        fresh.sort(Collections.reverseOrder());
        check(ended.equals(fresh.subList(0, 2000)), "the newest of those that have just ended, first");
        List<Long> added = new ArrayList<>();
        for (long[] job : jobs.subList(90_000, 100_000)) added.add(job[0]);
        added.sort(Collections.reverseOrder());
        List<Long> old = new ArrayList<>();
        for (long[] job : jobs.subList(0, 90_000)) old.add(job[0]);
        old.sort(Collections.reverseOrder());
        List<Long> expected = new ArrayList<>(ended);
        expected.addAll(added);
        expected.addAll(old);
        work.lineUp();
        List<Long> order = new ArrayList<>();
        for (List<Work.Job> q; order.size() < 20_000 && (q = work.next()) != null;) if (q.size() == 1) order.add(q.get(0).id);
        check(order.equals(expected.subList(0, 20_000)), "traces, new ones, the rest; each the newest first");
    }

    /** Jobs with a trace that have failed, newer and older ones than those that lack theirs. */
    static void whoLacksATraceIsAskedAboutFirst(Path dir) throws Exception {
        Work.Missing trace = new Work.Missing(Kind.STATUS, true, 900);
        Work.Missing checks = new Work.Missing(Kind.STATUS, false, 900);
        Work work = new Work(trace, checks);
        List<long[]> failed = new ArrayList<>();
        for (long i = 0; i < 40_000; i++) failed.add(new long[] {2 * i, 80_000});
        List<long[]> lacking = new ArrayList<>();
        for (long i = 10_000; i < 11_200; i++) lacking.add(new long[] {2 * i + 1, i % 2 == 0 ? 400 : 80_000});
        found(work, checks, System.nanoTime(), failed);
        found(work, trace, System.nanoTime(), lacking);
        work.lineUp();
        long begin = System.nanoTime();
        int[] odd = new int[5];
        for (int i = 0; i < 5; i++) {
            List<Work.Job> q;
            while ((q = work.next()) == null) check(System.nanoTime() - begin < 2_000_000_000L, "no question");
            check(q.size() == 500, "a full question", q.size());
            for (Work.Job job : q) odd[i] += (int) (job.id % 2);
        }
        check(Arrays.equals(odd, new int[] {500, 500, 200, 0, 0}), "first those that lack a trace", odd[0], odd[1], odd[2], odd[3], odd[4]);
    }

    /** An hour after its last report, then ever more seldom; and from the beginning if it has reported again. */
    static void whoOnlyFailedIsCheckedRarely(Path dir) throws Exception {
        Work.Missing checks = new Work.Missing(Kind.STATUS, false, 900);
        Work work = new Work(checks);
        long hour = Time.nanos(3600);
        int fast = 3600 / 60; // an hour in fast motion, in the database's seconds
        found(work, checks, System.nanoTime(), List.of(new long[] {1, fast + 1}, new long[] {2, fast / 2}));
        Work.Job job = null;
        for (int i = 0; i < 3; i++) {
            Thread.sleep(300); // it asks about the status now and then
            work.lineUp();
            job = one(work);
            check(job.id == 1, "only the one that has been silent for an hour");
            long now = System.nanoTime();
            work.status(job, true, false); // still failed
            double hours = (job.due - now) / (double) hour;
            check(Math.abs(hours - (2 << i)) < 0.1, "2, 4, 8 hours", hours);
            found(work, checks, System.nanoTime(), List.of(new long[] {1, fast + 1}, new long[] {2, fast / 2}));
            work.lineUp();
            check(work.next() == null, "not yet");
            job.due = System.nanoTime();
        }
        work.lineUp();
        job.due = System.nanoTime() + 100 * hour;
        found(work, checks, System.nanoTime(), List.of(new long[] {1, fast - 6})); // it has reported again, and is silent again
        work.lineUp();
        check(work.next() == null, "the hour begins again");
        Thread.sleep(6500);
        work.lineUp();
        check(one(work).id == 1, "an hour after the new report");
    }

    /** Where the chart says that ends are told, a job that runs waits that long, not a minute; else it waits ever longer. */
    static void aRunningJobWaitsAsLongAsItIsToBeLeftAlone(Path dir) throws Exception {
        for (double runningAsk : new double[] {3600, 0}) {
            Work.Missing trace = new Work.Missing(Kind.STATUS, true, 900);
            Work work = new Work(runningAsk, trace);
            found(work, trace, System.nanoTime(), List.of(new long[] {1, 200}));
            work.lineUp();
            Work.Job job = one(work);
            work.status(job, false, false); // it runs
            double seconds = secondsUntil(job);
            check(Math.abs(seconds - (runningAsk > 0 ? runningAsk : 60)) < 5, "asked again after so many seconds", seconds);
        }
    }

    /** Also if no look ran while it was not silent, and so none has forgotten it. */
    static void aJobThatHasReportedSinceIsAskedAboutAtOnce(Path dir) throws Exception {
        Work.Missing trace = new Work.Missing(Kind.STATUS, true, 900);
        Work work = new Work(3600, trace);
        int fast = 300 / 60; // five minutes of silence in fast motion, in the database's seconds
        found(work, trace, System.nanoTime(), List.of(new long[] {1, 200}));
        work.lineUp();
        work.status(one(work), false, false); // it runs
        found(work, trace, System.nanoTime(), List.of(new long[] {1, 201}));
        work.lineUp();
        Thread.sleep(300); // it asks about the status now and then
        check(work.next() == null, "no report since: it waits on");
        found(work, trace, System.nanoTime(), List.of(new long[] {1, fast})); // reported, and silent again
        work.lineUp();
        check(one(work).id == 1, "asked at once");
    }

    /** New lines are made without a pause, while eight threads take jobs from the old ones and finish them. */
    static void whileALineIsMadeNothingIsLostOrAskedTwice(Path dir) throws Exception {
        int n = 100_000;
        Work.Missing jdl = new Work.Missing(Kind.JDL, false, 0);
        Work work = new Work(jdl);
        List<long[]> jobs = new ArrayList<>();
        for (long i = 0; i < n; i++) jobs.add(new long[] {i, 0});
        AtomicIntegerArray asked = new AtomicIntegerArray(n);
        AtomicInteger written = new AtomicInteger();
        for (int i = 0; i < 8; i++) {
            Thread t = new Thread(() -> {
                try {
                    for (;;) {
                        List<Work.Job> q = work.next();
                        if (q == null) continue;
                        int times = asked.incrementAndGet((int) q.get(0).id);
                        if (times % 2 == 1 && q.get(0).id % 5 == 0) { // every fifth is not written the first time
                            work.dropped(q);
                        } else {
                            work.written(q.get(0));
                            written.incrementAndGet();
                        }
                    }
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
            t.setDaemon(true);
            t.start();
        }
        found(work, jdl, System.nanoTime(), jobs);
        for (long end = System.nanoTime() + 40_000_000_000L; written.get() < n && System.nanoTime() < end;) work.lineUp();
        Thread.sleep(200);
        check(written.get() == n, "lost, or written twice", written.get());
        for (int i = 0; i < n; i++) check(asked.get(i) == (i % 5 == 0 ? 2 : 1), "job, asked how often", i, asked.get(i));
    }

    static void theDatabaseDecidesWhatIsMissing(Path dir) throws Exception {
        Work.Missing jdl = new Work.Missing(Kind.JDL, false, 0);
        Work work = new Work(jdl);
        long before = System.nanoTime();
        found(work, jdl, before, rows(1));
        work.lineUp();
        work.written(one(work));
        found(work, jdl, before, rows(1)); // a look that began before the row was written
        work.lineUp();
        check(work.next() == null, "asked twice");
        found(work, jdl, System.nanoTime(), rows(1)); // still missing afterwards: lost in a failover
        work.lineUp();
        check(one(work).id == 1, "not asked again");
        found(work, jdl, System.nanoTime(), rows());
        work.lineUp();
        check(work.summary().isEmpty() && work.next() == null, "forgotten once it is not missing any more");
    }

    static void whatIsNotWrittenIsAskedAgain(Path dir) throws Exception {
        Work.Missing jdl = new Work.Missing(Kind.JDL, false, 0);
        Work work = new Work(jdl);
        found(work, jdl, System.nanoTime(), rows(1, 2));
        work.lineUp();
        List<Work.Job> asked = List.of(one(work), one(work));
        work.written(asked.get(0)); // then the lease ends
        check(work.dropped(asked) == 1, "only the other one");
        found(work, jdl, System.nanoTime(), rows(1));
        work.lineUp();
        check(one(work).id == asked.get(1).id && work.next() == null, "the other one, once");
    }

    static void anOutageDoesNotUseUpTries(Path dir) throws Exception {
        Work.Missing jdl = new Work.Missing(Kind.JDL, false, 0);
        Work work = new Work(jdl);
        found(work, jdl, System.nanoTime(), rows(1));
        for (int i = 0; i < 9; i++) { // nobody gets an answer
            work.lineUp();
            Work.Job job = one(work);
            check(work.inVain(List.of(job), true) == 0, "given up in an outage");
            job.due = System.nanoTime();
        }
        for (int i = 1; i <= Work.TRIES; i++) { // now others do
            found(work, jdl, System.nanoTime(), rows(1, 2));
            work.lineUp();
            Work.Job other = one(work);
            Work.Job job = one(work);
            check(other.id == 2 && job.id == 1, "both", other.id, job.id);
            work.written(other);
            check(work.inVain(List.of(job), true) == (i == Work.TRIES ? 1 : 0), "given up at the fifth try, not at", i);
            job.due = System.nanoTime();
        }
        found(work, jdl, System.nanoTime(), rows(1));
        work.lineUp();
        check(work.next() == null, "asked again after giving up");
    }

    /** At the first start there may be 400,000 jobs to ask about. */
    static void aLongLineIsNoReasonToAskMoreOftenThanAFewTimesAMinute(Path dir) throws Exception {
        Work.Missing trace = new Work.Missing(Kind.STATUS, true, 0);
        Work work = new Work(trace);
        List<long[]> jobs = new ArrayList<>();
        for (long i = 1; i <= 20_000; i++) jobs.add(new long[] {i, 40_000});
        found(work, trace, System.nanoTime(), jobs);
        work.lineUp();
        int questions = 0;
        for (long end = System.nanoTime() + 1_000_000_000L; System.nanoTime() < end;) { // a minute in fast motion
            List<Work.Job> q = work.next();
            if (q == null) Thread.sleep(1);
            else questions += q.size() == 500 ? 1 : 1000;
        }
        check(questions >= 10 && questions <= 13, "questions in a minute", questions);
    }

    static void oneBadJobDoesNotHoldUpTheOthers(Path dir) throws Exception {
        for (int n : new int[] {600, 111, 7, 2}) {
            Work.Missing trace = new Work.Missing(Kind.STATUS, true, 0);
            Work work = new Work(trace);
            List<long[]> jobs = new ArrayList<>();
            for (long i = 1; i <= n; i++) jobs.add(new long[] {i, 400});
            found(work, trace, System.nanoTime(), jobs);
            int questions = 0;
            int answered = 0;
            for (long end = System.nanoTime() + 500_000_000L; System.nanoTime() < end;) { // 30 seconds in fast motion
                work.lineUp();
                List<Work.Job> q = work.next();
                if (q == null || q.get(0).next == Kind.TRACE) continue;
                questions++;
                if (q.stream().anyMatch(j -> j.id == 1)) {
                    check(work.inVain(q, true) == 0, "given up without its trace");
                } else {
                    answered += q.size();
                    for (Work.Job j : q) work.status(j, true, true);
                }
            }
            check(answered == n - 1 && questions <= 25, "jobs, answered, with how many questions", n, answered, questions);
        }
    }

    private static double secondsUntil(Work.Job job) {
        return (job.due - System.nanoTime()) * 60 / 1e9; // of the real ones, in fast motion
    }

    /** Whoever shares a question with a bad job, or is asked about while CERN answers nobody, has not used up a try. */
    static void aTryCountsOnlyWhenItIsTheJobsOwn(Path dir) throws Exception {
        Work.Missing jdl = new Work.Missing(Kind.JDL, false, 0);
        Work.Missing trace = new Work.Missing(Kind.STATUS, true, 0);
        Work work = new Work(jdl, trace);
        found(work, jdl, System.nanoTime(), rows(7, 8, 9, 10, 11, 12));
        found(work, trace, System.nanoTime(), rows(1, 2));
        work.lineUp();
        List<Work.Job> both = work.next();
        check(both.size() == 2, "together", both.size());
        for (int i = 0; i < 4; i++) work.inVain(both, true); // cut up, again and again
        Work.Job job = both.get(0);
        check(job.tries == 0 && job.next == Kind.STATUS && secondsUntil(job) <= 0, "asked again at once", job.tries, secondsUntil(job));
        for (int i = 0; i < 9; i++) { // nobody gets an answer
            work.inVain(List.of(job), true);
            double seconds = Math.min(600, 80 << i);
            check(job.next == Kind.STATUS && secondsUntil(job) > seconds - 10 && secondsUntil(job) <= seconds, "after 80 seconds, up to 10 minutes", i, secondsUntil(job));
        }
        for (int i = 1; i <= Work.TRIES; i++) { // CERN answers again, but nothing about the status
            check(job.next == Kind.STATUS, "goes on to its trace too early", i);
            work.lineUp();
            for (List<Work.Job> q; (q = work.next()) != null;) if (q.get(0).next == Kind.JDL) { work.written(q.get(0)); break; }
            work.inVain(List.of(job), true);
        }
        check(job.next == Kind.TRACE, "goes on to its trace after five tries");
        Work.Job other = both.get(1);
        for (int i = 0; i < 5; i++) work.inVain(List.of(other), false); // CERN answers, but does not list it, and there is nothing else to do
        check(other.next == Kind.TRACE, "that counts without any other answer");
    }

    /** What the metrics say: whose turn has come, who is not due, and how long the first question has been overdue. */
    static void whoStillRunsDoesNotCountAsWaiting(Path dir) throws Exception {
        Work.Missing trace = new Work.Missing(Kind.STATUS, true, 7200 * 60);
        Work work = new Work(trace);
        List<long[]> jobs = List.of(new long[] {1, 3600}, new long[] {2, 3600}, new long[] {3, 3600});
        found(work, trace, System.nanoTime(), jobs);
        check(work.summary().get(Arrays.asList(Kind.STATUS, false, Work.WAITING))[1] == 3600, "for an hour, never asked about");
        work.lineUp();
        List<Work.Job> asked = work.next();
        check(work.summary().get(Arrays.asList(Kind.STATUS, false, Work.WAITING))[0] == 3, "being asked about");
        work.status(asked.get(0), false, false); // still runs
        work.status(asked.get(1), true, true); // has ended
        work.inVain(List.of(asked.get(2)), true);
        java.util.Map<List<Object>, long[]> now = work.summary();
        check(now.get(Arrays.asList(Kind.STATUS, false, Work.LATER))[0] == 2 && !now.containsKey(Arrays.asList(Kind.STATUS, false, Work.WAITING)), "two are not due");
        long[] ended = now.get(Arrays.asList(Kind.TRACE, false, Work.WAITING));
        check(ended[0] == 1 && ended[1] == 0, "waits for its trace since CERN has said that it has ended, not since its last report", ended[0], ended[1]);
    }

    /** JobDetailsLate reads it: a job that is only looked at lacks nothing, however long it has not been asked about. */
    static void theOldestUnaskedLeavesOutWhatIsOnlyLookedAt(Path dir) throws Exception {
        Work.Missing lacking = new Work.Missing(Kind.STATUS, true, 7200 * 60), looked = new Work.Missing(Kind.STATUS, false, 7200 * 60);
        Work work = new Work(lacking, looked);
        found(work, lacking, System.nanoTime(), List.of(new long[] {1, 3600}));
        found(work, looked, System.nanoTime(), List.of(new long[] {2, 7000}));
        java.util.Map<List<Object>, long[]> now = work.summary();
        long[] waiting = now.get(Arrays.asList(Kind.STATUS, false, Work.WAITING));
        check(now.size() == 1 && waiting[0] == 1 && waiting[1] == 3600, "the one that lacks something, and its hour", now.size(), waiting[0], waiting[1]);
    }

    /** If CERN cannot answer questions about the status at all, cutting them up would only make more of them. */
    static void statusQuestionsThatAlwaysFailDoNotMultiply(Path dir) throws Exception {
        Work.Missing trace = new Work.Missing(Kind.STATUS, true, 0);
        Work work = new Work(trace);
        List<long[]> jobs = new ArrayList<>();
        for (long i = 1; i <= 20_000; i++) jobs.add(new long[] {i, 400});
        found(work, trace, System.nanoTime(), jobs);
        int questions = 0;
        for (long end = System.nanoTime() + 5_000_000_000L; System.nanoTime() < end;) { // five minutes in fast motion
            work.lineUp();
            List<Work.Job> q = work.next();
            if (q == null || q.get(0).next == Kind.TRACE) continue;
            questions++;
            work.inVain(q, true);
        }
        check(questions < 100, "questions in five minutes", questions);
    }

    /** A job can report while its question is under way: asked about again at once, the two answers could overtake each other. */
    static void whoIsBeingAskedAboutIsNotAskedAboutAgain(Path dir) throws Exception {
        Work.Missing reread = Work.Missing.reread();
        Work work = new Work(reread);
        found(work, reread, System.nanoTime(), rows(1)); // silent for 400 s
        work.lineUp();
        Work.Job asked = one(work);
        found(work, reread, System.nanoTime(), List.of(new long[] {1, 390})); // it has reported since, and is silent again
        work.lineUp();
        check(eventually(work) == null, "asked twice at once");
        work.written(asked);
        found(work, reread, System.nanoTime(), List.of(new long[] {1, 390}));
        work.lineUp();
        check(eventually(work) != null, "and again once the answer is written");
    }

    static void ofTwoAnswersAboutAJobTheOneToTheLaterQuestionCounts(Path dir) throws Exception {
        Work.Missing reread = Work.Missing.reread();
        Work work = new Work(reread);
        found(work, reread, System.nanoTime(), rows(1));
        work.lineUp();
        List<Work.Job> job = List.of(one(work));
        Instant now = Instant.now();
        Writer.Answer earlier = new Writer.Answer(1, now, Kind.TRACE, job, null, null, null, null);
        Writer.Answer later = new Writer.Answer(1, now.plusSeconds(1), Kind.TRACE, job, null, null, null, null);
        check(Writer.latest(List.of(earlier, later)).get(1L) == later, "in the order of the questions");
        check(Writer.latest(List.of(later, earlier)).get(1L) == later, "the earlier question's answer came last");
    }

    static void onlyTheTraceOfAJobThatHasEndedIsTakenAsItIs(Path dir) throws Exception {
        Work.Missing traces = new Work.Missing(Kind.TRACE, false, 0); // of the others, whose traces are written meanwhile
        for (String how : new String[] {"its status says so", "the database says so", "CERN does not list it", "it runs", "its status cannot be had"}) {
            Work.Missing missing = new Work.Missing(Kind.STATUS, true, 0);
            Work work = new Work(missing);
            long began = System.nanoTime();
            work.found(missing, began, 1, 400, how.equals("the database says so"));
            work.foundAll(missing, began);
            work.lineUp();
            List<Work.Job> question = eventually(work);
            check(question != null && question.size() == 1, how, "one job", question);
            Work.Job job = question.get(0);
            if (how.equals("its status says so")) work.status(job, true, false);
            if (how.equals("it runs")) work.status(job, false, false);
            if (how.equals("its status cannot be had")) for (int i = 0; i < Work.TRIES; i++) work.inVain(List.of(job), false);
            else if (!how.equals("its status says so")) work.notListed(List.of(job));
            check(job.next == Kind.TRACE, how, "the trace is next", job.next);
            for (int i = 1; i < Work.TRIES; i++) {
                check(!job.takenAsItIs(), how, "taken before the last try", i);
                work.written(new Work.Job(1 + i, traces, false, 0, 0, 0)); // some other trace: this try counts
                check(work.inVain(List.of(job), true) == 0, how, "given up", i);
            }
            check(job.takenAsItIs() == (how.equals("its status says so") || how.equals("the database says so")), how, job.takenAsItIs());
        }
    }

    // --- Rows

    private static String end(Object[] row) {
        return row[6] + " " + row[12] + " " + row[17] + (Rows.withoutAnEnd(row) ? " told" : "");
    }

    private static void same(Object is, Object expected, String what) {
        check(is.equals(expected), what + ": " + is + ", not " + expected);
    }

    private static String proc(long at, Object core, Object percent, Object cpu) {
        return at + " [proc      ]: 00:00:01 " + core + " " + percent + " 1.00 " + cpu + " 500.00 600.00 8 6 2000 1.00 500.00 600.00 1 1\n";
    }

    private static final String BEGUN = "100 [state     ]: Job state transition from WAITING to ASSIGNED\n"
            + "200 [state     ]: Job state transition to STARTED |=| procinfotime: 200 \n";
    private static final String DONE = "900000 [state     ]: Job state transition from SAVING to DONE |=| procinfotime: 900000 \n";

    /** walltime, cputime, aliencpuefficiency, cpuefficiency of a row. */
    private static List<Object> spent(Rows rows, String lines) throws Exception {
        Object[] row = rows.trace(1, BEGUN + lines + DONE, false);
        return Arrays.asList(row[14], row[2], row[1], row[5]);
    }

    private static List<Object> spent(long wall, String cpu, String percent, String share) {
        return Arrays.asList(wall, cpu, percent, share);
    }

    /** What the image's parser makes too small (Spent): by the limit, after an earlier run, and at the end. */
    static void whatAJobHasSpentIsNotCutOff(Path dir) throws Exception {
        Rows rows = new Rows(dir.resolve("traces"));
        // 64 cores after 2 hours and 38 minutes, and a CPU time beyond seven days with a core time below
        same(spent(rows, proc(300, 600_000, "90.00", "540000.00") + proc(900, 960_000, "95.00", "912000.00")), spent(960_000, "912000.000000", "95.000000", "95%"), "over seven days");
        same(spent(rows, proc(300, 1000, "90.00", "604000.00") + proc(900, 2000, "95.00", "605000.00")), spent(2000, "605000.000000", "95.000000", "30250%"), "the CPU time alone");
        String again = proc(300, 600, "90.00", "500.00") + "400 [state     ]: Job resubmitted (back to WAITING)\n";
        same(spent(rows, again + proc(500, 600, "80.00", "480.00") + proc(1100, 1200, "81.00", "972.00")), spent(1200, "972.000000", "81.000000", "81%"), "the run before");
        same(spent(rows, proc(300, 600, "90.00", "540.00") + proc(310, 600, "92.00", "552.00")), spent(600, "552.000000", "92.000000", "92%"), "the last of two");
        same(spent(rows, proc(300, 600, "90.00", "540.00") + proc(310, 600, "0.00", "0.00")), spent(600, "540.000000", "90.000000", "90%"), "nothing added");
        String nines = "9".repeat(60); // any user can write such a line
        same(spent(rows, proc(300, 600, "90.00", "540.00") + proc(310, 600, nines, "600.00") + proc(311, 600, "90.00", nines) + proc(312, nines, "1.00", "1.00")
                + proc(313, 1_000_000_000, "1.00", "1.00")), spent(600, "540.000000", "90.000000", "90%"), "no times");
        check(rows.trace(1, BEGUN + proc(300, 600, nines, "540.00") + DONE, false) == null, "as before: no row that the database refuses");
        same(spent(rows, ""), spent(-1, "-1.000000", "-1.000000", null), "no line");
        same(spent(rows, proc(300, 0, "0.00", "0.00")), spent(-1, "-1.000000", "-1.000000", null), "no core time");
    }

    /** Where none of the three comes in, every number is the parser's own. */
    static void whatAJobHasSpentIsAsTheParserReadsIt(Path dir) throws Exception {
        Path traces = dir.resolve("traces");
        Rows rows = new Rows(traces);
        Random random = new Random(7);
        for (int job = 1; job <= 400; job++) {
            StringBuilder lines = new StringBuilder(BEGUN);
            long at = 200, core = 0;
            double cpu = 0;
            for (int i = random.nextInt(40); i > 0; i--) {
                at += random.nextInt(900);
                core += 1 + random.nextInt(9000);
                cpu = random.nextInt(12) == 0 ? cpu * random.nextDouble() : cpu + random.nextInt(9000) * random.nextDouble(); // it can fall
                String line = proc(at, core, String.format(Locale.ROOT, "%.2f", random.nextDouble() * 130), String.format(Locale.ROOT, "%.2f", cpu));
                if (random.nextInt(10) == 0) line = line.substring(0, random.nextInt(line.length() - 1)) + "\n"; // cut off
                if (random.nextInt(10) == 0) line = "  " + line;
                lines.insert(random.nextInt(4) == 0 ? BEGUN.length() : lines.length(), line); // and not in order
            }
            String text = lines + DONE;
            Object[] row = rows.trace(job, text, false);
            Path file = traces.resolve(job / 10000 + "/" + job + ".log");
            Files.createDirectories(file.getParent());
            Files.write(file, text.getBytes(StandardCharsets.UTF_8));
            Trace parser = new Trace(job);
            Files.delete(file);
            same(Arrays.asList(row[14], row[2], row[1], row[5]), spent(parser.getWallTime(), String.format(Locale.ROOT, "%f", parser.getCpuTime()),
                    String.format(Locale.ROOT, "%f", parser.getAliEnCpuEfficiency()), parser.getCpuEfficiency()), "trace " + job);
        }
    }

    /** finalTimestamp, savingTimestamp, lastStatusChangeTimestamp, and whether the row is told as one without an end. */
    static void aTraceWithoutAnEndIsEndedAtItsLastLine(Path dir) throws Exception {
        Rows rows = new Rows(dir.resolve("traces"));
        String ran = "100 [state     ]: Job state transition from WAITING to ASSIGNED\n"
                + "200 [state     ]: Job state transition to STARTED |=| procinfotime: 200 \n"
                + "210 [state     ]: Job state transition from STARTED to RUNNING |=| procinfotime: 210 \n";
        String saving = ran + "400 [state     ]: Job state transition from RUNNING to SAVING |=| procinfotime: 400 error: \n";
        try {
            rows.trace(1, ran, false);
            check(false, "a row of a trace without an end");
        } catch (Rows.Nothing expected) {
            // as before
        }
        // killed while it ran: no time of saving. The parser drops long [trace ] lines, the end is after them all the same
        String killed = ran + "300 [proc      ]: 00:01:30 90 1.00\n500 [trace     ]: Uploading the output files to the storage elements now\n";
        check(end(rows.trace(1, killed, true)).equals("500000 -1 210000 told"), "killed running", end(rows.trace(1, killed, true)));
        // killed while saving, with lines behind that one, and with none
        String went = saving + "500 [trace     ]: uploading\n";
        check(end(rows.trace(1, went, true)).equals("500000 400000 400000 told"), "killed saving", end(rows.trace(1, went, true)));
        check(end(rows.trace(1, saving, true)).equals("400001 400000 400000 told"), "killed as it began to save", end(rows.trace(1, saving, true)));
        // neither a line from the future nor one without a time, nor a number that no message begins with
        String odd = killed + "99999999999 [trace     ]: from the future\n600 is no message\nno time [trace     ]: x\n";
        check(end(rows.trace(1, odd, true)).equals("500000 -1 210000 told"), "odd lines", end(rows.trace(1, odd, true)));
        try {
            rows.trace(1, "something\nelse\n", true);
            check(false, "a row without a time");
        } catch (Rows.Nothing expected) {
            // nothing to end it at
        }
        // one with an end of its own is as before, and is not told as one without
        String done = saving + "600 [state     ]: Job state transition from SAVING to DONE |=| procinfotime: 600 \n700 [trace     ]: after\n";
        check(end(rows.trace(1, done, true)).equals("600000 400000 600000"), "with an end", end(rows.trace(1, done, true)));
        check(end(rows.trace(1, done, true)).equals(end(rows.trace(1, done, false))), "the same");
    }

    /** The master job and the TTL that the row of this log has. */
    private static String read(Rows rows, String log) throws Exception {
        Object[] row = rows.trace(1, log + "900 [state     ]: Job state transition from SAVING to DONE |=| procinfotime: 900 \n", false);
        return row[7] + " " + row[10];
    }

    /** Any user can write a [trace ] line, so only what reads like CERN's own, and came first, is believed. */
    static void whatTheImagesParserNeverFindsIsReadFromTheText(Path dir) throws Exception {
        Rows rows = new Rows(dir.resolve("traces"));
        String log = "100 [trace     ]: Job inserted by central.example [Masterjob is 7]\n"
                + "50 [trace     ]: Job inserted by me [Masterjob is 9], says my program\n" // not the whole message
                + "150 [trace     ]: Job asks for a TTL of 8 seconds, says my program\n" // nor this
                + "160 [trace     ]: x\r120 [trace     ]: Job asks for a TTL of 6 seconds\n" // only \n ends a line
                + "200 [trace     ]: Job asks for a TTL of 72000 seconds\n" // the agent's, before the program starts
                + "250 [trace     ]: Job resubmitted (back to WAITING)\n" // not the central services': those are [state ] lines
                + "300 [trace     ]: Job asks for a TTL of 5 seconds\n";
        check(read(rows, log).equals("7 72000"), "the first whole message", read(rows, log));
        String again = log + "400 [state     ]: Job resubmitted (back to WAITING)\n";
        check(read(rows, again).equals("7 -1"), "the last run says nothing", read(rows, again));
        String future = log + "999999999999 [state     ]: Job resubmitted (back to WAITING)\n";
        check(read(rows, future).equals("7 72000"), "a line from the future", read(rows, future));
        again += "600 [trace     ]: Job asks for a TTL of 1 seconds\n500 [trace     ]: Job asks for a TTL of 3600 seconds\n";
        check(read(rows, again).equals("7 3600"), "the first of the last run, whatever the order of the lines", read(rows, again));
        String old = "100 [trace     ]: Job 1 inserted from central.example [Master Job is 7]\n";
        check(read(rows, old).equals("7 -1"), "the old words", read(rows, old));
    }

    // --- Usage

    /** A line of what a job uses, as CERN's agent writes it (JobAgent.sendProcessResources); `core` is its RUNTIME, the core seconds. */
    private static String proc(long at, int core) {
        return at + " [proc      ]: 00:00:01 " + core + " 150.50 0.25 42.00 1000.50 1200.25 8 6 2000 1.00 1001.00 1201.00 3 4\n";
    }

    private static String state(long at, String what) {
        return at + " [state     ]: " + what + "\n";
    }

    private static String started(long at) {
        return state(at, "Job state transition from ASSIGNED to STARTED |=| procinfotime: " + at);
    }

    /** The core seconds of the lines that count, which say which lines these are; or "none". */
    private static String course(String log) {
        Usage usage = Usage.of(log);
        return usage.lines == 0 ? "none" : usage.lists[1];
    }

    /** The seconds of the clock at each line. */
    private static String seconds(String log) {
        return Usage.of(log).lists[0];
    }

    static void theCourseHasTheTenNumbersOfALineAndItsSecond(Path dir) {
        Usage one = Usage.of(proc(100, 28));
        String all = String.join(" ", one.lists);
        check(one.lines == 1 && all.equals("{0} {28} {150.5} {42.0} {0.25} {1000.5} {1200.25} {3} {1001.0} {1201.0} {4}"), "the columns", all);
        // CERN leaves a field empty, or says null, where it does not know it: the others keep their places
        String unknown = "100 [proc      ]:  28 150.50 0.25 42.00 1000.50 1200.25 8    1001.00 1201.00 3 4\r\n";
        check(String.join(" ", Usage.of(unknown).lists).equals(all), "with empty fields", course(unknown));
        String nulls = proc(100, 28).replace(" 6 2000 1.00 ", " null null  ");
        check(String.join(" ", Usage.of(nulls).lists).equals(all), "with null", course(nulls));
        String first = proc(100, 28).replace("00:00:01", "null").replace(" 3 4\n", " 3 null\n"); // FRUNTIME and DISKMAX
        // without a greatest so far, the line's own stands for it
        check(String.join(" ", Usage.of(first).lists).equals(all.replace("{4}", "{3}")), "with null at both ends", course(first));
        Usage two = Usage.of(proc(100, 28) + proc(700, 628));
        check(two.lines == 2 && two.lists[0].equals("{0,600}") && two.lists[1].equals("{28,628}") && two.lists[7].equals("{3,3}"), "one value a line",
                String.join(" ", two.lists));
        check(Usage.NONE.lines == 0 && String.join(" ", Usage.NONE.lists).equals("{} {} {} {} {} {} {} {} {} {} {}"), "empty lists");
    }

    /** A line as proc's, with these for the greatest so far: RMEMMAX, VMEMMAX and DISKMAX. */
    private static String peaked(long at, int core, String rss, String virtual, String disk) {
        return proc(at, core).replace(" 1001.00 1201.00 3 4\n", " " + rss + " " + virtual + " 3 " + disk + "\n");
    }

    /** The lists of the greatest so far: of rss_mb, virtual_mb and disk_mb. */
    private static String greatest(String log) {
        Usage usage = Usage.of(log);
        return usage.lists[8] + " " + usage.lists[9] + " " + usage.lists[10];
    }

    static void theGreatestSoFarIsTheAgentsAndWhereThatIsNoNumberTheGreaterOfTheOneBeforeAndTheLines(Path dir) {
        // every line itself has 1000.50 and 1200.25 of memory and 3 of disk; the peaks between two lines are in these only
        String said = peaked(100, 10, "2000.50", "3000.25", "40") + peaked(700, 610, "5000.00", "6000.00", "50");
        check(greatest(said).equals("{2000.5,5000.0} {3000.25,6000.0} {40,50}"), "as the agent says it", greatest(said));
        check(greatest(peaked(100, 10, "0.00", "0.00", "0") + proc(700, 610)).equals("{0.0,1001.0} {0.0,1201.0} {0,4}"), "as it comes, also below the line's own");
        String backwards = peaked(100, 10, "0", "0", "0") + peaked(700, 610, "5000", "6000", "50") + peaked(1300, 1210, "2000", "3000", "40");
        check(greatest(backwards).equals("{0.0,5000.0,2000.0} {0.0,6000.0,3000.0} {0,50,40}"), "nothing is made to grow", greatest(backwards));
        // any user of the Grid can write such a line, and CERN leaves a field empty where it does not know it
        for (String bad : new String[] {"", "null", "nan", "NaN", "Infinity", "-1.00", "1e5", "150,50", "12345678901234567890", "9".repeat(60)}) {
            String disk = bad.isEmpty() ? "null" : bad; // a line that ends without its last field is cut off
            String alone = peaked(100, 10, bad, bad, disk);
            check(Usage.of(alone).lines == 1 && greatest(alone).equals("{1000.5} {1200.25} {3}"), "still a line, and its own is the greatest", bad, greatest(alone));
            String later = said + peaked(1300, 1210, bad, bad, disk);
            check(greatest(later).equals("{2000.5,5000.0,5000.0} {3000.25,6000.0,6000.0} {40,50,50}"), "the one before", bad, greatest(later));
            String earlier = peaked(100, 10, "0.50", "0.25", "1") + peaked(700, 610, bad, bad, disk) + peaked(1300, 1210, bad, bad, disk);
            check(greatest(earlier).equals("{0.5,1000.5,1000.5} {0.25,1200.25,1200.25} {1,3,3}"), "the line's own", bad, greatest(earlier));
        }
        // nothing of an earlier run goes into the next one's
        String again = said + state(1000, "Job resubmitted (back to WAITING)") + peaked(2000, 10, "null", "null", "null");
        check(greatest(again).equals("{1000.5} {1200.25} {3}"), "of the last run", greatest(again));
    }

    static void theSecondsAreThoseOfTheClockSinceTheRunStarted(Path dir) {
        // a job of 8 cores: its core seconds go eight times as fast as the clock. Its first line can come before the change.
        String eight = started(1000) + proc(998, 0) + proc(1010, 80) + proc(1610, 4880);
        check(seconds(eight).equals("{0,10,610}") && course(eight).equals("{0,80,4880}"), "eight cores", seconds(eight), course(eight));
        // the change to STARTED as the central services note it
        for (String said : new String[] {"Job state transition to STARTED |=| procinfotime: 1000", "Job state transition from ASSIGNED to STARTED"}) {
            check(seconds(state(1000, said) + proc(1010, 80)).equals("{10}"), "since STARTED", said);
        }
        // and nothing else; without it, the run's first line stands for it
        for (String other : new String[] {"FAILED: Job state transition from ASSIGNED to STARTED", "Job state transition from STARTED to RUNNING",
            "Job state transition to STARTEDX"}) {
            check(seconds(state(1000, other) + proc(1010, 80) + proc(1610, 4880)).equals("{0,600}"), "not the start", other);
        }
        check(seconds("1000 [trace     ]: Job state transition to STARTED\n" + proc(1010, 80)).equals("{0}"), "a user's line");
        // an earlier run's STARTED is not this one's: after a resubmission,
        String again = started(100) + proc(110, 80) + state(500, "Job resubmitted (back to WAITING)");
        check(seconds(again + started(1000) + proc(1010, 80)).equals("{10}"), "its own");
        check(seconds(again + proc(1010, 80)).equals("{0}"), "none of its own after a resubmission");
        // and where only the core seconds tell the runs apart
        String told = started(100) + proc(110, 80) + proc(710, 4880);
        check(seconds(told + started(1000) + proc(1010, 80)).equals("{10}"), "its own, told by the core seconds");
        check(seconds(told + proc(1010, 80) + proc(1610, 4880)).equals("{0,600}"), "none of its own, told by the core seconds");
        // nor is that of a later run of which there is no line yet
        check(seconds(told + started(2000)).equals("{10,610}"), "a later run's", seconds(told + started(2000)));
        // a line from the future is not believed
        check(course(proc(100, 40) + proc(999_999_999_999L, 50)).equals("{40}"), "from the future");
    }

    static void onlyAWholeLineWithNumbersCountsForTheCourse(Path dir) {
        String whole = proc(100, 28).strip();
        for (int end = 0; end <= whole.lastIndexOf(' ') + 1; end++) { // cut off anywhere before its last field
            check(Usage.of(whole.substring(0, end)).lines == 0, "a line that is cut off", whole.substring(0, end));
        }
        check(course(whole).equals("{28}"), "the whole one", course(whole));
        for (String kept : new String[] {" 28 ", " 150.50 ", " 0.25 ", " 42.00 ", " 1000.50 ", " 1200.25 ", " 3 "}) {
            for (String bad : new String[] {"nan", "NaN", "Infinity", "-1.00", "1e5", "150,50", "null", "", "12345678901234567890", "9".repeat(60), "0.1234567890"}) {
                String line = whole.replaceFirst(java.util.regex.Pattern.quote(kept), " " + bad + " ");
                check(!line.equals(whole) && Usage.of(line).lines == 0, "not a number that counts", line);
            }
        }
        String[] others = {
            whole + " 5", // a field too many
            whole.replace(" 8 ", " "), // and one too few
            "100 [proc      ]: Execution completed. Time spent: real 10.50, user 8.00, sys 1.50, ",
            "100 [proc      ]: PID: 12, command: made-up, old value: 1.00, new value: 2.00, delta CPU time: 3.00, delta walltime: 4, usage: 5.00%",
            "100 [procfmt   ]: FRUNTIME | RUNTIME | CPUUSAGE | MEMUSAGE | CPUTIME | RMEM | VMEM | NOCPUS | CPUFAMILY | CPUMHZ",
            whole.replace("[proc      ]", "[trace     ]"),
            "100 [trace     ]: my program says " + whole, // not the start of a line
            "100 [trace     ]: x\r" + whole, // only \n ends one
            whole.replace("100 ", ""), // without its time
        };
        for (String line : others) check(Usage.of(line).lines == 0, "not a line of the course", line);
        // a field of a million characters is read without running out of stack, and is none of CERN's, whose line is kept
        String long_ = whole.replace(" 2000 ", " " + "x".repeat(1_000_000) + " ");
        check(course(long_).equals("none"), "a field of a million characters");
        check(course(whole.replace(" 2000 ", " " + "x".repeat(64) + " ")).equals("{28}"), "64 characters");
        check(course(whole.replace(" 2000 ", " " + "x".repeat(65) + " ")).equals("none"), "65 characters");
        check(course("").equals("none") && course(state(5, "Job state transition from RUNNING to DONE")).equals("none"), "no line at all");
    }

    static void onlyTheLinesOfTheLastRunCountForTheCourse(Path dir) {
        String first = proc(100, 40) + proc(700, 640);
        String second = proc(2000, 30) + proc(2600, 630);
        for (String said : new String[] {"Job resubmitted (back to WAITING)", "The job has been resubmited"}) {
            String log = first + state(1000, said) + proc(2000, 700) + proc(2600, 1300);
            check(course(log).equals("{700,1300}"), "after the resubmission", said, course(log));
            check(course(first + state(1000, said)).equals("none"), "a last run without a line", said);
        }
        // without such a line, the run time begins anew
        check(course(first + second).equals("{30,630}"), "begins anew", course(first + second));
        check(course(second + first).equals("{30,630}"), "in whatever order they arrived", course(second + first));
        check(course(proc(100, 40) + proc(2000, 30) + proc(3000, 20)).equals("{20}"), "three runs");
        // and where the earlier run was shorter than the first line of the next one, the assignment tells them apart
        for (String said : new String[] {"Job ASSIGNED to: ALICE::Made-Up::ARC", "Job state transition from WAITING to ASSIGNED |=| procinfotime: 1000",
            "Job state transition to ASSIGNED"}) {
            String log = state(50, said) + proc(100, 5) + state(1000, said) + proc(1100, 30) + proc(1700, 630);
            check(course(log).equals("{30,630}"), "after the assignment", said, course(log));
            String users = proc(100, 5) + "1000 [trace     ]: " + said + "\n" + proc(1100, 30);
            check(course(users).equals("{5,30}"), "only the central services say so", users);
        }
        check(course(proc(100, 40) + state(100, "Job state transition from RUNNING to SAVING") + proc(100, 40)).equals("{40,40}"), "another state");
        // two lines of the same second, in the order they happened to arrive
        check(course(proc(100, 40) + proc(700, 642) + proc(700, 640)).equals("{40,640,642}"), "one run", course(proc(700, 642) + proc(700, 640)));
    }

    static void twoLinesStampedTheWrongWayRoundAreOfOneRun(Path dir) {
        // two of CERN's servers, whose clocks differ: the earlier line has the later time, by a second
        String log = started(100) + proc(100, 0) + proc(3701, 36000) + proc(3700, 36008);
        check(course(log).equals("{0,36008,36000}") && seconds(log).equals("{0,3600,3601}"), "one run", course(log), seconds(log));
        // ten seconds apart still; further, and a fall says that a run has begun, as it does to less than half
        check(course(proc(700, 642) + proc(710, 640)).equals("{642,640}"), "ten seconds apart");
        check(course(proc(700, 642) + proc(711, 640)).equals("{640}"), "eleven seconds apart");
        check(course(proc(700, 642) + proc(701, 321)).equals("{642,321}"), "half");
        check(course(proc(700, 642) + proc(701, 320)).equals("{320}"), "less than half");
    }

    static void aLineFromTheFutureCutsNothingAway(Path dir) {
        for (String said : new String[] {"Job ASSIGNED to: ALICE::Made-Up::ARC", "Job resubmitted (back to WAITING)", "Job state transition to STARTED"}) {
            String log = started(100) + proc(110, 40) + state(999_999_999_999L, said);
            check(course(log).equals("{40}") && seconds(log).equals("{10}"), "from the future", said, course(log));
        }
    }

    static void anEarlierRunThatOnlyTheStartTellsApartIsLeftOut(Path dir) {
        // 5 core seconds before a run that begins with 80: nothing falls, and no line says assigned or resubmitted
        String log = started(100) + proc(110, 5) + started(1000) + proc(1010, 80) + proc(1610, 4880);
        check(course(log).equals("{80,4880}") && seconds(log).equals("{10,610}"), "only the last run", course(log), seconds(log));
        // a run's first line can come a minute before its change to STARTED is noted, and no more
        check(course(started(1000) + proc(940, 5) + proc(1010, 80)).equals("{5,80}"), "a minute before");
        check(course(started(1000) + proc(939, 5) + proc(1010, 80)).equals("{80}"), "more than a minute before");
    }

    private static String numbers(int from, int to) {
        return java.util.stream.IntStream.rangeClosed(from, to).mapToObj(String::valueOf).collect(java.util.stream.Collectors.joining(",", "{", "}"));
    }

    static void ofACourseThatIsTooLongTheLastLinesAreKept(Path dir) {
        List<String> lines = new ArrayList<>();
        for (int i = 1; i <= 100_000; i++) lines.add(proc(100 + i, i));
        Collections.shuffle(lines, new Random(1));
        Usage usage = Usage.of(String.join("", lines));
        check(usage.lines == Usage.MOST_LINES, "the limit", usage.lines);
        check(usage.lists[1].equals(numbers(100_001 - Usage.MOST_LINES, 100_000)), "the last ones, in order");
        check(usage.lists[0].equals(numbers(0, Usage.MOST_LINES - 1)), "from the first that is kept, without a STARTED");
        for (String list : usage.lists) check(list.split(",").length == Usage.MOST_LINES, "all of one length");
    }

    // --- the log

    /** Whoever keeps the logs may show them to anybody: what a trace or a JDL holds is not to be read there. */
    static void anErrorIsLoggedByItsSortAndNotWithWhatItQuotes(Path dir) throws Exception {
        String name = "bob" + "smith";
        Exception inner = null;
        try {
            Integer.parseInt(name);
        } catch (NumberFormatException e) {
            inner = e;
        }
        check(inner != null && inner.getMessage().contains(name), "the case is one", inner);
        Exception outer = new IllegalStateException("cannot read " + name, inner);
        for (String said : new String[] {Log.sort(outer), Log.way(outer)}) {
            check(!said.contains(name), "quoted", said);
            check(said.contains("java.lang.IllegalStateException at Units.") && said.contains("because of java.lang.NumberFormatException at "), "what and where", said);
        }
        Exception one = new Exception("one"), two = new Exception("two", one);
        one.initCause(two);
        check(Log.sort(one).length() < 1000, "one that is its own cause comes to an end", Log.sort(one));
        // the image's own parsers, given something else than what they read
        Rows rows = new Rows(dir.resolve("traces"));
        try {
            rows.jdl(7, "[ User = " + name + " { \"/alice/cern.ch/user/b/" + name + "\" ");
        } catch (Rows.Nothing e) {
            check(!e.getMessage().contains(name), "of a JDL", e.getMessage());
        }
    }

    // --- the off switch

    /** The collector's own class: whatever its loops are told to run waits behind a task that never ends. */
    static void theLoopsNeverRun(Path dir) throws Exception {
        Class<?> loops = Class.forName("JDLAndStatusFetcher");
        CollectorWithoutLoops.occupy(loops);
        AtomicInteger ran = new AtomicInteger();
        int executors = 0;
        for (java.lang.reflect.Field f : loops.getDeclaredFields()) {
            if (f.getType() != ScheduledExecutorService.class) continue;
            f.setAccessible(true);
            ((ScheduledExecutorService) f.get(null)).scheduleAtFixedRate(ran::incrementAndGet, 0, 1, TimeUnit.MILLISECONDS);
            executors++;
        }
        Thread.sleep(500);
        check(executors == 3 && ran.get() == 0, "ran", executors, ran.get());
        try {
            CollectorWithoutLoops.occupy(String.class);
        } catch (IllegalStateException e) {
            return;
        }
        check(false, "a collector without the loops we know has to be refused");
    }
}
