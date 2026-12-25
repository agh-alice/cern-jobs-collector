import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Three days of the brake with an allowance, with peaks, pauses and crashes: test_allowance.py runs it with
 * -Dfetcher.faster=8640, so that a day is ten seconds, the six hours of the allowance two and a half, and it holds 200 requests.
 * Rates are not scaled: 200 in a second, 120 on average, filled with 100.
 */
final class Days {
    private static final double DAY = 10;

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        List<Long> sent = Collections.synchronizedList(new ArrayList<>());
        Random chance = new Random(1);
        long begin = System.nanoTime();
        int crashes = 0;
        for (; System.nanoTime() - begin < 3 * DAY * 1e9; crashes++) {
            Brake brake = new Brake(200, 120, dir.resolve("stop"));
            brake.lease(System.nanoTime(), System.nanoTime() + 3_600_000_000_000L);
            for (int i = 0; i < 4; i++) hammer(brake, sent);
            for (int i = 0; i < 6; i++) { // up to full speed
                Thread.sleep(5);
                brake.answered(Kind.JDL, 0.05);
            }
            Thread.sleep(500 + chance.nextInt(2500));
            if (chance.nextBoolean()) { // nothing to ask for a while
                Files.createFile(dir.resolve("stop"));
                Thread.sleep(chance.nextInt(2000));
                Files.delete(dir.resolve("stop"));
                Thread.sleep(chance.nextInt(1000));
            }
            brake.endLease(); // the program is gone, and what it knew with it
            Thread.sleep(20);
        }
        long[] at = sent.stream().mapToLong(Long::longValue).sorted().toArray();
        int most = 0;
        for (int first = 0, last = 0; last < at.length; last++) {
            while (at[last] - at[first] >= DAY * 1e9) first++;
            most = Math.max(most, last - first + 1);
        }
        System.out.println(at.length + " requests, " + crashes + " crashes, at most " + most + " in a day of " + 120 * DAY);
        // 3: noted a moment after they were taken, and the clock of the allowance goes in hundredths of a second
        if (most > 120 * DAY + 3) throw new AssertionError("more in a day than the mean allows: " + most);
        if (crashes < 10 || most < 0.8 * 120 * DAY) throw new AssertionError("this has shown nothing: " + crashes + " crashes, " + most);
        System.exit(0);
    }

    private static void hammer(Brake brake, List<Long> sent) {
        Thread thread = new Thread(() -> {
            try {
                while (true) brake.send(() -> sent.add(System.nanoTime()));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        thread.setDaemon(true);
        thread.start();
    }
}
