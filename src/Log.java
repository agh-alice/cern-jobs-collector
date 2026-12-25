import java.io.OutputStream;
import java.io.PrintStream;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

final class Log {
    /** Taken at the start: whatever is done with System.out later, our lines get there. */
    private static final PrintStream OUT = System.out;

    private Log() {
    }

    static void line(String format, Object... args) {
        OUT.println(Instant.now().truncatedTo(ChronoUnit.MILLIS) + " " + String.format(Locale.ROOT, format, args));
    }

    /** What others print to standard output from now on is lost. Standard error stays. */
    static void onlyOurs() {
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
    }
}
