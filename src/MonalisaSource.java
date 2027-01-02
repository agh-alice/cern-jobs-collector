import lia.Monitor.JiniClient.Store.Main;
import lia.Monitor.monitor.DataReceiver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * The only class that reaches CERN: MonALISA's client library, subscribed to the changes of status that CERN's central
 * service reports (JAliEn's TaskQueueUtils.sendJobStatusToML), and to its summaries of how many jobs there are by site.
 * No test starts it.
 *
 * The library reads its settings from a file named by the property `lia.Monitor.ConfigURL`, at the first use of any of its
 * classes. So this object is made before anything else touches the library, writes the file once and leaves it alone:
 * the library watches it, and when it changes it drops every subscription that is not listed in it. So ours are listed
 * there, and only there; `registerPredicate` would not survive that.
 */
final class MonalisaSource implements Source {
    static final String CLUSTER = "TaskQueue_Jobs_ALICE";

    private final boolean counts;
    private volatile Main client;

    /**
     * Farm, cluster, node, from, to, values: as the library's Formatare.toPred reads it. A negative time: the history
     * first, then what happens from now on. The library sends it again to every proxy it connects to.
     */
    static String subscription(int history) {
        return "*/" + CLUSTER + "/*/" + from(history) + "/-1/jobID|statusID";
    }

    /**
     * The counts of jobs. Of the sites in parts, because CERN gives each predicate 10,000 values of the past at most. Of
     * all jobs: the node _TOTALS_ of the users' cluster, named here, so that nothing about a user is ever sent to us; its
     * other nodes are users, by name. Every value it has, so that a new state is heard of.
     */
    static List<String> countSubscriptions(int history) {
        String times = "/" + from(history) + "/-1/";
        List<String> predicates = new ArrayList<>();
        for (List<String> names : JobCounts.OF_SITES) predicates.add("*/" + JobCounts.SITES + "/*" + times + String.join("|", names));
        predicates.add("*/" + JobCounts.USERS + "/" + JobCounts.TOTALS + times + "*");
        return predicates;
    }

    private static long from(int history) {
        return history > 0 ? -1000L * history : -1;
    }

    MonalisaSource(JobsCollector.Settings settings) throws IOException {
        List<String> predicates = new ArrayList<>(List.of(subscription(settings.history)));
        if (settings.counts) predicates.addAll(countSubscriptions(settings.countsHistory));
        counts = settings.counts;
        Path file = settings.stateDir.resolve("App.properties");
        Files.write(file, List.of(
                "lia.Monitor.LUSs = " + settings.lookup,
                "lia.Monitor.group = " + settings.group,
                // separated by commas, at which the library splits; the names in one by |
                "lia.Monitor.JiniClient.Store.predicates=" + String.join(",", predicates),
                "handlers= java.util.logging.ConsoleHandler",
                ".level = WARNING",
                "java.util.logging.ConsoleHandler.level = WARNING",
                "java.util.logging.ConsoleHandler.formatter = java.util.logging.SimpleFormatter",
                // Here, and not only when the paths are set up: the library reads this file into the logging whenever it sees
                // a change, and that forgets every level set since. What OpenTelemetry would log quotes its exceptions.
                "io.opentelemetry.level = OFF",
                // Or the library puts "now" for every time that is more than a minute ahead or more than a day old.
                "lia.Monitor.JStore.correctTimestamps=false",
                "lia.Monitor.JStore.storeLocalTime=false",
                // Or it subscribes a filter of its own, MFilter2. A lone comma, because the library splits at commas: an empty
                // value would be one filter with an empty name.
                "lia.Monitor.JiniClient.Store.filters=,",
                // no public time servers: the machine keeps its own clock
                "lia.util.ntp.enabled=false",
                // nothing is stored but what we store
                "lia.Monitor.memory_store_only=true",
                // It keeps every value it hears, for charts that nobody draws here: without a limit until five sixths of the heap
                // are full, where the changes wait while the database is away. In thousands of values, some 200 bytes each.
                "lia.Monitor.Store.MemoryBufferSize=64",
                "lia.Monitor.JStore.disable_internal_results_logger=true"), StandardCharsets.UTF_8);
        System.setProperty("lia.Monitor.ConfigURL", file.toAbsolutePath().toUri().toString());
        // Before the library's first answer: its classes come from the image, never from the address that the answer names.
        System.setProperty("java.rmi.server.RMIClassLoaderSpi", LocalClasses.class.getName());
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
        Main main = new Main(); // reads the subscriptions from the settings
        main.addDataReceiver(receiver);
        client = main;
        Log.line("listening to %s%s", CLUSTER, counts ? ", " + JobCounts.SITES + " and " + JobCounts.USERS + " (" + JobCounts.TOTALS + " only)" : "");
    }

    /** The library then keeps away from the proxy it had for 5 minutes, and subscribes again with another one. */
    @Override
    public void otherProxy() {
        Main main = client;
        if (main != null) main.closeProxyConnection();
    }
}
