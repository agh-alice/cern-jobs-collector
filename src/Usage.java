import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The course of a job's CPU, memory and disk, as its row of trace_usage has it (docs/decisions/0011). The job's agent at CERN
 * writes a line into the trace when it starts to watch the job, every 10 minutes, when the job changes its state and at its
 * end (JAliEn, JobAgent.sendProcessResources), and in a line [procfmt ] what the fields are:
 *
 * <pre>
 * FRUNTIME | RUNTIME | CPUUSAGE | MEMUSAGE | CPUTIME | RMEM | VMEM | NOCPUS | CPUFAMILY | CPUMHZ | RESOURCEUSAGE | RMEMMAX | VMEMMAX | DISK | DISKMAX
 * </pre>
 *
 * RUNTIME is not the time of a clock: it is the time since the job's start multiplied by the cores it was given (apmon's
 * MonitoredJob), and CPUUSAGE is CPUTIME in percent of it. So it is kept as core_seconds, and run_seconds, the time of the
 * clock, is told by when the line came and when the run started.
 *
 * Only the lines of the job's last run count. Any user of the Grid can write such a line, and a line can be cut off: only a
 * whole one with its 15 fields counts, and only where the seven we keep are plain numbers that the database takes. One space
 * divides two fields, so a field that CERN leaves empty keeps its place. No list and no value of a list is ever null.
 */
final class Usage {
    /** Told what becomes of the courses, for Metrics. */
    interface Counts {
        void courses(long rows, long lines);

        /** Traces written without their course, because the database would not take it. */
        void coursesRefused(long traces);
    }

    /**
     * A week at a line every 10 minutes is 1,008 lines; 65 were the most seen. Of a longer course, the last lines are kept:
     * the last one has what the job has used in all.
     */
    static final int MOST_LINES = 1100;

    private static final String WHOLE = "(\\d{1,9})"; // fits an integer
    private static final String DECIMAL = "(\\d{1,12}(?:\\.\\d{1,6})?)"; // neither too large nor too small for a real
    private static final String ANY = " [^ \\n]*";
    /** The groups: when, then RUNTIME, CPUUSAGE, MEMUSAGE, CPUTIME, RMEM, VMEM, DISK. As in Rows: only \n ends a line. */
    private static final Pattern LINE = Pattern.compile("(?md)^[ \\t]*(\\d{1,12}) \\[proc[ \\t]*\\]: (?:\\d{1,9}:\\d\\d:\\d\\d)? "
            + WHOLE + " " + DECIMAL + " " + DECIMAL + " " + DECIMAL + " " + DECIMAL + " " + DECIMAL
            + ANY + ANY + ANY + ANY + ANY + ANY // NOCPUS, CPUFAMILY, CPUMHZ, RESOURCEUSAGE, RMEMMAX, VMEMMAX
            + " " + WHOLE + " \\d{1,9}[ \\t\\r]*$");
    /**
     * For each column of trace_usage after job_id and run_seconds the group of LINE: core_seconds, cpu_percent, cpu_seconds,
     * memory_percent, rss_mb, virtual_mb, disk_mb. The first and the last are whole numbers.
     */
    private static final int[] GROUP = {2, 3, 5, 4, 6, 7, 8};
    static final int COLUMNS = 1 + GROUP.length;

    // Of the next two, only the central services' [state ] lines: a user's program writes [trace ] lines.
    /**
     * A job is given to a computing element before each of its runs, also where it is put back to wait without a line that
     * says it was resubmitted.
     */
    private static final Pattern ASSIGNED = Pattern.compile("(?md)^[ \\t]*(\\d{1,12}) \\[state[ \\t]*\\]: "
            + "Job (?:ASSIGNED to: |state transition (?:from [A-Z_0-9]{1,30} )?to ASSIGNED\\b)");
    private static final Pattern STARTED = Pattern.compile("(?md)^[ \\t]*(\\d{1,12}) \\[state[ \\t]*\\]: "
            + "Job state transition (?:from [A-Z_0-9]{1,30} )?to STARTED\\b");

    private static final class Line {
        static final Comparator<Line> IN_TIME = Comparator.<Line>comparingLong(line -> line.at).thenComparingInt(Line::coreSeconds);
        final long at; // when the central services got it, in seconds
        final Number[] values = new Number[GROUP.length];

        Line(long at, Matcher m) {
            this.at = at;
            for (int column = 0; column < GROUP.length; column++) {
                String text = m.group(GROUP[column]);
                if (column == 0 || column == GROUP.length - 1) values[column] = Integer.valueOf(text);
                else values[column] = Float.valueOf(text);
            }
        }

        int coreSeconds() {
            return values[0].intValue();
        }
    }

    /** Of a trace without a line of its last run: a row all the same, with empty lists. */
    static final Usage NONE = new Usage(List.of(), 0);

    final int lines;
    /** A PostgreSQL array as text for each column of trace_usage after job_id, in their order, each with `lines` values. */
    final String[] lists = new String[COLUMNS];

    private Usage(List<Line> course, long started) {
        lines = course.size();
        // never negative: the first line can come before the change to STARTED is noted
        lists[0] = array(course.stream().map(line -> Math.min(Integer.MAX_VALUE, Math.max(0, line.at - started))));
        for (int column = 0; column < GROUP.length; column++) {
            int c = column;
            lists[c + 1] = array(course.stream().map(line -> line.values[c]));
        }
    }

    private static String array(Stream<?> values) {
        return values.map(String::valueOf).collect(Collectors.joining(",", "{", "}"));
    }

    /** @return the course of the job's last run; NONE where the text has no line of it */
    static Usage of(String text) {
        long begins = Math.max(Rows.lastResubmission(text), latest(ASSIGNED, text));
        long notYet = System.currentTimeMillis() / 1000 + 3600; // a line from the future is nobody's, as for the image's parser
        PriorityQueue<Line> newest = new PriorityQueue<>(Line.IN_TIME);
        for (Matcher m = LINE.matcher(text); m.find();) {
            long at = Long.parseLong(m.group(1));
            if (at < begins || at > notYet) continue;
            newest.add(new Line(at, m));
            if (newest.size() > MOST_LINES) newest.poll(); // the oldest
        }
        if (newest.isEmpty()) return NONE;
        List<Line> course = new ArrayList<>(newest);
        course.sort(Line.IN_TIME);
        // Where nothing says that a job has run again, its core seconds do: they begin anew.
        int first = 0;
        for (int i = 1; i < course.size(); i++) if (course.get(i).coreSeconds() < course.get(i - 1).coreSeconds()) first = i;
        // The run's change to STARTED: after what an earlier run has left, and no later than the last line. Without one, the
        // run's first line stands for it.
        long after = first == 0 ? begins : course.get(first - 1).at + 1;
        long started = course.get(first).at;
        boolean noted = false;
        for (Matcher m = STARTED.matcher(text); m.find();) {
            long at = Long.parseLong(m.group(1));
            if (at < after || at > course.get(course.size() - 1).at || noted && at <= started) continue;
            started = at;
            noted = true;
        }
        return new Usage(course.subList(first, course.size()), started);
    }

    /** The latest of the times that the pattern's first group finds; 0 where it finds none. */
    static long latest(Pattern pattern, String text) {
        long latest = 0;
        for (Matcher m = pattern.matcher(text); m.find();) latest = Math.max(latest, Long.parseLong(m.group(1)));
        return latest;
    }
}
