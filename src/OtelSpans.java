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

import java.util.Arrays;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Records the paths with OpenTelemetry's Java SDK, set up by its own variables (docs/decisions/0014). The only class that knows
 * it: where paths are off, none of this is loaded.
 *
 * Spans wait in a queue that drops them when it is full, and a thread of the SDK sends them, so that a receiver that is away,
 * slow or refusing costs spans and nothing else. Whatever fails in here, a missing class or a full memory among it, turns paths
 * off and says so (stop), and so does the death of a thread of theirs: a LinkageError of a thread that asks CERN would end the
 * program, and so would a memory that is full in a thread that makes a text. A memory that stays full ends it all the same, by
 * what the program itself takes.
 */
final class OtelSpans extends Spans.Recorder {
    /** What the variables of OpenTelemetry leave unsaid; any of them replaces these. */
    private static final Map<String, String> DEFAULTS = Map.of(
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
    private final SdkTracerProvider provider;
    private final Clock clock = Clock.getDefault();
    private final Counts counts;
    private final AtomicBoolean stopped = new AtomicBoolean();

    /** What has ended, been sent and been refused. */
    private static final class Counts {
        final AtomicLong ended = new AtomicLong();
        final AtomicLong sent = new AtomicLong();
        final AtomicLong failed = new AtomicLong();
    }

    private OtelSpans(Tracer tracer, SdkTracerProvider provider, Counts counts) {
        this.tracer = tracer;
        this.provider = provider;
        this.counts = counts;
    }

    /**
     * In a thread of a group of its own, which the SDK's threads and those of the HTTP client are born into: one of them that
     * dies does not end the program, as one of its own threads that dies does (Fetcher.main), but ends the paths.
     */
    static void open(String service, boolean atExit) throws InterruptedException {
        // What the SDK would log quotes its exceptions. What matters is said by Sent, below.
        THEIRS.setLevel(Level.OFF);
        AtomicReference<OtelSpans> running = new AtomicReference<>();
        ThreadGroup group = new ThreadGroup("paths") {
            @Override
            public void uncaughtException(Thread thread, Throwable e) {
                OtelSpans now = running.get();
                if (now != null) now.stop(e);
            }
        };
        Thread setup = new Thread(group, () -> {
            try {
                running.set(setUp(group, service, atExit));
            } catch (Exception | LinkageError e) {
                Log.line("no paths: %s", Log.sort(e));
            }
        }, "paths-setup");
        setup.start();
        setup.join();
    }

    private static OtelSpans setUp(ThreadGroup group, String service, boolean atExit) {
        Counts counts = new Counts();
        Map<String, String> defaults = new HashMap<>(DEFAULTS);
        defaults.put("otel.service.name", service);
        OpenTelemetrySdk sdk = AutoConfiguredOpenTelemetrySdk.builder()
                .addPropertiesSupplier(() -> defaults)
                .addSpanExporterCustomizer((exporter, config) -> new Sent(exporter, counts))
                .addTracerProviderCustomizer((provider, config) -> provider.addSpanProcessor(new Ended(counts)))
                .disableShutdownHook() // it would wait for as long as an export may take
                .build()
                .getOpenTelemetrySdk();
        SdkTracerProvider provider = sdk.getSdkTracerProvider();
        if (atExit) Runtime.getRuntime().addShutdownHook(new Thread(group, () -> flush(provider), "paths-end"));
        OtelSpans recording = new OtelSpans(sdk.getTracer(service), provider, counts);
        Spans.recordWith(recording);
        Log.line("paths are on: spans go by OTLP to the endpoint that is set");
        return recording;
    }

    private static void flush(SdkTracerProvider provider) {
        provider.shutdown().join(FLUSH_MILLIS, TimeUnit.MILLISECONDS);
    }

    @Override
    void end() {
        try {
            if (!stopped.get()) flush(provider);
        } catch (Throwable e) {
            stop(e);
        }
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

    /**
     * What the receiver takes, counted, and said when it changes; and one export at a time. The Java client's time limit ends
     * with the head of an answer, so that an answer that stalls after it would never end, and every export after it would hold
     * a connection more. While one is under way the next is dropped. After a minute it is given up, so that a receiver that
     * starts again gets the paths again; no more than so many are ever left hanging.
     */
    private static final class Sent implements SpanExporter {
        private static final double GIVEN_UP_AFTER = 60; // seconds
        private static final int MOST_UNENDED = 8;

        private static final class Export {
            final int spans;
            final long began = System.nanoTime();
            boolean givenUp; // counted as lost already

            Export(int spans) {
                this.spans = spans;
            }
        }

        private final SpanExporter exporter;
        private final Counts counts;
        // guarded by this:
        private boolean taking = true;
        private Export waited; // the one under way; null: none
        private int unended; // those that have not ended, the given up among them

        Sent(SpanExporter exporter, Counts counts) {
            this.exporter = exporter;
            this.counts = counts;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            Export mine = new Export(spans.size());
            synchronized (this) {
                if (waited != null) {
                    if (System.nanoTime() - waited.began < Time.nanos(GIVEN_UP_AFTER) || unended >= MOST_UNENDED) {
                        count(mine.spans, false, null);
                        return CompletableResultCode.ofFailure();
                    }
                    waited.givenUp = true;
                    count(waited.spans, false, null);
                }
                waited = mine;
                unended++;
            }
            CompletableResultCode result = exporter.export(spans);
            result.whenComplete(() -> ended(mine, result));
            return result;
        }

        private synchronized void ended(Export export, CompletableResultCode result) {
            unended--;
            if (waited == export) waited = null;
            if (!export.givenUp) count(export.spans, result.isSuccess(), result.getFailureThrowable());
        }

        /** With the lock held. */
        private void count(int spans, boolean taken, Throwable why) {
            (taken ? counts.sent : counts.failed).addAndGet(spans);
            if (taken == taking) return;
            taking = taken;
            if (taken) Log.line("paths: the receiver takes the paths again");
            else Log.line("paths: the receiver does not take the paths, spans are lost meanwhile: %s", why == null ? "no end of its answer" : Log.sort(why));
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

    /**
     * With the memory full, too: the flags come first and take none, and nothing is waited for, as the thread that would send
     * what is queued may be the one that has died.
     */
    @Override
    void stop(Throwable why) {
        if (!stopped.compareAndSet(false, true)) return;
        Spans.recordWith(null);
        try {
            Log.line("paths are off: %s", Log.sort(why));
            provider.shutdown();
        } catch (Throwable ignored) {
            // the paths are off already, and there is nothing to do about a line or a shutdown that fails
        }
    }

    // Each method of the seam catches everything and takes nothing before it does: what goes wrong in here, a full memory
    // included, ends the paths and reaches nobody.

    @Override
    Spans.Span begin(String name, boolean client, Spans.Span parent, long nanos, List<Spans.Span> links) {
        return begin(name, client ? SpanKind.CLIENT : SpanKind.INTERNAL, parent, nanos, links);
    }

    @Override
    Spans.Span consume(String name) {
        return begin(name, SpanKind.CONSUMER, Spans.Span.NONE, System.nanoTime(), List.of());
    }

    private Spans.Span begin(String name, SpanKind kind, Spans.Span parent, long nanos, List<Spans.Span> links) {
        try {
            if (stopped.get()) return Spans.Span.NONE;
            io.opentelemetry.api.trace.SpanBuilder builder = tracer.spanBuilder(name).setSpanKind(kind);
            // One reading of the clock of the day for a path, at its root, and from there the clock that only goes on: two
            // readings at each time would put a child outside its parent, and an end before its beginning.
            long day, mark;
            if (parent instanceof Recorded) {
                Recorded above = (Recorded) parent;
                builder.setParent(Context.root().with(above.span));
                day = above.day;
                mark = above.mark;
            } else {
                builder.setNoParent();
                day = clock.now();
                mark = System.nanoTime();
            }
            builder.setStartTimestamp(day + (nanos - mark), TimeUnit.NANOSECONDS);
            // only those that are recorded: a link to a path that nobody keeps leads nowhere
            for (Spans.Span link : links) if (link.recorded()) builder.addLink(((Recorded) link).span.getSpanContext());
            io.opentelemetry.api.trace.Span started = builder.startSpan();
            return started.isRecording() ? new Recorded(started, day, mark) : Spans.Span.UNSAMPLED;
        } catch (Throwable e) {
            stop(e);
            return Spans.Span.NONE;
        }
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
        // of its path: nanoseconds since 1970 when System.nanoTime() said `mark`
        private final long day;
        private final long mark;

        Recorded(io.opentelemetry.api.trace.Span span, long day, long mark) {
            this.span = span;
            this.day = day;
            this.mark = mark;
        }

        private <T> Spans.Span put(Map<Spans.Key, AttributeKey<T>> keys, Spans.Key key, T value) {
            try {
                if (!stopped.get()) span.setAttribute(keys.get(key), value);
            } catch (Throwable e) {
                stop(e);
            }
            return this;
        }

        @Override
        Spans.Span set(Spans.Key key, String value) {
            return put(TEXTS, key, value);
        }

        @Override
        Spans.Span set(Spans.Key key, long value) {
            try {
                return put(NUMBERS, key, value); // boxed in here: a number takes memory, too
            } catch (Throwable e) {
                stop(e);
                return this;
            }
        }

        @Override
        Spans.Span set(Spans.Key key, double value) {
            try {
                return put(AMOUNTS, key, value);
            } catch (Throwable e) {
                stop(e);
                return this;
            }
        }

        @Override
        Spans.Span set(Spans.Key key, boolean value) {
            return put(FLAGS, key, value);
        }

        @Override
        Spans.Span set(Spans.Key key, long[] values) {
            try {
                return put(LISTS, key, Arrays.stream(values).boxed().collect(Collectors.toList()));
            } catch (Throwable e) {
                stop(e);
                return this;
            }
        }

        @Override
        Spans.Span failed(String type, Throwable why) {
            try {
                if (!stopped.get()) {
                    span.setAttribute(TEXTS.get(Spans.Key.ERROR_TYPE), type);
                    span.setStatus(StatusCode.ERROR, why == null ? "" : Log.sort(why));
                }
            } catch (Throwable e) {
                stop(e);
            }
            return this;
        }

        @Override
        boolean recorded() {
            try {
                return !stopped.get() && span.getSpanContext().isSampled();
            } catch (Throwable e) {
                stop(e);
                return false;
            }
        }

        @Override
        String ids() {
            try {
                SpanContext context = span.getSpanContext();
                return !stopped.get() && context.isSampled() ? " trace_id=" + context.getTraceId() + " span_id=" + context.getSpanId() : "";
            } catch (Throwable e) {
                stop(e);
                return "";
            }
        }

        @Override
        void end(long nanos) {
            try {
                if (!stopped.get()) span.end(day + (nanos - mark), TimeUnit.NANOSECONDS);
            } catch (Throwable e) {
                stop(e);
            }
        }
    }
}
