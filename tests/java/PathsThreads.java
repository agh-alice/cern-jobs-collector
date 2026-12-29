import java.util.LinkedHashMap;
import java.util.Map;

/**
 * With paths on: the death of a thread of OpenTelemetry's, or of its HTTP client's, does not end the program, as that of one of
 * the fetcher's own does (Fetcher.main), and it turns paths off: nobody is there to send what would be recorded. Ends with 0 if
 * it has seen three of them and is still there, and 8 if it records after that.
 */
final class PathsThreads {
    public static void main(String[] args) throws Exception {
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> Runtime.getRuntime().halt(7));
        Spans.open(System.getenv());
        Spans.begin("look made up").end();
        Thread.sleep(2000); // the HTTP client's threads come with the first export
        // the handlers first: the threads end once paths are off, and one that has ended has none
        Map<Thread, Thread.UncaughtExceptionHandler> theirs = new LinkedHashMap<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().matches("(BatchSpan|HttpClient|jdkhttp).*")) theirs.put(thread, thread.getUncaughtExceptionHandler());
        }
        theirs.forEach((thread, handler) -> {
            handler.uncaughtException(thread, new Error("made up")); // what the Java machine does when a thread dies of this
            System.out.println("survived " + thread.getName());
        });
        System.exit(Spans.counts() != null || Spans.begin("look made up").recorded() ? 8 : 0);
    }
}
