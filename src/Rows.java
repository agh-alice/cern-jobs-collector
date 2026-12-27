import alien.taskQueue.JDL;
import alien.taskQueue.JobStatus;
import lazyj.Format;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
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
     * sent and the site that the trace names (see site): the flag, the note of that moment, unless a later question's answer
     * is there already, and the site of the job's last run, where the trace says it.
     */
    static final String TRACE_FLAGS = "UPDATE job_info j SET trace_set = true, trace_read_at = v.sent, site = coalesce(v.site, j.site) "
            + "FROM unnest(?::bigint[], ?::timestamptz[], ?::text[]) v (job_id, sent, site) "
            + "WHERE j.job_id = v.job_id AND (j.trace_read_at IS NULL OR j.trace_read_at < v.sent)";
    static final String JDLS = "WITH flagged AS (" + JDL_FLAGS + " RETURNING job_id) INSERT INTO mon_jdls (job_id, LPMJobTypeID, full_jdl) "
            + "SELECT v.* FROM unnest(?::bigint[], ?::text[], ?::text[]) v (job_id, type, jdl) JOIN flagged USING (job_id)";
    private static final String TRACE_COLUMNS = "job_id, aliEnCpuEfficiency, cpuTime, host, maxRSS, cpuEfficiency, finalTimestamp, masterJobID, pid, "
            + "requestedCPUs, requestedTTL, runningTimestamp, savingTimestamp, startedTimestamp, wallTime, maxVirt, site, lastStatusChangeTimestamp";
    /**
     * A job that has run again has a row already. It is replaced, every column of it, by a trace whose last change of status
     * is later; else it stays, and only the flags' note says that it was asked. Counts the rows written.
     */
    static final String TRACES = "WITH flagged AS (" + TRACE_FLAGS + " RETURNING j.job_id) INSERT INTO trace AS t (" + TRACE_COLUMNS + ") "
            + "SELECT v.* FROM unnest(?::bigint[], ?::numeric[], ?::numeric[], ?::text[], ?::bigint[], ?::text[], ?::bigint[], ?::bigint[], ?::bigint[], "
            + "?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[], ?::text[], ?::bigint[]) v (" + TRACE_COLUMNS + ") "
            + "JOIN flagged USING (job_id) ON CONFLICT (job_id) DO UPDATE SET "
            + Arrays.stream(TRACE_COLUMNS.split(", ")).skip(1).map(c -> c + " = excluded." + c).collect(Collectors.joining(", "))
            + " WHERE t.lastStatusChangeTimestamp IS NULL OR t.lastStatusChangeTimestamp < excluded.lastStatusChangeTimestamp";
    /**
     * Leaves rows alone that say so already: the nightly reads every row that was written. Those of the new collector's jobs
     * that have not ended are written each time, as when one was last seen to run says when to ask again (Fetcher). No submit time (null here, 0 or
     * less from CERN) replaces none: whether GetPS fills it in as the collector's GetJob does, only CERN's servers can show.
     * The last parameter is when the question was sent: an answer to an earlier one replaces nothing.
     */
    static final String STATUSES = "UPDATE job_info j SET status = v.status, job_submit_timestamp = coalesce(v.received, j.job_submit_timestamp, 0), "
            + "status_read_at = v.sent FROM unnest(?::bigint[], ?::text[], ?::bigint[], ?::timestamptz[]) v (job_id, status, received, sent) "
            + "WHERE j.job_id = v.job_id AND j.status IS DISTINCT FROM 'DONE' AND (j.status_read_at IS NULL OR j.status_read_at < v.sent) "
            + "AND ((j.status, j.job_submit_timestamp) IS DISTINCT FROM (v.status, coalesce(v.received, j.job_submit_timestamp, 0)) "
            + "OR j.site IS NULL AND v.status NOT IN (" + FINAL + "))";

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

        Nothing(String why) {
            super(why, null, false, false);
        }
    }

    /** @return a row of mon_jdls, or null where the collector notes the job as done without having been able to write one */
    Object[] jdl(long job, String text) throws Nothing {
        JDL jdl;
        try {
            jdl = new JDL(text);
        } catch (IOException | RuntimeException e) {
            throw new Nothing("no JDL: " + e.getMessage());
        }
        try {
            String type = (String) jdl.get("LPMJobTypeID");
            return new Object[] {job, stored(type), stored(jdl.toJson())};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** @return a row of trace; the same null as above */
    Object[] trace(long job, String text) throws Nothing {
        if (text == null || text.isEmpty()) throw new Nothing("no trace");
        Path file = traces.resolve(job / 10000 + "/" + job + ".log");
        Trace t;
        try {
            synchronized (this) { // or another thread takes the empty directory away in between
                Files.createDirectories(file.getParent());
                Files.write(file, text.getBytes(StandardCharsets.UTF_8));
            }
            try {
                t = new Trace(job);
            } catch (RuntimeException e) {
                throw new Nothing("unreadable trace: " + e);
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
        if (t.getFinalTimestamp() <= 0) throw new Nothing("the trace has no end yet");
        // The collector's INSERT fails on a number like Infinity.
        if (!Float.isFinite(t.getAliEnCpuEfficiency()) || !Float.isFinite(t.getCpuTime())) return null;
        long[] unread = unread(text);
        long master = t.getMasterJobID() < 0 ? unread[1] : t.getMasterJobID();
        long ttl = t.getRequestedTTL() < 0 ? unread[0] : t.getRequestedTTL();
        return new Object[] {job, number(t.getAliEnCpuEfficiency()), number(t.getCpuTime()), stored(t.getHost()), t.getMaxRSS(), stored(t.getCpuEfficiency()),
            t.getFinalTimestamp(), master, t.getPID(), (long) t.getNumCores(), ttl, t.getRunningTimestamp(),
            t.getSavingTimestamp(), t.getStartedTimestamp(), (long) t.getWallTime(), t.getMaxVirt(), stored(t.getSite()), t.getLastStatusChangeTimestamp()};
    }

    /**
     * @return {the TTL that the last run asked for, the master job}, -1 for what the text does not say. Of several, the first:
     * the job's agent writes its TTL before the user's program starts, and the job is inserted before anything else.
     */
    private static long[] unread(String text) {
        long resubmitted = 0;
        for (Matcher m = RESUBMITTED.matcher(text); m.find();) resubmitted = Math.max(resubmitted, Long.parseLong(m.group(1)));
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

    /**
     * The site of a row of trace as job_info spells it, and MLClient did: what follows the last `::`, so CERN-MIRAGE of
     * ALICE::CERN::CERN-MIRAGE. Null where there is no row, the row names no site, or job_info.site cannot take it.
     */
    static String site(Object[] row) {
        String site = row == null ? null : (String) row[row.length - 2];
        if (site == null) return null;
        int colons = site.lastIndexOf("::");
        String last = colons < 0 ? site : site.substring(colons + 2);
        return last.isEmpty() || last.length() > 255 ? null : last;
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
