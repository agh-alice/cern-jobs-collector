import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk;
import io.opentelemetry.sdk.common.Clock;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Records the paths with OpenTelemetry's Java SDK, set up by its own variables (docs/decisions/0014). The only class that knows
 * it: where paths are off, none of this is loaded.
 *
 * Spans wait in a queue that drops them when it is full, and a thread of the SDK sends them, so that a receiver that is away,
 * slow or refusing costs spans and nothing else. Whatever fails in here, a missing class among it, turns paths off and says so:
 * a LinkageError of a thread that asks CERN would end the program.
 */
final class OtelSpans extends Spans.Recorder {
    /** What the variables of OpenTelemetry leave unsaid; any of them replaces these. */
    private static final Map<String, String> DEFAULTS = Map.of(
            "otel.service.name", "job-details-fetcher",
            // the Java machine's own client, which the sender takes, speaks no other
            "otel.exporter.otlp.protocol", "http/protobuf",
            // the metrics are Prometheus's, and no log goes this way; the SDK would send both
            "otel.metrics.exporter", "none",
            "otel.logs.exporter", "none",
            "otel.exporter.otlp.timeout", "5000",
            "otel.bsp.export.timeout", "5000",
            // a write ends up to 500 questions at once
            "otel.bsp.max.queue.size", "8192",
            // a write takes up to 500 answers; of more links than 128 the SDK would drop the rest without a word
            "otel.span.link.count.limit", "512");
    /** The queue is sent for so long at the end, and no longer. */
    private static final long FLUSH_MILLIS = 250;
    /** Kept here: java.util.logging holds its loggers weakly. */
    private static final Logger THEIRS = Logger.getLogger("io.opentelemetry");

    private final Tracer tracer;
    private final Clock clock = Clock.getDefault();
    private final Counts counts;
    private volatile boolean broken;

    /** What has ended, been sent and been refused. */
    private static final class Counts {
        final AtomicLong ended = new AtomicLong();
        final AtomicLong sent = new AtomicLong();
        final AtomicLong failed = new AtomicLong();
    }

    private OtelSpans(Tracer tracer, Counts counts) {
        this.tracer = tracer;
        this.counts = counts;
    }

    /**
     * In a thread of a group of its own, which the SDK's threads and those of the HTTP client are born into: one of them that
     * dies is said, and does not end the program, as one of its own threads that dies does (Fetcher.main).
     */
    static void open() throws InterruptedException {
        // What the SDK would log quotes its exceptions. What matters is said by Sent, below.
        THEIRS.setLevel(Level.OFF);
        ThreadGroup group = new ThreadGroup("paths") {
            @Override
            public void uncaughtException(Thread thread, Throwable e) {
                Log.line("paths: a thread of theirs has died, %s: %s", thread.getName(), Log.sort(e));
            }
        };
        Thread setup = new Thread(group, () -> {
            try {
                setUp(group);
            } catch (Exception | LinkageError e) {
                Log.line("no paths: %s", Log.sort(e));
            }
        }, "paths-setup");
        setup.start();
        setup.join();
    }

    private static void setUp(ThreadGroup group) {
        Counts counts = new Counts();
        OpenTelemetrySdk sdk = AutoConfiguredOpenTelemetrySdk.builder()
                .addPropertiesSupplier(() -> DEFAULTS)
                .addSpanExporterCustomizer((exporter, config) -> new Sent(exporter, counts))
                .addTracerProviderCustomizer((provider, config) -> provider.addSpanProcessor(new Ended(counts)))
                .disableShutdownHook() // it would wait for as long as an export may take
                .build()
                .getOpenTelemetrySdk();
        SdkTracerProvider provider = sdk.getSdkTracerProvider();
        Runtime.getRuntime().addShutdownHook(new Thread(group, () -> provider.shutdown().join(FLUSH_MILLIS, TimeUnit.MILLISECONDS), "paths-end"));
        Spans.recordWith(new OtelSpans(sdk.getTracer("job-details-fetcher"), counts));
        Log.line("paths are on: spans go by OTLP to the endpoint that is set");
    }

    /** Counts the spans that are recorded, so that what has not arrived shows: the queue drops without a figure of its own. */
    private static final class Ended implements SpanProcessor {
        private final Counts counts;

        Ended(Counts counts) {
            this.counts = counts;
        }

        @Override
        public void onStart(Context parent, ReadWriteSpan span) {
        }

        @Override
        public boolean isStartRequired() {
            return false;
        }

        @Override
        public void onEnd(ReadableSpan span) {
            if (span.getSpanContext().isSampled()) counts.ended.incrementAndGet();
        }

        @Override
        public boolean isEndRequired() {
            return true;
        }
    }

    /** What the receiver takes, counted, and said when it changes. */
    private static final class Sent implements SpanExporter {
        private final SpanExporter exporter;
        private final Counts counts;
        private boolean taking = true; // guarded by this

        Sent(SpanExporter exporter, Counts counts) {
            this.exporter = exporter;
            this.counts = counts;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            int n = spans.size();
            CompletableResultCode result = exporter.export(spans);
            result.whenComplete(() -> done(n, result));
            return result;
        }

        private synchronized void done(int n, CompletableResultCode result) {
            (result.isSuccess() ? counts.sent : counts.failed).addAndGet(n);
            if (result.isSuccess() == taking) return;
            taking = result.isSuccess();
            Throwable why = result.getFailureThrowable();
            if (taking) Log.line("paths: the receiver takes the paths again");
            else Log.line("paths: the receiver does not take the paths, spans are lost meanwhile: %s", why == null ? "no reason given" : Log.sort(why));
        }

        @Override
        public CompletableResultCode flush() {
            return exporter.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return exporter.shutdown();
        }
    }

    private long epoch(long nanos) {
        return clock.now() - (System.nanoTime() - nanos);
    }

    /** Whatever goes wrong in here ends the paths, not the program. A memory that is full is not the paths' own: it goes on. */
    private <T> T safely(Supplier<T> what, T otherwise) {
        if (broken) return otherwise;
        try {
            return what.get();
        } catch (RuntimeException | LinkageError | StackOverflowError | AssertionError e) {
            broken = true;
            Log.line("paths stop: %s", Log.sort(e));
            return otherwise;
        }
    }

    private void safely(Runnable what) {
        safely(() -> {
            what.run();
            return null;
        }, null);
    }

    @Override
    Spans.Span begin(String name, boolean client, Spans.Span parent, long nanos, List<Spans.Span> links) {
        return safely(() -> {
            io.opentelemetry.api.trace.SpanBuilder builder = tracer.spanBuilder(name)
                    .setSpanKind(client ? SpanKind.CLIENT : SpanKind.INTERNAL)
                    .setStartTimestamp(epoch(nanos), TimeUnit.NANOSECONDS);
            if (parent instanceof Recorded) builder.setParent(Context.root().with(((Recorded) parent).span));
            else builder.setNoParent();
            // only those that are recorded: a link to a path that nobody keeps leads nowhere
            for (Spans.Span link : links) if (link.recorded()) builder.addLink(((Recorded) link).span.getSpanContext());
            return new Recorded(builder.startSpan());
        }, Spans.Span.NONE);
    }

    @Override
    long[] counts() {
        return new long[] {counts.ended.get(), counts.sent.get(), counts.failed.get()};
    }

    private static <T> Map<Spans.Key, AttributeKey<T>> keys(Function<String, AttributeKey<T>> of) {
        Map<Spans.Key, AttributeKey<T>> keys = new EnumMap<>(Spans.Key.class);
        for (Spans.Key key : Spans.Key.values()) keys.put(key, of.apply(key.name));
        return keys;
    }

    private static final Map<Spans.Key, AttributeKey<String>> TEXTS = keys(AttributeKey::stringKey);
    private static final Map<Spans.Key, AttributeKey<Long>> NUMBERS = keys(AttributeKey::longKey);
    private static final Map<Spans.Key, AttributeKey<Double>> AMOUNTS = keys(AttributeKey::doubleKey);
    private static final Map<Spans.Key, AttributeKey<Boolean>> FLAGS = keys(AttributeKey::booleanKey);
    private static final Map<Spans.Key, AttributeKey<List<Long>>> LISTS = keys(AttributeKey::longArrayKey);

    private final class Recorded extends Spans.Span {
        private final io.opentelemetry.api.trace.Span span;

        Recorded(io.opentelemetry.api.trace.Span span) {
            this.span = span;
        }

        @Override
        Spans.Span set(Spans.Key key, String value) {
            safely(() -> {
                span.setAttribute(TEXTS.get(key), value);
            });
            return this;
        }

        @Override
        Spans.Span set(Spans.Key key, long value) {
            safely(() -> {
                span.setAttribute(NUMBERS.get(key), value);
            });
            return this;
        }

        @Override
        Spans.Span set(Spans.Key key, double value) {
            safely(() -> {
                span.setAttribute(AMOUNTS.get(key), value);
            });
            return this;
        }

        @Override
        Spans.Span set(Spans.Key key, boolean value) {
            safely(() -> {
                span.setAttribute(FLAGS.get(key), value);
            });
            return this;
        }

        @Override
        Spans.Span set(Spans.Key key, long[] values) {
            safely(() -> {
                span.setAttribute(LISTS.get(key), java.util.Arrays.stream(values).boxed().collect(java.util.stream.Collectors.toList()));
            });
            return this;
        }

        @Override
        Spans.Span failed(String type, Throwable why) {
            safely(() -> {
                span.setAttribute(TEXTS.get(Spans.Key.ERROR_TYPE), type);
                span.setStatus(StatusCode.ERROR, why == null ? "" : Log.sort(why));
            });
            return this;
        }

        @Override
        boolean recorded() {
            return safely(() -> span.getSpanContext().isSampled(), false);
        }

        @Override
        String ids() {
            return safely(() -> {
                SpanContext context = span.getSpanContext();
                return context.isSampled() ? " trace_id=" + context.getTraceId() + " span_id=" + context.getSpanId() : "";
            }, "");
        }

        @Override
        void end(long nanos) {
            safely(() -> {
                span.end(epoch(nanos), TimeUnit.NANOSECONDS);
            });
        }
    }
}
