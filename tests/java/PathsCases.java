import java.util.Arrays;

/**
 * Cases of the paths that a run of the fetcher does not make for certain. test_paths.py runs each method by its name, in a
 * program of its own; that ends as Fetcher.main does when a thread dies, with 7.
 */
final class PathsCases {
    public static void main(String[] args) throws Exception {
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            e.printStackTrace();
            Runtime.getRuntime().halt(7);
        });
        PathsCases.class.getDeclaredMethod(args[0], String[].class).invoke(null, (Object) Arrays.copyOfRange(args, 1, args.length));
        System.exit(0);
    }

    private static void check(boolean ok, String what, Object... values) {
        if (!ok) throw new AssertionError(what + " " + Arrays.toString(values));
    }

    /** A memory that is full while a span is filled turns paths off, and the program goes on. With 64 MB of heap. */
    static void aMemoryThatIsFullInThePaths(String[] args) {
        Spans.open(System.getenv());
        check(Spans.counts() != null, "paths are on");
        long[] many = new long[3_000_000]; // 24 MB; boxed, 48 MB more and the list
        Arrays.setAll(many, i -> 1000 + i); // small numbers are boxed once for all
        Spans.Span path = Spans.begin("question made up");
        path.set(Spans.Key.JOB_IDS, many);
        path.end();
        check(Spans.counts() == null, "paths are off");
        check(!Spans.begin("look made up").recorded(), "nothing is recorded any more");
    }
}
