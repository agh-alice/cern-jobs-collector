import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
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
 * The agent measures every 30 s, so a line's memory and disk miss the peaks between two lines. RMEMMAX, VMEMMAX and DISKMAX
 * have them, the greatest so far: rss_max_mb, virtual_max_mb and disk_max_mb keep those.
 *
 * Only the lines of the job's last run count. Any user of the Grid can write such a line, and a line can be cut off: only a
 * whole one with its 15 fields counts, and only where the seven of each line are plain numbers that the database takes. Where
 * one of the three greatest is not such a number, the line counts all the same, and the greater of the value before it and
 * the line's own stands for it. One space divides two fields, so a field that CERN leaves empty keeps its place. No list that
 * is written here and no value of a list is ever null.
 *
 * Where these lists are written, trace_text leaves out the lines that they and the first of them give back (given, TraceText):
 * one rule says which lines the two tables take.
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
    /** Seconds by which the clocks of CERN's central servers can differ: two lines that close can come the wrong way round. */
    private static final long CLOCKS = 10;
    /** A run's first line can come this long before the change to STARTED is noted; a line from before that is of an earlier run. */
    private static final long BEFORE_STARTED = 60;

    private static final String WHOLE = "(\\d{1,9})"; // fits an integer
    private static final String DECIMAL = "(\\d{1,12}(?:\\.\\d{1,6})?)"; // neither too large nor too small for a real
    private static final Pattern A_WHOLE = Pattern.compile(WHOLE);
    private static final Pattern A_DECIMAL = Pattern.compile(DECIMAL);
    /**
     * A field that may hold any text, and blanks around a line: bounded, as a line is kept whole for trace_text (given), and
     * CERN writes some 10 characters.
     */
    private static final String TEXT = "([^ \\n]{0,64})";
    /**
     * The groups: when, then FRUNTIME, RUNTIME, CPUUSAGE, MEMUSAGE, CPUTIME, RMEM, VMEM, then NOCPUS, CPUFAMILY and CPUMHZ as
     * one, then RESOURCEUSAGE, RMEMMAX, VMEMMAX, DISK, DISKMAX. As in Rows: only \n ends a line.
     */
    private static final Pattern LINE = Pattern.compile("(?md)^[ \\t]{0,64}(\\d{1,12}) \\[proc[ \\t]{0,64}\\]: " + TEXT + " "
            + WHOLE + " " + DECIMAL + " " + DECIMAL + " " + DECIMAL + " " + DECIMAL + " " + DECIMAL
            + "((?: [^ \\n]{0,64}){3}) " + TEXT // NOCPUS, CPUFAMILY, CPUMHZ, which a run has one of; RESOURCEUSAGE
            + " " + TEXT + " " + TEXT // RMEMMAX, VMEMMAX
            + " " + WHOLE + " ([^ \\n]{1,64})[ \\t\\r]{0,64}$"); // DISK, DISKMAX
    /**
     * For each column of trace_usage after job_id and run_seconds the group of LINE: core_seconds, cpu_percent, cpu_seconds,
     * memory_percent, rss_mb, virtual_mb, disk_mb. The first and the last are whole numbers.
     */
    private static final int[] GROUP = {3, 4, 6, 5, 7, 8, 13};
    /** Then rss_max_mb, virtual_max_mb and disk_max_mb: the groups with the greatest so far of the last three of those. */
    private static final int[] GREATEST = {11, 12, 14};
    private static final int FRUNTIME = 2;
    private static final int CPUTIME = 6;
    private static final int MACHINE = 9;
    private static final int RESOURCEUSAGE = 10;
    private static final int OF = GROUP.length - GREATEST.length; // the first column that one of them is the greatest of
    static final int COLUMNS = 1 + GROUP.length + GREATEST.length;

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
        final String text; // the line, as it stands in the trace
        final String clock; // FRUNTIME
        final double cpuSeconds; // CPUTIME as the line says it
        final String machine; // NOCPUS, CPUFAMILY and CPUMHZ
        final String cost; // RESOURCEUSAGE
        final Number[] values = new Number[GROUP.length];
        final Number[] greatest = new Number[GREATEST.length]; // as the line says it; null where that is no number

        Line(long at, Matcher m) {
            this.at = at;
            text = m.group();
            clock = m.group(FRUNTIME);
            cpuSeconds = Double.parseDouble(m.group(CPUTIME));
            machine = m.group(MACHINE);
            cost = m.group(RESOURCEUSAGE);
            for (int column = 0; column < GROUP.length; column++) values[column] = number(column, m.group(GROUP[column]));
            for (int i = 0; i < GREATEST.length; i++) {
                String text = m.group(GREATEST[i]).strip(); // the last of them can end in \r
                if ((whole(OF + i) ? A_WHOLE : A_DECIMAL).matcher(text).matches()) greatest[i] = number(OF + i, text);
            }
        }

        private static boolean whole(int column) {
            return column == 0 || column == GROUP.length - 1;
        }

        private static Number number(int column, String text) {
            if (whole(column)) return Integer.valueOf(text);
            return Float.valueOf(text);
        }

        int coreSeconds() {
            return values[0].intValue();
        }

        /**
         * Whether the lists give this line back, with the run's first line: its greatest so far are numbers, its machine is that
         * line's, it is no earlier than the start, so that run_seconds still has its time, and the two fields that no list has
         * say what CERN's agent makes them of: FRUNTIME the RUNTIME as hours, RESOURCEUSAGE the CPU time by the processor's
         * speed (JobAgent.checkProcessResources).
         */
        boolean givenBack(Line first, long started) {
            return at >= started && machine.equals(first.machine) && Arrays.stream(greatest).allMatch(Objects::nonNull)
                    && clock.equals(hours(coreSeconds())) && costAsMade();
        }

        private boolean costAsMade() {
            String speed = machine.substring(machine.lastIndexOf(' ') + 1);
            if (!A_DECIMAL.matcher(speed).matches() || !A_DECIMAL.matcher(cost).matches()) return false;
            return Math.abs(cpuSeconds * Double.parseDouble(speed) / 1000 - Double.parseDouble(cost)) <= 0.02 + 1e-9;
        }

        private static String hours(int seconds) {
            return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds % 3600 / 60, seconds % 60);
        }
    }

    /** Of a trace without a line of its last run: a row all the same, with empty lists. */
    static final Usage NONE = new Usage(List.of(), 0);

    final int lines;
    /** The lines of the run that trace_text leaves out, each as it stands in the trace: never the first one. */
    final List<String> given;
    /** A PostgreSQL array as text for each column of trace_usage after job_id, in their order, each with `lines` values. */
    final String[] lists = new String[COLUMNS];

    /** The same lists without the lines: an answer that waits for the database holds no text of the trace. */
    private Usage(Usage of) {
        lines = of.lines;
        given = List.of();
        System.arraycopy(of.lists, 0, lists, 0, lists.length);
    }

    Usage withoutText() {
        return new Usage(this);
    }

    private Usage(List<Line> course, long started) {
        lines = course.size();
        given = course.stream().skip(1).filter(line -> line.givenBack(course.get(0), started)).map(line -> line.text).collect(Collectors.toList());
        // never negative: the first line can come before the change to STARTED is noted
        lists[0] = array(course.stream().map(line -> Math.min(Integer.MAX_VALUE, Math.max(0, line.at - started))));
        for (int column = 0; column < GROUP.length; column++) {
            int c = column;
            lists[c + 1] = array(course.stream().map(line -> line.values[c]));
        }
        for (int i = 0; i < GREATEST.length; i++) lists[1 + GROUP.length + i] = array(greatest(course, i).stream());
    }

    /** For each line: what it says is the greatest so far, and else the greater of the one before and the line's own. */
    private static List<Number> greatest(List<Line> course, int i) {
        List<Number> greatest = new ArrayList<>(course.size());
        Number before = null;
        for (Line line : course) {
            Number own = line.values[OF + i];
            if (line.greatest[i] != null) before = line.greatest[i];
            else if (before == null || own.doubleValue() > before.doubleValue()) before = own;
            greatest.add(before);
        }
        return greatest;
    }

    private static String array(Stream<?> values) {
        return values.map(String::valueOf).collect(Collectors.joining(",", "{", "}"));
    }

    /** @return the course of the job's last run; NONE where the text has no line of it */
    static Usage of(String text) {
        long begins = Math.max(Rows.lastResubmission(text), latest(ASSIGNED, text));
        long notYet = notYet();
        PriorityQueue<Line> newest = new PriorityQueue<>(Line.IN_TIME);
        for (Matcher m = LINE.matcher(text); m.find();) {
            long at = Long.parseLong(m.group(1));
            if (at < begins || at > notYet) continue;
            // before anything is made of it: a text can have millions of lines
            if (newest.size() == MOST_LINES && at < newest.peek().at) continue;
            newest.add(new Line(at, m));
            if (newest.size() > MOST_LINES) newest.poll(); // the oldest
        }
        if (newest.isEmpty()) return NONE;
        List<Line> course = new ArrayList<>(newest);
        course.sort(Line.IN_TIME);
        // Where nothing says that a job has run again, its core seconds do: they begin anew.
        int first = 0;
        for (int i = 1; i < course.size(); i++) if (beginsAnew(course.get(i - 1), course.get(i))) first = i;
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
        // An earlier run can have ended with fewer core seconds than this one's first line, and nothing else to tell them apart.
        while (noted && course.get(first).at < started - BEFORE_STARTED) first++;
        return new Usage(course.subList(first, course.size()), started);
    }

    /**
     * Falling core seconds say that a new run has begun; but not where two servers, whose clocks differ, have stamped two
     * lines of one run the wrong way round: those are seconds apart and have nearly the same.
     */
    private static boolean beginsAnew(Line before, Line line) {
        return line.coreSeconds() < before.coreSeconds() && (line.at - before.at > CLOCKS || 2L * line.coreSeconds() < before.coreSeconds());
    }

    /** A line from after this is nobody's, as for the image's parser: the central services' clock gives its time. */
    private static long notYet() {
        return System.currentTimeMillis() / 1000 + 3600;
    }

    /** The latest of the times, none from the future, that the pattern's first group finds; 0 where it finds none. */
    static long latest(Pattern pattern, String text) {
        long latest = 0, notYet = notYet();
        for (Matcher m = pattern.matcher(text); m.find();) {
            long at = Long.parseLong(m.group(1));
            if (at <= notYet) latest = Math.max(latest, at);
        }
        return latest;
    }
}
