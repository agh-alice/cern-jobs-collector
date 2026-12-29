import alien.taskQueue.JobStatus;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.BooleanSupplier;

/** What Prometheus reads from the collector, in its text format, and the two health pages. */
final class CollectorMetrics {
    private static final String PREFIX = "jobs_collector_";
    private static final String[] REASONS = {"malformed", "ambiguous", "other_cluster", "too_old", "by_database"};
    private static final String[] COUNT_REASONS = {"malformed", "not_whole", "incomplete", "user", "full", "by_database"};
    private static final String[] GAUGES = {"alice_jobs_running", "alice_jobs_waiting"}; // of all jobs, by CERN's own count
    /** Older than this, by CERN's clock, they are not shown: ten minutes without a newer one is no number to act on. */
    private static final long STALE = 600_000;

    private static final class Histogram {
        final double[] bounds;
        final long[] upTo;
        long count;
        double sum;

        Histogram(double... bounds) {
            this.bounds = bounds;
            upTo = new long[bounds.length];
        }

        void observe(double value) {
            for (int i = 0; i < bounds.length; i++) if (value <= bounds[i]) upTo[i]++;
            count++;
            sum += value;
        }
    }

    private final Changes changes;
    private final boolean counts; // whether CERN's counts are kept
    private final boolean jobInfo; // whether job_info is written
    private long jobInfoRows;
    private long jobInfoFailed;
    private long jobInfoLeftOut;
    private int jobInfoOwed;
    private final Map<String, Long> countsRefused = new LinkedHashMap<>(); // by reason
    private final long[] allJobsAt = new long[GAUGES.length]; // CERN's time of the number, milliseconds
    private final int[] allJobs = new int[GAUGES.length];
    private long countsWritten;
    private long countsRepeated;
    private long countsWritesFailed;
    private final long[] countsLast = new long[2]; // CERN's time of the newest set in the table, of the sites and of all jobs, ms
    private final Map<String, Long> heard = new LinkedHashMap<>(); // by status
    private final Map<String, Long> refused = new LinkedHashMap<>(); // by reason
    private final Histogram write = new Histogram(0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 20);
    private final Histogram late = new Histogram(1, 2, 5, 10, 15, 30, 60, 300, 1800);
    // The same rows, their time in two parts: until the change was heard, and from then until it was committed.
    private final Histogram untilHeard = new Histogram(0.5, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 15, 30, 60, 300, 1800);
    private final Histogram untilRow = new Histogram(0.05, 0.1, 0.25, 0.5, 0.75, 1, 1.25, 1.5, 2, 5, 10, 30, 60, 300, 1800);
    private long written;
    private long repeated;
    private long writesFailed;
    private long partitionsDropped;
    private long reconnects;
    private double silentSeconds; // of the last silence that asked for another proxy
    private boolean deaf; // and whether the table had newer changes then
    private long pastJoined; // changes of a past that were put together from its halves
    private long libraryErrors;
    private double gapSeconds;
    private long unresolved;
    private long lastChange;
    private long lastWrite;
    private boolean reached; // the table, ever

    CollectorMetrics(Changes changes, boolean counts, boolean jobInfo) {
        this.changes = changes;
        this.counts = counts;
        this.jobInfo = jobInfo;
        for (String reason : COUNT_REASONS) countsRefused.put(reason, 0L);
        for (JobStatus status : JobStatus.values()) if (status != JobStatus.ANY) heard.put(status.name(), 0L);
        heard.put("UNKNOWN", 0L);
        for (String reason : REASONS) refused.put(reason, 0L);
    }

    synchronized void countsRefused(String reason, long n) {
        countsRefused.merge(reason, n, Long::sum);
    }

    synchronized void countsWrote(int added, int there) {
        countsWritten += added;
        countsRepeated += there;
    }

    /** @param time CERN's, of a row of counts that is in the table now, new or there already */
    synchronized void countsInTable(boolean ofAllJobs, long time) {
        int of = ofAllJobs ? 1 : 0;
        countsLast[of] = Math.max(countsLast[of], time);
    }

    synchronized void countsWriteFailed() {
        countsWritesFailed++;
    }

    /** How many jobs CERN says are running (0) or waiting (1), of all jobs. An older number than the one shown is not taken. */
    synchronized void allJobs(int gauge, long time, int number) {
        if (time < allJobsAt[gauge]) return;
        allJobsAt[gauge] = time;
        allJobs[gauge] = number;
    }

    synchronized void change(String status) {
        heard.merge(status.startsWith("UNKNOWN_") ? "UNKNOWN" : status, 1L, Long::sum);
    }

    /** A change newer than any before: the past, sent again, is no sign that anything is heard. */
    synchronized void heardNew() {
        lastChange = System.currentTimeMillis();
    }

    synchronized void gap(double seconds) {
        gapSeconds += seconds;
    }

    /** Changes that are known to have happened and are not in the table, because what they were cannot be told. */
    synchronized void unresolved(long n) {
        unresolved += n;
    }

    synchronized void libraryError() {
        libraryErrors++;
    }

    synchronized void refused(String reason, long n) {
        refused.merge(reason, n, Long::sum);
    }

    /**
     * @param batch the changes that were written
     * @param added for every row that is really new, the time of its change in milliseconds
     */
    void wrote(double seconds, List<Changes.Change> batch, long[] added, int there) {
        // A row says only its time. Changes of one millisecond came together, so the first of them stands for them all.
        // Only where a row is new: of two that write side by side, half of the batches add nothing.
        Map<Long, Changes.Change> ofTime = added.length == 0 ? Map.of() : new HashMap<>();
        if (added.length > 0) for (Changes.Change c : batch) ofTime.putIfAbsent(c.time, c);
        synchronized (this) { // not for the map: the library's threads count here, too
            write.observe(seconds);
            lastWrite = System.currentTimeMillis();
            long now = System.nanoTime();
            for (long time : added) {
                // Never below 0, also with a clock behind MonALISA's: the sum of a histogram must not fall.
                late.observe(Math.max(0, lastWrite - time) / 1000.0);
                Changes.Change heard = ofTime.get(time);
                if (heard == null) continue;
                untilHeard.observe(heard.untilHeard / 1000.0);
                untilRow.observe((now - heard.arrived) / 1e9);
            }
            written += added.length;
            repeated += there;
        }
    }

    synchronized void writeFailed() {
        writesFailed++;
    }

    synchronized void jobInfoWrote(long rows) {
        jobInfoRows += rows;
    }

    synchronized void jobInfoFailed() {
        jobInfoFailed++;
    }

    synchronized void jobInfoOwed(int jobs) {
        jobInfoOwed = jobs;
    }

    synchronized void jobInfoLeftOut(long changes) {
        jobInfoLeftOut += changes;
    }

    synchronized void partitionsDropped(int n) {
        partitionsDropped += n;
    }

    /** Another proxy is asked for, after so long without a change; deaf: while the table has newer ones. */
    synchronized void reconnected(double seconds, boolean whileTheTableHasNewer) {
        reconnects++;
        silentSeconds = seconds;
        deaf = whileTheTableHasNewer;
    }

    synchronized void pastJoined(long n) {
        pastJoined += n;
    }

    /** What has been counted so far of what is rare, for the paths to tell what is new of it (CollectorPaths). */
    static final class Rare {
        long reconnects;
        double silentSeconds;
        boolean deaf;
        double gapSeconds;
        long unresolved;
        long dropped;
        long pastJoined;
        Map<String, Long> refused; // by reason
        Map<String, Long> countsRefused; // by reason
    }

    synchronized Rare rare() {
        Rare rare = new Rare();
        rare.reconnects = reconnects;
        rare.silentSeconds = silentSeconds;
        rare.deaf = deaf;
        rare.gapSeconds = gapSeconds;
        rare.unresolved = unresolved;
        rare.dropped = changes.dropped();
        rare.pastJoined = pastJoined;
        rare.refused = new LinkedHashMap<>(refused);
        rare.countsRefused = new LinkedHashMap<>(countsRefused);
        return rare;
    }

    /** {rows written, changes that were there already, refused by the database, rows of job_info written} */
    synchronized long[] tally() {
        return new long[] {written, repeated, refused.get("by_database"), jobInfoRows};
    }

    synchronized void reached() {
        reached = true;
    }

    synchronized boolean everReached() {
        return reached;
    }

    /** One family after the other, each with its type first, and the buckets in order: Prometheus insists. */
    synchronized String text() {
        StringBuilder s = new StringBuilder();
        family(s, "changes_total", "counter", "Changes of status heard, by the new status");
        heard.forEach((status, n) -> sample(s, "changes_total", "{status=\"" + status + "\"}", n));
        family(s, "changes_refused_total", "counter", "Changes that are not written, by why");
        refused.forEach((reason, n) -> sample(s, "changes_refused_total", "{reason=\"" + reason + "\"}", n));
        one(s, "changes_waiting", "gauge", "Changes that are not in the database yet", changes.waiting());
        one(s, "oldest_waiting_seconds", "gauge", "How long the oldest of them has waited", changes.oldestSeconds());
        one(s, "changes_dropped_total", "counter", "Changes dropped because too many waited", changes.dropped());
        one(s, "rows_written_total", "counter", "Rows added to the table", written);
        one(s, "rows_repeated_total", "counter", "Changes that were in the table already", repeated);
        one(s, "writes_failed_total", "counter", "Tries at the database that failed", writesFailed);
        histogram(s, "write_seconds", "How long one batch takes to be written", write);
        histogram(s, "change_to_row_seconds", "From the change of status to its row", late);
        histogram(s, "change_to_heard_seconds", "Of the same rows, from the change of status until it was heard", untilHeard);
        histogram(s, "heard_to_row_seconds", "Of the same rows, from when the change was heard until it was committed", untilRow);
        one(s, "last_change_timestamp_seconds", "gauge", "When the last change newer than all before was heard", lastChange / 1000.0);
        one(s, "gap_seconds_total", "counter", "Seconds of which what happened is lost: the past did not reach back over a break", gapSeconds);
        one(s, "changes_unresolved_total", "counter", "Changes of a past that could not be named and are not in the table", unresolved);
        one(s, "library_errors_total", "counter", "Threads of the MonALISA library that have died", libraryErrors);
        one(s, "reconnects_total", "counter", "Other proxies taken because nothing came", reconnects);
        one(s, "last_write_timestamp_seconds", "gauge", "When the last batch was written", lastWrite / 1000.0);
        one(s, "partitions_dropped_total", "counter", "Days dropped because they were old", partitionsDropped);
        if (counts) counts(s);
        if (jobInfo) jobInfo(s);
        long[] spans = Spans.counts();
        if (spans != null) { // with paths on
            one(s, "path_spans_total", "counter", "Spans of paths that have ended and are to be sent", spans[0]);
            family(s, "path_spans_exported_total", "counter", "Spans sent to the receiver of paths, by whether it took them");
            sample(s, "path_spans_exported_total", "{result=\"sent\"}", spans[1]);
            sample(s, "path_spans_exported_total", "{result=\"failed\"}", spans[2]);
        }
        Jvm.write(s, PREFIX);
        return s.toString();
    }

    private void jobInfo(StringBuilder s) {
        one(s, "job_info_rows_written_total", "counter", "Rows of job_info written: new jobs, and jobs that have changed", jobInfoRows);
        one(s, "job_info_writes_failed_total", "counter", "Tries to write job_info that failed", jobInfoFailed);
        one(s, "job_info_jobs_owed", "gauge", "Jobs that job_info has not got yet", jobInfoOwed);
        one(s, "job_info_changes_left_out_total", "counter", "Changes whose job found no room to wait for job_info, which so misses it", jobInfoLeftOut);
    }

    private void counts(StringBuilder s) {
        one(s, "counts_rows_written_total", "counter", "Rows added to the table of CERN's counts", countsWritten);
        one(s, "counts_rows_repeated_total", "counter", "Rows of counts that were in the table already", countsRepeated);
        one(s, "counts_writes_failed_total", "counter", "Tries to write counts that failed", countsWritesFailed);
        family(s, "counts_refused_total", "counter", "Values, or sets of a place, of CERN's counts that are not written, by why");
        countsRefused.forEach((reason, n) -> sample(s, "counts_refused_total", "{reason=\"" + reason + "\"}", n));
        family(s, "counts_last_timestamp_seconds", "gauge", "CERN's time of the newest counts that are in the table, of the sites and of all jobs");
        sample(s, "counts_last_timestamp_seconds", "{of=\"sites\"}", countsLast[0] / 1000.0);
        sample(s, "counts_last_timestamp_seconds", "{of=\"all_jobs\"}", countsLast[1] / 1000.0);
        for (int i = 0; i < GAUGES.length; i++) {
            if (System.currentTimeMillis() - allJobsAt[i] >= STALE) continue;
            String state = GAUGES[i].substring(GAUGES[i].lastIndexOf('_') + 1);
            s.append("# HELP ").append(GAUGES[i]).append(" Jobs of ALICE that are ").append(state).append(", by CERN's own count.\n# TYPE ").append(GAUGES[i]).append(" gauge\n")
                    .append(GAUGES[i]).append(' ').append(allJobs[i]).append('\n');
        }
    }

    private static void histogram(StringBuilder s, String name, String help, Histogram h) {
        family(s, name, "histogram", help);
        for (int i = 0; i < h.bounds.length; i++) sample(s, name + "_bucket", "{le=\"" + h.bounds[i] + "\"}", h.upTo[i]);
        sample(s, name + "_bucket", "{le=\"+Inf\"}", h.count);
        sample(s, name + "_sum", "", h.sum);
        sample(s, name + "_count", "", h.count);
    }

    private static void one(StringBuilder s, String name, String type, String help, double value) {
        family(s, name, type, help);
        sample(s, name, "", value);
    }

    private static void family(StringBuilder s, String name, String type, String help) {
        s.append("# HELP ").append(PREFIX).append(name).append(' ').append(help).append(".\n# TYPE ").append(PREFIX).append(name).append(' ').append(type).append('\n');
    }

    private static void sample(StringBuilder s, String name, String labels, double value) {
        s.append(PREFIX).append(name).append(labels).append(String.format(Locale.ROOT, value == Math.rint(value) ? " %.0f\n" : " %.6f\n", value));
    }

    /**
     * /metrics for Prometheus; /healthz and /readyz for the kubelet. Not healthy: a thread hangs, and only a new start
     * helps. A database or a CERN that is away is no reason for that.
     */
    void serve(int port, BooleanSupplier ready, ThreadFactory threads) throws IOException {
        HttpServer http = HttpServer.create(new InetSocketAddress(port), 0);
        // A few threads of their own: a reader that sends half a request must not hold up the probes.
        http.setExecutor(Executors.newFixedThreadPool(4, threads));
        http.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            int status = 200;
            String body = "";
            if (path.equals("/metrics")) {
                body = text();
            } else if (path.equals("/healthz") || path.equals("/readyz")) {
                boolean well = path.equals("/healthz") ? Pulse.allTurn() : ready.getAsBoolean();
                status = well ? 200 : 503;
                body = String.valueOf(well);
            } else {
                status = 404;
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        http.start();
    }
}
