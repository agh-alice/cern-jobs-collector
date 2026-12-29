import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * What MonALISA's client does to the program around the paths, without starting it: it reads its settings file into Java's
 * logging, at first use and again whenever the file changes, and it installs a security manager with the image's policy. Then
 * one span goes out. Nothing is subscribed, and nothing is reached: the endpoint of the paths and the settings file are the
 * test's.
 */
public final class CollectorLogging {
    public static void main(String[] args) throws Exception {
        new MonalisaSource(new JobsCollector.Settings(System.getenv())); // writes the file, and names it and the logging class
        Logger.getLogger("").setLevel(Level.WARNING); // the first use of the logging, as in JobsCollector
        Spans.open(System.getenv(), "jobs-collector", false);
        new lia.Monitor.monitor.LoggerConfigClass(); // reads the file anew
        System.setSecurityManager(new SecurityManager()); // as the library's JiniClient does when it has none
        Log.line("the settings were read again");
        Spans.begin("made up").end();
        for (long until = System.nanoTime() + 60_000_000_000L; Spans.counts()[1] + Spans.counts()[2] == 0 && System.nanoTime() < until;) Thread.sleep(100);
        Thread.sleep(500); // what the library's own logging would say comes with that
        Log.line("sent %d, failed %d", Spans.counts()[1], Spans.counts()[2]);
    }
}
