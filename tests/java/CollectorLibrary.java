import lia.Monitor.DataCache.DataSelect;
import lia.Monitor.JiniClient.Store.Main;
import lia.Monitor.monitor.AppConfig;
import lia.Monitor.monitor.Result;
import lia.Monitor.monitor.monPredicate;
import lia.web.utils.Formatare;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * What CERN's library makes of the settings that MonalisaSource writes, without a connection: its own processResult on a
 * Main whose constructor never ran, its own reading of the filters and of the subscriptions, which of those a result
 * of a user would pass, and how many values it would keep in memory. Nothing is started. args: a directory for the settings, then settings as NAME=value.
 */
public final class CollectorLibrary {
    public static void main(String[] args) throws Exception {
        Map<String, String> env = new HashMap<>(Map.of("POSTGRES_HOST", "x", "POSTGRES_PORT", "1", "POSTGRES_DB", "x", "POSTGRES_USER", "x",
                "POSTGRES_PASSWORD", "x", "STATE_DIR", args[0], "MONALISA_LOOKUP", "127.0.0.1"));
        for (String setting : Arrays.copyOfRange(args, 1, args.length)) env.put(setting.split("=", 2)[0], setting.split("=", 2)[1]);
        new MonalisaSource(new JobsCollector.Settings(env));
        Class<?> unsafe = Class.forName("sun.misc.Unsafe");
        Field one = unsafe.getDeclaredField("theUnsafe");
        one.setAccessible(true);
        Main main = (Main) unsafe.getMethod("allocateInstance", Class.class).invoke(one.get(null), Main.class);
        for (long off : new long[] {-2 * 86_400_000L, 120_000L}) {
            long then = System.currentTimeMillis() + off;
            Result r = new Result();
            r.time = then;
            try {
                main.processResult(r);
            } catch (RuntimeException e) {
                // it goes on to stores that were never made
            }
            System.out.println("time kept: " + (r.time == then));
        }
        String[] filters = AppConfig.getVectorProperty("lia.Monitor.JiniClient.Store.filters", "MFilter2");
        System.out.println("filters: " + (filters == null ? 0 : filters.length) + " " + Arrays.toString(filters));
        for (String text : AppConfig.getVectorProperty("lia.Monitor.JiniClient.Store.predicates")) {
            monPredicate p = Formatare.toPred(text);
            System.out.println("predicate: " + p.Cluster + " " + p.Node + " " + p.tmin + " " + p.tmax + " " + String.join(",", p.parameters));
            for (String node : new String[] {"somebody", "_TOTALS_"}) {
                if (DataSelect.matchResult(ofUsers(node), p) != null) System.out.println("passes: " + p.Cluster + " " + node);
            }
        }
        // the limit that its store in memory goes by, which it works out from the heap if no setting says one
        Class<?> store = Class.forName("lia.Monitor.Store.Fast.TempMemWriter3");
        store.getMethod("reloadConf").invoke(null);
        Field limit = store.getDeclaredField("iHardLimit");
        limit.setAccessible(true);
        System.out.println("values in memory: " + limit.getInt(null));
        System.exit(0);
    }

    /** As MonALISA has the jobs of one user, or of all. */
    private static Result ofUsers(String node) {
        Result r = new Result();
        r.FarmName = "CERN";
        r.ClusterName = "ALICE_Users_Jobs_Summary";
        r.NodeName = node;
        r.param_name = new String[] {"RUNNING_jobs"};
        r.param = new double[] {1};
        return r;
    }
}
