import lia.Monitor.monitor.monPredicate;
import lia.web.utils.Formatare;

import java.util.Arrays;

/** What the library makes of the subscription that MonalisaSource puts into its settings. Nothing is subscribed. */
public final class CollectorSubscription {
    public static void main(String[] args) {
        monPredicate p = Formatare.toPred(MonalisaSource.subscription(Integer.parseInt(args[0])));
        System.out.println(p.Farm + " " + p.Cluster + " " + p.Node + " " + p.tmin + " " + p.tmax + " " + Arrays.toString(p.parameters) + " " + Arrays.toString(p.constraints));
    }
}
