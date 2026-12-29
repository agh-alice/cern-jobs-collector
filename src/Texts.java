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
        Spans.Span path = Spans.current(); // of the question; a thread that makes the text goes on with it
        if (now == null) {
            if (!known) {
                metrics.textsRefused(1); // there may be one: this text is lost, and an earlier run's stays
                path.failed("text_not_kept");
            }
            writer.write(answer.apply(null));
            return;
        }
        Spans.Span turn = Spans.begin("wait for a text thread");
        Making making = () -> {
            turn.end();
            writer.write(answer.apply(made(job, text, given, now, path)));
        };
        if (!waiting.offer(making, Time.steady(PATIENCE), TimeUnit.NANOSECONDS)) {
            turn.failed("text_not_kept").end();
            Log.line("trace of %d: no place to make its text for %.0f s, it is not kept%s", job, PATIENCE, path.ids());
            writer.write(answer.apply(TraceText.failed(now)));
        }
    }

    /** The text, made under a span of its own, which says what became of it: in numbers and words, nothing of the text. */
    @SuppressWarnings("try") // a scope is there to be closed
    private static TraceText made(long job, String text, List<String> given, TraceText.Words words, Spans.Span path) {
        try (Spans.In in = path.in(); Spans.Span span = Spans.begin("mask and pack the text")) {
            TraceText made = of(job, text, given, words);
            span.set(Spans.Key.TEXT_DICTIONARY, made.dictionary);
            if (made.failed) return failed(span, made);
            span.set(Spans.Key.TEXT_PLAIN, made.packed.plain).set(Spans.Key.TEXT_PACKED, made.packed.bytes.length).set(Spans.Key.TEXT_MASKED, made.masked);
            if (made.withheld != null) span.set(Spans.Key.TEXT_WITHHELD, made.withheld).failed("text_withheld");
            return made;
        }
    }

    private static TraceText failed(Spans.Span span, TraceText made) {
        span.failed("text_not_kept");
        return made;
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
            if (made.failed) Log.line("trace of %d: its text does not get smaller packed, it is not kept%s", job, Spans.current().ids());
            return made;
        } catch (RuntimeException | StackOverflowError | OutOfMemoryError e) {
            Log.line("trace of %d: its text cannot be made: %s%s", job, e.getClass().getSimpleName(), Spans.current().ids());
            return TraceText.failed(words);
        }
    }
}
