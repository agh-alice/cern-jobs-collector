import lia.Monitor.JiniClient.Store.Main;
import lia.Monitor.monitor.DataReceiver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/**
 * The only class that reaches CERN: MonALISA's client library, subscribed to the changes of status that CERN's central
 * service reports (JAliEn's TaskQueueUtils.sendJobStatusToML). No test starts it.
 *
 * The library reads its settings from a file named by the property `lia.Monitor.ConfigURL`, at the first use of any of its
 * classes. So this object is made before anything else touches the library, writes the file once and leaves it alone:
 * the library watches it, and when it changes it drops every subscription that is not listed in it. So ours is listed
 * there, and only there; `registerPredicate` would not survive that.
 */
final class MonalisaSource implements Source {
    static final String CLUSTER = "TaskQueue_Jobs_ALICE";

    private volatile Main client;

    /**
     * Farm, cluster, node, from, to, values: as the library's Formatare.toPred reads it. A negative time: the history
     * first, then what happens from now on. The library sends it again to every proxy it connects to.
     */
    static String subscription(int history) {
        return "*/" + CLUSTER + "/*/" + (history > 0 ? -1000L * history : -1) + "/-1/jobID|statusID";
    }

    MonalisaSource(JobsCollector.Settings settings) throws IOException {
        Path file = settings.stateDir.resolve("App.properties");
        Files.write(file, List.of(
                "lia.Monitor.LUSs = " + settings.lookup,
                "lia.Monitor.group = " + settings.group,
                "lia.Monitor.JiniClient.Store.predicates=" + subscription(settings.history),
                "handlers= java.util.logging.ConsoleHandler",
                ".level = WARNING",
                "java.util.logging.ConsoleHandler.level = WARNING",
                "java.util.logging.ConsoleHandler.formatter = java.util.logging.SimpleFormatter",
                // Or the library puts "now" for every time that is more than a minute ahead or more than a day old.
                "lia.Monitor.JStore.correctTimestamps=false",
                "lia.Monitor.JStore.storeLocalTime=false",
                // Or it subscribes a filter of its own, MFilter2. A lone comma, because the library splits at commas: an empty
                // value would be one filter with an empty name.
                "lia.Monitor.JiniClient.Store.filters=,",
                // nothing is stored but what we store
                "lia.Monitor.memory_store_only=true",
                "lia.Monitor.JStore.disable_internal_results_logger=true"), StandardCharsets.UTF_8);
        System.setProperty("lia.Monitor.ConfigURL", file.toAbsolutePath().toUri().toString());
        // What the command line may leave out. The library may write beside its user's home: the only place is STATE_DIR.
        System.setProperty("user.home", settings.stateDir.toAbsolutePath().toString());
        if (System.getProperty("java.security.policy") == null && Files.exists(Paths.get("conf/policy.all"))) {
            System.setProperty("java.security.policy", "conf/policy.all"); // the image's, as in its own command line
        }
        if (System.getProperty("java.util.logging.config.class") == null) {
            System.setProperty("java.util.logging.config.class", "lia.Monitor.monitor.LoggerConfigClass");
        }
    }

    @Override
    public void start(DataReceiver receiver) {
        Main main = new Main(); // reads the subscription from the settings
        main.addDataReceiver(receiver);
        client = main;
        Log.line("listening to %s", CLUSTER);
    }

    /** The library then keeps away from the proxy it had for 5 minutes, and subscribes again with another one. */
    @Override
    public void otherProxy() {
        Main main = client;
        if (main != null) main.closeProxyConnection();
    }
}
