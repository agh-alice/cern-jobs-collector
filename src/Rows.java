import alien.taskQueue.JDL;
import alien.taskQueue.Job;
import alien.taskQueue.JobStatus;
import lazyj.Format;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Turns CERN's answers into the rows the collector would have written, to the last character, but for two columns it leaves
 * at -1 (UNREAD): the nightly ingest and the retention, which deletes, were built and tested on those. So the parsing is
 * the collector's (the library's JDL, the image's Trace). It then glues the values into the SQL, with an escaping
 * that leaves backslashes in the stored text; that is known and expected, and stored() does the same to a text. Here
 * they are parameters: any ALICE user writes these texts.
 *
 * tests/test_rows.py compares the result with what the collector's own code writes.
 */
final class Rows {
    /** The names of the statuses a job ends with, for SQL: as job_info.status has them. */
    static final String FINAL = JobStatus.finalStates().stream().map(status -> "'" + status.name() + "'").sorted().collect(Collectors.joining(", "));
    // Rows and flags in one statement. Jobs that are gone are left out, and those whose JDL flag is set already. The first
    // parameter has all the jobs, the others the columns of those that have a row.
    static final String JDL_FLAGS = "UPDATE job_info SET jdl_set = true WHERE job_id = ANY(?) AND jdl_set IS FALSE";
    /**
     * A trace can be read again, so here the first three parameters are all the jobs and, for each, when the question was
     * sent and the computing element that the trace names (see element): the flag, the note of that moment, unless a later
     * question's answer is there already, and the site of the job's last run. That is the name of the element's site in
     * site_names, and NULL for an element that has none there; where the trace names no element, site stays as it is.
     */
    static final String TRACE_FLAGS = "UPDATE job_info j SET trace_set = true, trace_read_at = v.sent, "
            + "site = CASE WHEN v.element <> '' THEN (SELECT n.site FROM site_names n WHERE n.trace_site = v.element) ELSE j.site END "
            + "FROM unnest(?::bigint[], ?::timestamptz[], ?::text[]) v (job_id, sent, element) "
            + "WHERE j.job_id = v.job_id AND (j.trace_read_at IS NULL OR j.trace_read_at < v.sent)";
    static final String JDLS = "WITH flagged AS (" + JDL_FLAGS + " RETURNING job_id) INSERT INTO mon_jdls (job_id, LPMJobTypeID, full_jdl) "
            + "SELECT v.* FROM unnest(?::bigint[], ?::text[], ?::text[]) v (job_id, type, jdl) JOIN flagged USING (job_id)";
    private static final String TRACE_COLUMNS = "job_id, aliEnCpuEfficiency, cpuTime, host, maxRSS, cpuEfficiency, finalTimestamp, masterJobID, pid, "
            + "requestedCPUs, requestedTTL, runningTimestamp, savingTimestamp, startedTimestamp, wallTime, maxVirt, site, lastStatusChangeTimestamp";
    /**
     * A job that has run again has a row already. It is replaced, every column of it, by a trace whose last change of status
     * is later; else it stays, and only the flags' note says that it was asked. Counts the rows written.
     */
    private static final String TRACE_ROWS = "INSERT INTO trace AS t (" + TRACE_COLUMNS + ") "
            + "SELECT v.* FROM unnest(?::bigint[], ?::numeric[], ?::numeric[], ?::text[], ?::bigint[], ?::text[], ?::bigint[], ?::bigint[], ?::bigint[], "
            + "?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[], ?::text[], ?::bigint[]) v (" + TRACE_COLUMNS + ") "
            + "JOIN flagged USING (job_id) ON CONFLICT (job_id) DO UPDATE SET "
            + Arrays.stream(TRACE_COLUMNS.split(", ")).skip(1).map(c -> c + " = excluded." + c).collect(Collectors.joining(", "))
            + " WHERE t.lastStatusChangeTimestamp IS NULL OR t.lastStatusChangeTimestamp < excluded.lastStatusChangeTimestamp";
    private static final String FLAGGED = "WITH flagged AS (" + TRACE_FLAGS + " RETURNING j.job_id)";
    static final String TRACES = FLAGGED + " " + TRACE_ROWS;
    private static final String[] USAGE_LISTS = {"run_seconds integer[]", "core_seconds integer[]", "cpu_percent real[]", "cpu_seconds real[]",
        "memory_percent real[]", "rss_mb real[]", "virtual_mb real[]", "disk_mb integer[]", "rss_max_mb real[]", "virtual_max_mb real[]",
        "disk_max_mb integer[]"}; // as Usage and files/job-tables.sql have them
    private static final String USAGE_COLUMNS = Arrays.stream(USAGE_LISTS).map(c -> c.split(" ")[0]).collect(Collectors.joining(", "));
    /**
     * For the rows of trace that a statement writes and for no others, their rows of trace_usage (Usage): with empty lists where
     * the trace has no line of a course. Nothing is ever deleted there: whoever loads it further goes by what was written. The
     * parameters: the jobs with a row, then for each list the text of each job's array, as one array of texts: unnest would take
     * arrays of different lengths apart (PostgreSQL, functions-array).
     */
    private static final String KEPT = "kept AS (INSERT INTO trace_usage (job_id, " + USAGE_COLUMNS + ") SELECT job_id, "
            + Arrays.stream(USAGE_LISTS).map(c -> c.replace(" ", "::")).collect(Collectors.joining(", "))
            + " FROM unnest(?::bigint[]" + ", ?::text[]".repeat(USAGE_LISTS.length) + ") v (job_id, " + USAGE_COLUMNS + ") "
            + "JOIN written USING (job_id) ON CONFLICT (job_id) DO UPDATE SET "
            + Arrays.stream(USAGE_COLUMNS.split(", ")).map(c -> c + " = excluded." + c).collect(Collectors.joining(", "))
            + " RETURNING cardinality(run_seconds) AS lines)";
    /**
     * And their rows of trace_text (TraceText), in the same way: a row is replaced as a whole and none is deleted. The
     * parameters: the jobs with a text, their dictionaries, the packed bytes and their md5.
     */
    private static final String TEXTS = "texts AS (INSERT INTO trace_text (job_id, dictionary, packed, md5) SELECT job_id, dictionary::integer, packed, md5 "
            + "FROM unnest(?::bigint[], ?::text[], ?::bytea[], ?::text[]) v (job_id, dictionary, packed, md5) JOIN written USING (job_id) "
            + "ON CONFLICT (job_id) DO UPDATE SET dictionary = excluded.dictionary, packed = excluded.packed, md5 = excluded.md5 RETURNING job_id)";

    /**
     * TRACES, and in the same statement the rows of trace_usage, of trace_text, or of both (KEPT, TEXTS), after its parameters
     * and theirs in this order. Returns how many rows of trace it has written; with trace_usage, then the rows written there and
     * the lines in them; with trace_text, then the jobs whose text it has written.
     */
    static String traces(boolean usage, boolean text) {
        if (!usage && !text) return TRACES;
        return FLAGGED + ", written AS (" + TRACE_ROWS + " RETURNING t.job_id)" + (usage ? ", " + KEPT : "") + (text ? ", " + TEXTS : "")
                + " SELECT (SELECT count(*) FROM written)"
                + (usage ? ", (SELECT count(*) FROM kept), (SELECT coalesce(sum(lines), 0) FROM kept)" : "")
                + (text ? ", (SELECT array_agg(job_id) FROM texts)" : "");
    }

    /**
     * Leaves rows alone that say so already: the nightly reads every row that was written. No submit time (null here, 0 or
     * less from CERN) replaces none: whether GetPS fills it in as the collector's GetJob does, only CERN's servers can show.
     * What else CERN's queue says of the job is written along (docs/decisions/0012). Alone it is a reason to write the row
     * of a job that has ended only: the price of one that runs may move, and it would be written each hour.
     * The fourth parameter is when the question was sent: an answer to an earlier one replaces nothing.
     *
     * @param confirming whether a job that has not ended is written each time all the same: when it was last seen to run
     *     then says when to ask again (Fetcher)
     */
    static String statuses(boolean confirming) {
        return "UPDATE job_info j SET status = v.status, job_submit_timestamp = coalesce(v.received, j.job_submit_timestamp, 0), "
                + "status_read_at = v.sent, resubmissions = v.resubmissions, error_code = v.error_code, priority = v.priority, price = v.price "
                + "FROM unnest(?::bigint[], ?::text[], ?::bigint[], ?::timestamptz[], ?::integer[], ?::integer[], ?::integer[], ?::real[]) "
                + "v (job_id, status, received, sent, resubmissions, error_code, priority, price) "
                + "WHERE j.job_id = v.job_id AND j.status IS DISTINCT FROM 'DONE' AND (j.status_read_at IS NULL OR j.status_read_at < v.sent) "
                + "AND ((j.status, j.job_submit_timestamp) IS DISTINCT FROM (v.status, coalesce(v.received, j.job_submit_timestamp, 0))"
                + " OR v.status IN (" + FINAL + ") AND (j.resubmissions, j.error_code, j.priority, j.price) "
                + "IS DISTINCT FROM (v.resubmissions, v.error_code, v.priority, v.price)"
                + (confirming ? " OR v.status NOT IN (" + FINAL + "))" : ")");
    }

    /** A job's error as CERN's queue has it; null where it has none, which the library gives as -1. */
    static Long errorCode(Job job) {
        return job.error == -1 ? null : (long) job.error;
    }

    /**
     * What the image's parser never finds: it throws the [trace ] lines away before it looks for the TTL, and looks for the
     * master job in other words than CERN's. Read from the text, each line with the time it begins with, as they do not
     * always arrive in order. Any user of the Grid can write a [trace ] line, so: only \n ends a line (d), these are the
     * whole message of one, and only the central services' [state ] lines say that a job was resubmitted. No \s: it goes
     * beyond the line, and many empty lines would take for ever.
     */
    private static final Pattern RESUBMITTED = Pattern.compile("(?md)^[ \\t]*(\\d{1,12}) \\[state[ \\t]*\\]: "
            + ".*(?:The job has been resubmited|Job resubmitted \\(back to WAITING\\))");
    private static final Pattern UNREAD = Pattern.compile("(?md)^[ \\t]*(\\d{1,12}) \\[(?:trace|state)[ \\t]*\\]: (?:"
            + "Job asks for a TTL of (\\d{1,18}) seconds"
            + "|Job (?:\\d+ )?inserted .*\\[Master ?[Jj]ob is (\\d{1,18})\\])[ \\t\\r]*$");

    /** A message of a trace begins with the time the central services got it. */
    private static final Pattern MESSAGE = Pattern.compile("(?md)^[ \\t]{0,64}(\\d{1,12}) \\[[^\\]\\n]{0,12}\\]:");

    private final Path traces;

    /** @param traces a directory of our own, in memory; the pod's command empties it before every start */
    Rows(Path traces) throws IOException {
        this.traces = traces;
        // The image's Trace fetches the text itself: from a file, else from a web server at CERN, else with a
        // request of its own that no brake knows about. It is given a file. With compact.sh beside it, the
        // directory counts as the real one, and the web server is never tried.
        Files.createDirectories(traces);
        Files.write(traces.resolve("compact.sh"), new byte[0]);
        System.setProperty("alien.jobs.Trace.basedir", traces.toString());
        System.setProperty("alien.jobs.Trace.url", "");
    }

    /** Thrown for an answer without the thing asked for. Perhaps there is one later. */
    static final class Nothing extends Exception {
        private static final long serialVersionUID = 1;
        /** Why, in a word: what a path says of it (Spans), where the sentence is for the log. */
        final String sort;

        Nothing(String sort, String why) {
            super(why, null, false, false);
            this.sort = sort;
        }
    }

    /** @return a row of mon_jdls, or null where the collector notes the job as done without having been able to write one */
    Object[] jdl(long job, String text) throws Nothing {
        JDL jdl;
        try {
            jdl = new JDL(text);
        } catch (IOException | RuntimeException e) {
            throw new Nothing("no_jdl", "no JDL: " + Log.sort(e));
        }
        try {
            String type = (String) jdl.get("LPMJobTypeID");
            return new Object[] {job, stored(type), stored(jdl.toJson())};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * @param asItIs whether a trace without an end is taken all the same, ended at its last line (endAtTheLastLine)
     * @return a row of trace; the same null as above
     */
    Object[] trace(long job, String text, boolean asItIs) throws Nothing {
        if (text == null || text.isEmpty()) throw new Nothing("no_trace", "no trace");
        Path file = traces.resolve(job / 10000 + "/" + job + ".log");
        Trace t;
        Spent spent;
        try {
            synchronized (this) { // or another thread takes the empty directory away in between
                Files.createDirectories(file.getParent());
                Files.write(file, text.getBytes(StandardCharsets.UTF_8));
            }
            try {
                t = new Trace(job);
                List<String> sorted = Trace.getSortedTrace(job, Trace.PERL_TRACE); // as the parser has just read them
                spent = Spent.of(sorted == null ? List.of() : sorted);
            } catch (RuntimeException e) {
                throw new Nothing("unreadable_trace", "unreadable trace: " + Log.sort(e));
            } finally {
                synchronized (this) {
                    Files.delete(file);
                    file.getParent().toFile().delete(); // only when it is empty
                }
            }
        } catch (IOException e) {
            // Our own trouble, not CERN's nor the job's. The next start begins with an empty directory.
            Log.line("cannot use %s, ending: %s", traces, e);
            Runtime.getRuntime().halt(1);
            return null;
        }
        if (t.getFinalTimestamp() <= 0 && !asItIs) throw new Nothing("no_end", "the trace has no end yet");
        // The collector's INSERT fails on a number like Infinity.
        if (!Float.isFinite(spent.efficiency) || !Float.isFinite(spent.cpu)) return null;
        long[] unread = unread(text);
        long master = t.getMasterJobID() < 0 ? unread[1] : t.getMasterJobID();
        long ttl = t.getRequestedTTL() < 0 ? unread[0] : t.getRequestedTTL();
        Object[] row = {job, number(spent.efficiency), number(spent.cpu), stored(t.getHost()), t.getMaxRSS(), stored(spent.share()),
            t.getFinalTimestamp(), master, t.getPID(), (long) t.getNumCores(), ttl, t.getRunningTimestamp(),
            t.getSavingTimestamp(), t.getStartedTimestamp(), (long) spent.wall, t.getMaxVirt(), stored(t.getSite()), t.getLastStatusChangeTimestamp()};
        if (t.getFinalTimestamp() <= 0) endAtTheLastLine(row, text);
        return row;
    }

    /**
     * Ends the row of a job that has ended by its status and whose trace does not say so: of a job that CERN kills, as it does
     * a whole master job at once, the trace can simply stop. Its end is then the time of its last line, none from the future.
     * Whoever reads the table tells such a row by savingTimestamp <= 0 OR lastStatusChangeTimestamp < finalTimestamp, which no
     * row with an end of its own fits: the parser gives each of those a time of saving, making one up where the trace has none,
     * and its end is a change of status. It gives no time of saving where the job never came to save. A job killed as it began
     * to save can have that change as its last line: then the end is 1 ms later, or the row would not be told.
     */
    private static void endAtTheLastLine(Object[] row, String text) throws Nothing {
        long last = 1000 * Usage.latest(MESSAGE, text);
        if (last == 0) throw new Nothing("no_end", "the trace has no end yet, and no line with a time");
        long changed = (Long) row[row.length - 1], end = Math.max(last, changed);
        row[6] = (Long) row[12] > 0 && end == changed ? end + 1 : end; // finalTimestamp; savingTimestamp is row[12]
    }

    /** Of a row of trace: whether its trace had no end, and it was ended at its last line. */
    static boolean withoutAnEnd(Object[] row) {
        return (Long) row[12] <= 0 || (Long) row[row.length - 1] < (Long) row[6];
    }

    /**
     * @return {the TTL that the last run asked for, the master job}, -1 for what the text does not say. Of several, the first:
     * the job's agent writes its TTL before the user's program starts, and the job is inserted before anything else.
     */
    private static long[] unread(String text) {
        long resubmitted = lastResubmission(text);
        long asked = Long.MAX_VALUE, ttl = -1, inserted = Long.MAX_VALUE, master = -1;
        for (Matcher m = UNREAD.matcher(text); m.find();) {
            long at = Long.parseLong(m.group(1));
            if (m.group(2) != null && at >= resubmitted && at < asked) {
                asked = at;
                ttl = Long.parseLong(m.group(2));
            } else if (m.group(3) != null && at < inserted) {
                inserted = at;
                master = Long.parseLong(m.group(3));
            }
        }
        return new long[] {ttl, master};
    }

    /** When the job was last resubmitted, in seconds: what comes before is of an earlier run. 0 where it never was. */
    static long lastResubmission(String text) {
        return Usage.latest(RESUBMITTED, text);
    }

    /** Of a row of trace: the computing element that it names, trace.site; null without a row or a name. */
    static String element(Object[] row) {
        return row == null ? null : (String) row[row.length - 2];
    }

    /** Of a row of trace: whether the status has changed after the final state. Then a later run goes on. */
    static boolean goesOn(Object[] row) {
        return (Long) row[row.length - 1] > (Long) row[6]; // lastStatusChangeTimestamp, finalTimestamp
    }

    private static String number(float value) {
        return String.format(Locale.ROOT, "%f", value);
    }

    /** The text as PostgreSQL stores it when the collector writes it: escaped, with each pair of quotes read as one. */
    private static String stored(String value) {
        return value == null ? null : Format.escSQL(value).replace("''", "'");
    }
}
