import java.sql.SQLException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.function.Function;

/**
 * The texts of the traces on their way into trace_text: which dictionary they are packed with, and their making. Without a
 * dictionary in the table no text is made; this program makes none itself (TextTool).
 *
 * A text takes some 30 ms of a processor, the mask and the search most of them. So it is made in threads of its own, and the
 * answer goes to the writer from there: no connection to CERN waits for it.
 */
final class Texts {
    static final int THREADS = 4;

    private interface Making {
        void run() throws InterruptedException;
    }

    private final Metrics metrics;
    private final Writer writer;
    /** Short: while it is full, whoever asks CERN waits, and the traces in memory do not pile up. */
    private final BlockingQueue<Making> waiting = new ArrayBlockingQueue<>(THREADS);
    private volatile TraceText.Words words; // the newest one seen; null before there is one
    private String said = "";

    Texts(Metrics metrics, Writer writer) {
        this.metrics = metrics;
        this.writer = writer;
    }

    /**
     * Looks for a newer dictionary. A table that cannot be read is no failed look (Metrics.lookFailed): texts are worth no alert.
     *
     * @return whether it could look
     */
    boolean takeUp(Landing db) {
        String say = null;
        boolean well = false;
        try {
            TraceText.Words newer = TextTables.newerWords(db.open(), words == null ? 0 : words.number);
            if (newer != null) {
                words = newer;
                metrics.words(newer.number, newer.madeAt);
                say = "the texts of the traces are kept, packed with dictionary " + newer.number;
            } else if (words == null) {
                say = "trace_text_dictionary has no dictionary yet: no text is kept (make trace-text-dictionary makes one)";
            }
            well = true;
        } catch (SQLException e) {
            db.close();
            say = "trace_text_dictionary cannot be read: " + Landing.said(e);
        }
        if (say != null && !say.equals(said)) {
            Log.line("%s", say);
            said = say;
        }
        return well;
    }

    /**
     * Hands the answer about a trace to the writer, with the text where there is a dictionary.
     *
     * @param answer what goes to the writer, with the text that is made for it, or null
     */
    void write(long job, String text, Usage course, Function<TraceText, Writer.Answer> answer) throws InterruptedException {
        TraceText.Words now = words;
        if (now == null) writer.write(answer.apply(null));
        else Pulse.put(waiting, () -> writer.write(answer.apply(of(job, text, course, now))));
    }

    /** One of the threads that make texts. Never returns. */
    void make() throws InterruptedException {
        for (;;) Pulse.take(waiting).run();
    }

    /**
     * Nothing that goes wrong in here may cost the job its row of trace: then an empty text stands for it. What went wrong is
     * named by its sort only, as a message can quote the text.
     */
    private static TraceText of(long job, String text, Usage course, TraceText.Words words) {
        try {
            return TraceText.of(text, course, words);
        } catch (RuntimeException | StackOverflowError | OutOfMemoryError e) {
            Log.line("trace of %d: its text cannot be made, an empty one stands for it: %s", job, e.getClass().getSimpleName());
            return TraceText.failed(words);
        }
    }
}
