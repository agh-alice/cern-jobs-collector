import java.sql.SQLException;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The tables that a row of trace is written with, in the same statement: trace_usage (Usage) and trace_text (TraceText).
 * Neither may ever cost a row of trace, nor the one the other. This says which of them a statement names, with what in them a
 * trace that the database refuses is tried again, and which table is left alone for a while because it was refused.
 */
final class Companions {
    /** Seconds until a table is tried again after the database has refused the statement that names it. */
    private static final double AGAIN = 60;

    /**
     * What a statement writes into one of the two: what the trace has for it; what stands for that where the database refuses
     * it, empty lists or the line that a text is not kept; or it does not name the table.
     */
    enum Part { ALL, EMPTY, NONE }

    static final class With {
        final Part course;
        final Part text;

        With(Part course, Part text) {
            this.course = course;
            this.text = text;
        }

        /** Whether the statement names a table beside trace. */
        boolean another() {
            return course != Part.NONE || text != Part.NONE;
        }
    }

    /** What one trace can be tried with, the least lost first. A table that is not named at all was at fault as a whole. */
    private static final List<With> LESS = List.of(
            new With(Part.ALL, Part.EMPTY), new With(Part.EMPTY, Part.ALL), new With(Part.EMPTY, Part.EMPTY),
            new With(Part.ALL, Part.NONE), new With(Part.NONE, Part.ALL), new With(Part.EMPTY, Part.NONE), new With(Part.NONE, Part.EMPTY),
            new With(Part.NONE, Part.NONE));

    private Usage.Counts courses; // null: trace_usage is not written
    private TraceText.Counts texts; // null: trace_text is not written
    private long coursesAgain = System.nanoTime(); // until then the statements do not name trace_usage
    private volatile boolean coursesBroken; // from when trace_usage is left alone until a course has been written again
    private long textsAgain = System.nanoTime();

    void keepCourses(Usage.Counts counts) {
        courses = counts;
    }

    void keepTexts(TraceText.Counts counts) {
        texts = counts;
    }

    boolean coursesKept() {
        return courses != null;
    }

    boolean textsKept() {
        return texts != null;
    }

    /** For any thread. */
    boolean coursesWritten() {
        return courses != null && !coursesBroken;
    }

    /** What a batch is written with: all of each table that there is something for and that is not left alone just now. */
    With first(boolean haveCourses, boolean haveTexts) {
        long now = System.nanoTime();
        return new With(haveCourses && now - coursesAgain >= 0 ? Part.ALL : Part.NONE, haveTexts && now - textsAgain >= 0 ? Part.ALL : Part.NONE);
    }

    /**
     * @param lines whether the trace has lines of a course, without which an empty row is what it has
     * @param text whether it has a text
     * @return what else one trace can be tried with that was refused with `first`
     */
    static List<With> less(With first, boolean lines, boolean text) {
        return LESS.stream()
                .filter(with -> fits(with.course, first.course, lines) && fits(with.text, first.text, text))
                .filter(with -> with.course != first.course || with.text != first.text)
                .collect(Collectors.toList());
    }

    private static boolean fits(Part part, Part first, boolean something) {
        if (first == Part.NONE) return part == Part.NONE;
        return something || part != Part.EMPTY;
    }

    /** The database has taken `with` and not `first`: a table that is named no more was what it refused. */
    void took(With first, With with, SQLException why) {
        if (first.course != Part.NONE && with.course == Part.NONE) {
            Log.line("trace_usage cannot be written, so traces are written without it for %.0f s: %s", AGAIN, Landing.said(why));
            coursesAgain = System.nanoTime() + Time.nanos(AGAIN);
            coursesBroken = true;
        }
        if (first.text != Part.NONE && with.text == Part.NONE) {
            Log.line("trace_text cannot be written, so traces are written without their text for %.0f s: %s", AGAIN, Landing.said(why));
            textsAgain = System.nanoTime() + Time.nanos(AGAIN);
        }
    }

    void courses(long rows, long lines) {
        courses.courses(rows, lines);
    }

    void text(TraceText text, TraceText.Packed packed) {
        if (text.failed) texts.textsRefused(1);
        else texts.text(packed.plain, packed.bytes.length, text.masked, text.withheld);
    }

    /**
     * Traces have been written with `with`: those without what there was for one of the tables are counted.
     *
     * @param texted how many of them had a text
     */
    void wrote(With with, boolean haveCourses, long texted, long traces) {
        if (with.course == Part.ALL) coursesBroken = false;
        if (haveCourses && with.course != Part.ALL) courses.coursesRefused(traces);
        if (texted > 0 && with.text != Part.ALL) texts.textsRefused(texted);
    }
}
