import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The texts of the traces on their way into trace_text: which dictionary they are packed with, and their making. Without a
 * dictionary in the table no text is made; this program makes none itself (TextTool).
 *
 * A text takes some 30 ms of a processor, the mask and the search most of them. So it is made in threads of its own, and the
 * answer goes to the writer from there: no connection to CERN waits for it. Where all of them are busy with texts that take
 * long, one waits for a place PATIENCE seconds at most, and the trace then goes on without its text.
 */
final class Texts {
    static final int THREADS = 4;
    private static final double PATIENCE = 5;

    private interface Making {
        void run() throws InterruptedException;
    }

    private final Metrics metrics;
    private final Writer writer;
    /** Short: while it is full, whoever asks CERN waits, and the traces in memory do not pile up. */
    private final BlockingQueue<Making> waiting = new ArrayBlockingQueue<>(THREADS);
    private volatile TraceText.Words words; // the newest one seen; null before there is one
    private volatile boolean known; // the table has been read: then no words says that it has no dictionary
    private String said = "";

    Texts(Metrics metrics, Writer writer) {
        this.metrics = metrics;
        this.writer = writer;
    }

    boolean known() {
        return known;
    }

    int waiting() {
        return waiting.size();
    }

    /**
     * Looks for a newer dictionary. A table that cannot be read is no failed look (Metrics.lookFailed): texts are worth no alert.
     */
    void takeUp(Landing db) {
        String say = null;
        try {
            TraceText.Words newer = TextTables.newerWords(db.open(), words == null ? 0 : words.number);
            if (newer != null) {
                use(newer);
                say = "the texts of the traces are kept, packed with dictionary " + newer.number;
            } else if (words == null) {
                say = "trace_text_dictionary has no dictionary yet: no text is kept (make trace-text-dictionary makes one)";
            }
            known = true;
        } catch (SQLException e) {
            if (!Landing.refusesTheStatement(e)) db.close(); // the connection; a table that is not there is not its fault
            say = "trace_text_dictionary cannot be read: " + Landing.said(e);
        }
        if (say != null && !say.equals(said)) {
            Log.line("%s", say);
            said = say;
        }
    }

    /** From now on texts are packed with these words. */
    void use(TraceText.Words newer) {
        words = newer;
        metrics.words(newer.number, newer.madeAt);
        known = true;
    }

    /**
     * Hands the answer about a trace to the writer, with the text where there is a dictionary.
     *
     * @param given the lines that the text goes without
     * @param answer what goes to the writer, with the text that is made for it, or null
     */
    void write(long job, String text, List<String> given, Function<TraceText, Writer.Answer> answer) throws InterruptedException {
        TraceText.Words now = words;
        if (now == null) {
            if (!known) metrics.textsRefused(1); // there may be one: this text is lost, and an earlier run's stays
            writer.write(answer.apply(null));
        } else if (!waiting.offer(() -> writer.write(answer.apply(of(job, text, given, now))), Time.steady(PATIENCE), TimeUnit.NANOSECONDS)) {
            Log.line("trace of %d: no place to make its text for %.0f s, it is not kept", job, PATIENCE);
            writer.write(answer.apply(TraceText.failed(now)));
        }
    }

    /** One of the threads that make texts. Never returns. */
    void make() throws InterruptedException {
        for (;;) Pulse.take(waiting).run();
    }

    /**
     * Nothing that goes wrong in here may cost the job its row of trace: then the line that says so stands for the text. What
     * went wrong is named by its sort only, as a message can quote the text.
     */
    private static TraceText of(long job, String text, List<String> given, TraceText.Words words) {
        try {
            TraceText made = TraceText.of(text, given, words);
            if (made.failed) Log.line("trace of %d: its text does not get smaller packed, it is not kept", job);
            return made;
        } catch (RuntimeException | StackOverflowError | OutOfMemoryError e) {
            Log.line("trace of %d: its text cannot be made: %s", job, e.getClass().getSimpleName());
            return TraceText.failed(words);
        }
    }
}
