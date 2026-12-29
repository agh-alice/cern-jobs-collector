import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Paths kept in the program itself, for a test to look at: Spans takes any recorder. As OpenTelemetry's, a span that has ended
 * takes nothing more.
 */
final class Recording extends Spans.Recorder {
    static final class Kept extends Spans.Span {
        final int number;
        final String name;
        final Kept parent; // null: the first of a path
        final List<Spans.Span> links;
        final long start; // System.nanoTime()
        final Map<Spans.Key, Object> said = new EnumMap<>(Spans.Key.class);
        volatile String error; // null: none
        volatile long end; // 0: not ended

        private Kept(int number, String name, Kept parent, List<Spans.Span> links, long start) {
            this.number = number;
            this.name = name;
            this.parent = parent;
            this.links = List.copyOf(links);
            this.start = start;
        }

        private synchronized Spans.Span put(Spans.Key key, Object value) {
            if (end == 0) said.put(key, value);
            return this;
        }

        @Override
        Spans.Span set(Spans.Key key, String value) {
            return put(key, value);
        }

        @Override
        Spans.Span set(Spans.Key key, long value) {
            return put(key, value);
        }

        @Override
        Spans.Span set(Spans.Key key, double value) {
            return put(key, value);
        }

        @Override
        Spans.Span set(Spans.Key key, boolean value) {
            return put(key, value);
        }

        @Override
        Spans.Span set(Spans.Key key, long[] values) {
            return put(key, values);
        }

        @Override
        synchronized Spans.Span failed(String type, Throwable why) {
            if (end == 0) error = type;
            return this;
        }

        @Override
        boolean recorded() {
            return true;
        }

        @Override
        String ids() {
            return " path=" + (parent == null ? number : parent.number);
        }

        @Override
        synchronized void end(long nanos) {
            if (end == 0) end = nanos;
        }

        @Override
        public String toString() {
            return name + " " + number + (error == null ? "" : " " + error);
        }
    }

    final List<Kept> spans = Collections.synchronizedList(new ArrayList<>());
    private int number;

    /** Turns paths on, recorded here. */
    static Recording start() {
        Recording recording = new Recording();
        Spans.recordWith(recording);
        return recording;
    }

    @Override
    synchronized Spans.Span begin(String name, boolean client, Spans.Span parent, long nanos, List<Spans.Span> links) {
        Kept kept = new Kept(++number, name, parent instanceof Kept ? (Kept) parent : null, links, nanos);
        spans.add(kept);
        return kept;
    }

    List<Kept> named(String name) {
        synchronized (spans) {
            return spans.stream().filter(span -> span.name.equals(name)).collect(Collectors.toList());
        }
    }

    List<Kept> below(Spans.Span parent) {
        synchronized (spans) {
            return spans.stream().filter(span -> span.parent == parent).collect(Collectors.toList());
        }
    }

    @Override
    long[] counts() {
        return null;
    }

    @Override
    void stop(Throwable why) {
        throw new AssertionError("paths are stopped", why);
    }
}
