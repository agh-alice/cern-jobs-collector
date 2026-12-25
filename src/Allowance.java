import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.LongSupplier;

/**
 * What may go out above the mean: the usual token bucket, as in golang.org/x/time/rate and Bucket4j. It begins full with `full`
 * requests, is filled with `refill` a second, and what has come in is counted when it is asked, not by a timer. So in any day at
 * most `full` and a day of `refill` leave it, which together are what the mean allows. Our own, because the image has no library
 * for it, and because what is left has to outlast a crash.
 *
 * The file never says more than is left: it holds what is left, less the most that can go out before it is written again. So a
 * program that ends at any moment is followed by one that begins with no more than it had. A new pod has no file and begins full.
 */
final class Allowance {
    /** So many seconds of the most above the mean are saved up, and no more than so many seconds of the mean. */
    private static final double SAVED = 6 * 3600;
    private static final double OF_THE_MEAN = 4 * 3600;
    private static final double DAY = 86_400;
    /** How often the file is written. */
    private static final double WRITTEN = 60;
    /** A file from so many ms after now is still one of ours: a clock that has been set back a little. */
    private static final long AHEAD = 60_000;

    final double full;
    final double refill;
    private final double reserve; // the most that can go out until the file is written again
    private final double enough; // with so many it is not spent any more: a minute of filling, so that it does not flicker
    private final long interval = Time.nanos(WRITTEN);
    private final Path file;
    private final LongSupplier clock; // nanoseconds, for what comes in while the program runs
    private final LongSupplier date; // milliseconds, for what has come in while it did not

    private double left;
    private long counted; // when `left` was
    private boolean spent;
    private double written; // what the file says, since `writtenAt`
    private long writtenAt;
    private boolean saved; // whether this program has written it
    private boolean stuck; // the file could not be written: nothing is taken until it can

    /** @param most requests a second, more than `mean`; @param mean requests a second over a day, above 0 */
    Allowance(double most, double mean, Path file, LongSupplier clock, LongSupplier date) {
        this.file = file;
        this.clock = clock;
        this.date = date;
        full = Math.max(1, Math.min((most - mean) * seconds(SAVED), mean * seconds(OF_THE_MEAN)));
        refill = mean - full / seconds(DAY);
        reserve = Math.max(1, most * seconds(WRITTEN));
        enough = Math.min(full, Math.max(10, refill * seconds(WRITTEN)));
        left = restored();
        counted = clock.getAsLong();
        spent = left < enough;
        Log.line("over a day %.1f requests a second on average: what is not asked is saved up, to %.0f requests, filled with %.1f a second; %.0f are there",
                mean, full, refill, left);
    }

    /** The six hours of the allowance and the minute between two writes run in fast motion in tests; requests a second do not. */
    private static double seconds(double real) {
        return Time.nanos(real) / 1e9;
    }

    /** What the file says, and what has come in since. No file, or one that says nothing that could be true: full. */
    private double restored() {
        try {
            String[] said = Files.readString(file).trim().split(" ");
            if (said.length != 2) throw new IllegalArgumentException("it does not hold two numbers");
            double then = Double.parseDouble(said[0]);
            long age = date.getAsLong() - Long.parseLong(said[1]);
            if (!Double.isFinite(then)) throw new IllegalArgumentException(said[0] + " is not a number of requests");
            if (age < -AHEAD) throw new IllegalArgumentException("it is from the future");
            return Math.max(0, Math.min(full, then + refill * Math.max(0, age) / 1000));
        } catch (NoSuchFileException e) {
            return full;
        } catch (IOException | IllegalArgumentException e) {
            Log.line("cannot go by %s, so all that can be saved up is taken to be there: %s", file, e);
            return full;
        }
    }

    /** Takes one request, if there is one. @return 0, or after how many nanoseconds to try again */
    synchronized long take() {
        count();
        if (left < 1) return refill > 0 ? (long) ((1 - left) / refill * 1e9) + 1 : 1_000_000_000L;
        // The last condition never holds, by the arithmetic of `reserve`. It is asked all the same: then the file cannot say
        // too much, whoever sends at whatever speed.
        boolean due = !saved || counted - writtenAt >= interval || left - 1 < Math.min(full, written + refill * (counted - writtenAt) / 1e9);
        stuck = due && !write();
        if (stuck) return 1_000_000_000L;
        left--;
        return 0;
    }

    /** Requests that are there. */
    synchronized double left() {
        count();
        return left;
    }

    /** Whether it has been used up, and has not filled again for a minute: then what fills it is the speed. */
    synchronized boolean spent() {
        count();
        return spent;
    }

    synchronized boolean stuck() {
        return stuck;
    }

    private void count() {
        long now = clock.getAsLong();
        left = Math.min(full, left + refill * (now - counted) / 1e9);
        counted = now;
        if (!spent && left < 1) {
            spent = true;
            Log.line("what was saved up is used: %.1f requests a second until there is less to ask", refill);
        } else if (spent && left >= enough) {
            spent = false;
            Log.line("%.0f requests are saved up again", left);
        }
    }

    /** Whole or not at all: a new file, then renamed over the old one. */
    private boolean write() {
        long says = (long) Math.floor(left - reserve);
        try {
            Path next = file.resolveSibling(file.getFileName() + ".new");
            Files.writeString(next, says + " " + date.getAsLong() + "\n");
            Files.move(next, file, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            if (!stuck) Log.line("cannot write %s, so nothing is asked until it can be: %s", file, e);
            return false;
        }
        written = says;
        writtenAt = counted;
        saved = true;
        return true;
    }
}
