import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;

/** Every waiting time in this program goes through here, so that a test can run it in fast motion. */
final class Time {
    private static final double FASTER = Double.parseDouble(System.getProperty("fetcher.faster", "1"));

    /**
     * Run on every new connection to the database: job_info.last_update has no zone, so all that write and compare it go by
     * UTC, whatever an image or the database says. The driver sends the Java machine's zone when it connects, which the
     * options of a login do not override: hence a statement.
     */
    static final String IN_UTC = "SET TimeZone = 'UTC'";

    private Time() {
    }

    static long nanos(double seconds) {
        return (long) (seconds / FASTER * 1e9);
    }

    static long millis(double seconds) {
        return (long) (seconds / FASTER * 1e3);
    }

    /**
     * Nanoseconds since the machine started, which /proc/uptime gives in hundredths of a second, "including time spent in
     * suspend" (proc_uptime(5)). Nobody sets this clock, and it is the same for a program and the one that follows it in the pod.
     */
    static long sinceStartOfMachine() {
        try {
            String uptime = Files.readString(Path.of("/proc/uptime"));
            return new BigDecimal(uptime.substring(0, uptime.indexOf(' '))).movePointRight(9).longValueExact();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** For the lease, the network and the database: at most ten times faster, or a test would trip over its own pauses. */
    static long steady(double seconds) {
        return (long) (seconds / Math.min(FASTER, 10) * 1e9);
    }
}
