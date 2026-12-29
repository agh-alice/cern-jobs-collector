/**
 * With paths on: the death of a thread of OpenTelemetry's, or of its HTTP client's, does not end the program, as that of one of
 * the fetcher's own does (Fetcher.main). Ends with 0 if it has seen three of them and is still there.
 */
final class PathsThreads {
    public static void main(String[] args) throws Exception {
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> Runtime.getRuntime().halt(7));
        Spans.open(System.getenv());
        Spans.begin("look made up").end();
        Thread.sleep(2000); // the HTTP client's threads come with the first export
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (!thread.getName().matches("(BatchSpan|HttpClient|jdkhttp).*")) continue;
            // what the Java machine does when a thread dies of this
            thread.getUncaughtExceptionHandler().uncaughtException(thread, new Error("made up"));
            System.out.println("survived " + thread.getName());
        }
        System.exit(0);
    }
}
