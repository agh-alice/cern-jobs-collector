import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The run time, the CPU time and CERN's efficiency of a job's last run, from the lines that its agent writes into the trace
 * (Usage says what is in them). By the rules of the image's parser, Trace, so that a row is the same whichever reads it, but
 * for three of its faults, each of which makes the numbers of the trace too small (docs/decisions/0016):
 *
 * <ul>
 * <li>it takes no line of seven days of core time and more, which 64 cores have after 2 hours and 38 minutes, and no such CPU
 * time;
 * <li>at a resubmission it sets everything back but the CPU time it has seen last, and takes that off the new run's;
 * <li>of several lines with the same core time it takes the first, where the last has the CPU time up to the end.
 * </ul>
 */
final class Spent {
    /** The parser's own pattern. */
    private static final Pattern LINE = Pattern
            .compile("\\[proc.\\s*\\]:\\s+\\d+:\\d+:\\d+\\s+(\\d+)\\s+([\\d.]+)\\s+[\\d.]+\\s+([\\d.]+)\\s+([\\d.]+)\\s+([\\d.]+)\\s+.*");
    /** Any user of the Grid can write such a line: nothing above this is a time. 256 cores for 45 days are less. */
    private static final int MOST = 1_000_000_000;
    /** Seconds by which a job's CPU time can fall within one run: below that, its processes have been counted anew. */
    private static final int FALLS = 60;

    /** In seconds, multiplied by the cores; -1 where no line says it, as for the parser. */
    final int wall;
    /** In seconds; -1 for none. */
    final float cpu;
    /** CERN's own, in percent; -1 for none. */
    final float efficiency;

    private Spent(int wall, float cpu, float efficiency) {
        this.wall = wall;
        this.cpu = cpu;
        this.efficiency = efficiency;
    }

    /** @param sorted the lines of the trace as Trace.getSortedTrace gives them: each with its time and a blank in front */
    static Spent of(List<String> sorted) {
        int wall = -1;
        float cpu = -1, efficiency = -1, before = 0;
        for (String whole : sorted) {
            String line = whole.substring(whole.indexOf(' ') + 1);
            if (line.contains("The job has been resubmited") || line.contains("Job resubmitted (back to WAITING)")) {
                wall = -1;
                cpu = efficiency = -1;
                before = 0;
                continue;
            }
            if (!line.startsWith("[proc")) continue;
            Matcher m = LINE.matcher(line);
            if (!m.matches()) continue;
            try {
                int at = Integer.parseInt(m.group(1));
                if (at <= 0 || at >= MOST || at < wall) continue;
                float percent, now;
                if (at > wall) {
                    wall = at;
                    efficiency = percent = Float.parseFloat(m.group(2));
                    if (cpu < 0) cpu = 0;
                    now = Float.parseFloat(m.group(3));
                } else { // the same core time once more: only for what it adds
                    percent = Float.parseFloat(m.group(2));
                    now = Float.parseFloat(m.group(3));
                    if (!Float.isFinite(percent) || now >= MOST || now <= before) continue;
                    efficiency = percent;
                }
                if (now > 0 && now < MOST) {
                    cpu += now >= before - FALLS ? Math.max(now - before, 0) : now;
                    before = now;
                }
            } catch (NumberFormatException e) {
                // no such line, as for the parser
            }
        }
        return new Spent(wall, cpu, efficiency);
    }

    /** As the parser writes it: the CPU time in percent of the core time; null for none. */
    String share() {
        return cpu >= 0 && wall > 0 ? lazyj.Format.point(cpu * 100d / wall) + "%" : null;
    }
}
