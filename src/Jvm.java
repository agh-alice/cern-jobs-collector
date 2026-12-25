import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.Locale;

/** What the Java machine says about itself, in Prometheus's text format, for whichever program asks. */
final class Jvm {
    private Jvm() {
    }

    /** @param prefix of the program's metrics, such as job_details_ */
    static void write(StringBuilder s, String prefix) {
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long cleaning = ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionTime)
                .filter(millis -> millis > 0).sum(); // -1: it cannot say
        metric(s, prefix + "heap_used_bytes", "gauge", "Memory taken by objects, those no longer needed included", heap.getUsed());
        metric(s, prefix + "heap_max_bytes", "gauge", "The most the Java machine takes for objects", heap.getMax());
        metric(s, prefix + "gc_seconds_total", "counter", "Time spent cleaning memory", cleaning / 1000.0);
        metric(s, prefix + "start_timestamp_seconds", "gauge", "When the program started", ManagementFactory.getRuntimeMXBean().getStartTime() / 1000.0);
    }

    private static void metric(StringBuilder s, String name, String type, String help, double value) {
        s.append("# HELP ").append(name).append(' ').append(help).append(".\n# TYPE ").append(name).append(' ').append(type).append('\n');
        s.append(name).append(String.format(Locale.ROOT, value == Math.rint(value) ? " %.0f\n" : " %.3f\n", value));
    }
}
