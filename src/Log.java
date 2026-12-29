import org.postgresql.util.PSQLException;

import java.io.OutputStream;
import java.io.PrintStream;
import java.sql.SQLException;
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

    /**
     * An exception by its sort and by where it came from, with those that caused it, and without a message: that can quote what
     * was being read, as a NumberFormatException does, and so a piece of a trace or of a JDL, with names and paths in it. Whoever
     * keeps logs shows them to more people than those.
     */
    static String sort(Throwable e) {
        StringBuilder out = new StringBuilder();
        int most = 5;
        for (Throwable one = e; one != null && most > 0; one = one.getCause(), most--) {
            StackTraceElement[] at = one.getStackTrace();
            out.append(out.length() == 0 ? "" : ", because of ").append(one.getClass().getName());
            if (at.length > 0) out.append(" at ").append(at[0].getClassName()).append('.').append(at[0].getMethodName()).append(':').append(at[0].getLineNumber());
        }
        return out.toString();
    }

    /** What the database says, without the details of its report, which can quote the whole row that it refuses. */
    static String said(SQLException e) {
        if (e instanceof PSQLException && ((PSQLException) e).getServerErrorMessage() != null) return ((PSQLException) e).getServerErrorMessage().getMessage();
        return e.getMessage();
    }

    /** As `sort`, with every step of the way: for one that ends the program. */
    static String way(Throwable e) {
        StringBuilder out = new StringBuilder(sort(e));
        for (StackTraceElement at : e.getStackTrace()) out.append("\n\tat ").append(at);
        return out.toString();
    }

    /** What others print to standard output from now on is lost. Standard error stays. */
    static void onlyOurs() {
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));
    }
}
