import alien.taskQueue.Job;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.IntSupplier;

/** What Prometheus reads, in its text format. How many jobs still wait is counted in the database, at every look. */
final class Metrics implements Usage.Counts, TraceText.Counts {
    private static final double[] BUCKETS = {0.05, 0.075, 0.1, 0.15, 0.25, 0.5, 1, 2.5, 10, 60};
    private static final Kind[] QUESTIONS = {Kind.STATUS, Kind.TRACE, Kind.JDL};
    /** So many of the last texts weigh most in the mean of their bytes packed. */
    private static final int RECENT_TEXTS = 1000;
    /** What Fetcher.RECENT has after the number of jobs, in its order. */
    private static final String[] SHARES = {"jdl", "status", "submitted", "trace_of_ended"};

    private static final class Times {
        final long[] upTo = new long[BUCKETS.length];
        long count;
        double sum;
    }

    private final Brake brake;
    private final Map<String, Long> requests = new LinkedHashMap<>();
    private final Map<Kind, Times> times = new EnumMap<>(Kind.class);
    private Map<List<Object>, long[]> jobs = Map.of();
    private long listed;
    private long notListed;
    private long withResubmissions;
    private long withErrorCode;
    private long withPriority;
    private long withPrice;
    private long looksFailed;
    private long replaced;
    private long theSame;
    private long gone;
    private long withoutAnEnd;
    private long usageRows;
    private long usageLines;
    private long usageWithoutLines;
    private long usageRefused;
    private long textRows;
    private long textPlain;
    private long textPacked;
    private long textMasked;
    private long textRefused;
    private final Map<String, Long> textWithheld = new LinkedHashMap<>();
    private IntSupplier textsWaiting = () -> 0;
    private int dictionary; // the number of the one in use; 0: none
    private double madeAt = Double.NaN;
    private long recentTexts;
    private double recentPacked = Double.NaN;
    private long lastLook;
    private int unwritten;
    private double[] recent = {Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN}; // not measured yet
    private long lastMeasured;

    Metrics(Brake brake) {
        this.brake = brake;
        for (Kind kind : Kind.values()) {
            for (String result : kind == Kind.CONNECT ? new String[] {"ok", "failed"} : new String[] {"ok", "in_vain", "failed"}) requests.put(request(kind, result), 0L);
        }
        for (Kind kind : QUESTIONS) times.put(kind, new Times());
        for (String kind : Secrets.kinds()) textWithheld.put(kind, 0L);
        textWithheld.put(Envelopes.SPLIT, 0L);
    }

    private static String request(Kind kind, String result) {
        return "{kind=\"" + kind.label + "\",result=\"" + result + "\"}";
    }

    /** @param result ok, in_vain (an answer without what was asked for) or failed */
    synchronized void asked(Kind kind, String result) {
        requests.merge(request(kind, result), 1L, Long::sum);
    }

    synchronized void answerTook(Kind kind, double seconds) {
        Times t = times.get(kind);
        for (int i = 0; i < BUCKETS.length; i++) if (seconds <= BUCKETS[i]) t.upTo[i]++;
        t.count++;
        t.sum += seconds;
    }

    /** Of the jobs in one question about the status, how many the answer names. */
    synchronized void listed(int yes, int no) {
        listed += yes;
        notListed += no;
    }

    /**
     * The statuses that CERN has listed: with each of what its queue says besides (Rows.statuses), how many came with it set
     * to something else than what the library gives where CERN has none. That shows whether CERN fills it.
     */
    synchronized void queued(Collection<Job> statuses) {
        for (Job job : statuses) {
            if (job.resubmission != 0) withResubmissions++;
            if (Rows.errorCode(job) != null) withErrorCode++;
            if (job.priority != 0) withPriority++;
            if (job.price != 0) withPrice++;
        }
    }

    /** Traces of jobs that had one: rows replaced; answers no later than the row; none to be had that could take its place. */
    synchronized void readAgain(int replacedRows, int notLater, int none) {
        replaced += replacedRows;
        theSame += notLater;
        gone += none;
    }

    /** Rows of trace written for a trace that has no end (Rows). */
    synchronized void withoutAnEnd(long rows) {
        withoutAnEnd += rows;
    }

    @Override
    public synchronized void courses(long rows, long lines) {
        usageRows += rows;
        usageLines += lines;
    }

    /** A trace with a row, whose text has no line of what the job's last run has used. */
    synchronized void noCourse() {
        usageWithoutLines++;
    }

    @Override
    public synchronized void coursesRefused(long traces) {
        usageRefused += traces;
    }

    @Override
    public synchronized void text(int plain, int packed, boolean masked, String withheld) {
        textRows++;
        textPlain += plain;
        textPacked += packed;
        if (masked) textMasked++;
        if (withheld != null) {
            textWithheld.merge(withheld, 1L, Long::sum);
            return; // the short line that stands for a text says nothing about how CERN's texts pack
        }
        recentTexts = Math.min(recentTexts + 1, RECENT_TEXTS);
        recentPacked = recentTexts == 1 ? packed : recentPacked + (packed - recentPacked) / recentTexts;
    }

    @Override
    public synchronized void textsRefused(long traces) {
        textRefused += traces;
    }

    synchronized void textsWaiting(IntSupplier waiting) {
        textsWaiting = waiting;
    }

    /** The dictionary that texts are packed with from now on. */
    synchronized void words(int number, double madeAtBytes) {
        dictionary = number;
        madeAt = madeAtBytes;
        recentTexts = 0;
        recentPacked = Double.NaN;
    }

    synchronized void lookFailed() {
        looksFailed++;
    }

    synchronized void looked(Map<List<Object>, long[]> summary, int unwrittenAnswers) {
        jobs = summary;
        unwritten = unwrittenAnswers;
        lastLook = System.currentTimeMillis() / 1000;
    }

    /** The row of Fetcher.RECENT. */
    synchronized void measured(double[] row) {
        recent = row;
        lastMeasured = System.currentTimeMillis() / 1000;
    }

    /** One family after the other, each with its type first, and the buckets in order: Prometheus insists. */
    synchronized String text() {
        StringBuilder s = new StringBuilder();
        family(s, "requests_total", "counter", "Requests to CERN");
        requests.forEach((labels, n) -> sample(s, "requests_total", labels, n));
        family(s, "answer_seconds", "histogram", "How long CERN takes to answer");
        times.forEach((kind, t) -> {
            String label = "{kind=\"" + kind.label + "\"";
            for (int i = 0; i < BUCKETS.length; i++) sample(s, "answer_seconds_bucket", label + ",le=\"" + BUCKETS[i] + "\"}", t.upTo[i]);
            sample(s, "answer_seconds_bucket", label + ",le=\"+Inf\"}", t.count);
            sample(s, "answer_seconds_sum", label + "}", t.sum);
            sample(s, "answer_seconds_count", label + "}", t.count);
        });
        family(s, "status_jobs_total", "counter", "Jobs asked about for their status, and whether the answer names them");
        sample(s, "status_jobs_total", "{listed=\"true\"}", listed);
        sample(s, "status_jobs_total", "{listed=\"false\"}", notListed);
        family(s, "status_values_total", "counter", "Statuses listed that came with a value of CERN's queue set, by its column in job_info");
        sample(s, "status_values_total", "{column=\"resubmissions\"}", withResubmissions);
        sample(s, "status_values_total", "{column=\"error_code\"}", withErrorCode);
        sample(s, "status_values_total", "{column=\"priority\"}", withPriority);
        sample(s, "status_values_total", "{column=\"price\"}", withPrice);
        one(s, "traces_without_an_end_total", "counter", "Rows of trace of jobs that have ended by their status, whose trace says no end", withoutAnEnd);
        one(s, "traces_replaced_total", "counter", "Rows of trace that a later run of the job has replaced", replaced);
        family(s, "traces_read_again_total", "counter", "Traces asked for once more, by what came of it");
        sample(s, "traces_read_again_total", "{result=\"replaced\"}", replaced);
        sample(s, "traces_read_again_total", "{result=\"the_same\"}", theSame);
        sample(s, "traces_read_again_total", "{result=\"gone\"}", gone);
        one(s, "usage_rows_total", "counter", "Rows of trace_usage written, those with empty lists among them", usageRows);
        one(s, "usage_lines_total", "counter", "Lines of what a job has used in those rows", usageLines);
        one(s, "usage_without_lines_total", "counter", "Traces read that have no such line of the last run", usageWithoutLines);
        one(s, "usage_refused_total", "counter", "Traces written without their course, which the database would not take", usageRefused);
        one(s, "text_rows_total", "counter", "Rows of trace_text written, the withheld among them", textRows);
        one(s, "text_plain_bytes_total", "counter", "Bytes of UTF-8 of the texts in those rows", textPlain);
        one(s, "text_packed_bytes_total", "counter", "Bytes of those texts as packed", textPacked);
        one(s, "text_masked_total", "counter", "Those rows whose text the mask has changed", textMasked);
        family(s, "text_withheld_total", "counter", "Those rows in which a line says that the text is withheld, by the kind the search has found");
        textWithheld.forEach((kind, n) -> sample(s, "text_withheld_total", "{kind=\"" + kind + "\"}", n));
        one(s, "text_refused_total", "counter", "Traces written without their text, or with the line that it is not kept", textRefused);
        one(s, "texts_waiting", "gauge", "Traces that wait for a thread to make their text", textsWaiting.getAsInt());
        one(s, "text_dictionary", "gauge", "The number of the dictionary that texts are packed with; 0: none yet", dictionary);
        one(s, "text_dictionary_packed_bytes", "gauge", "The bytes a text took packed with it, in the mean, when it was made", madeAt);
        one(s, "text_mean_packed_bytes", "gauge", "The same now: of about the last " + RECENT_TEXTS + " texts written with it", recentPacked);
        family(s, "jobs_waiting", "gauge", "Jobs that lack something and whose turn has come, by what is asked for next");
        waiting(s, "jobs_waiting", Work.WAITING, 0);
        family(s, "jobs_later", "gauge", "Jobs that lack something and are not due yet: they still run, or the last answer was of no use");
        waiting(s, "jobs_later", Work.LATER, 0);
        family(s, "oldest_unasked_seconds", "gauge", "The longest any job has waited for its first question");
        waiting(s, "oldest_unasked_seconds", Work.WAITING, 1);
        family(s, "jobs_given_up", "gauge", "Jobs of the last day that are not asked about any more");
        for (Kind kind : new Kind[] {Kind.TRACE, Kind.JDL}) {
            sample(s, "jobs_given_up", "{kind=\"" + kind.label + "\"}", jobs(kind, false, Work.GIVEN_UP)[0] + jobs(kind, true, Work.GIVEN_UP)[0]);
        }
        one(s, "limit_requests_per_second", "gauge", "The limit: the most in a second", brake.limit());
        one(s, "mean_limit_requests_per_second", "gauge", "The most on average over a day", brake.mean());
        one(s, "ceiling_requests_per_second", "gauge", "The most a second by both limits now: the first, or what fills the allowance when it is used up", brake.ceiling());
        one(s, "allowance_requests", "gauge", "Requests that may still go out above the mean; NaN where the first limit is not above it", brake.allowance());
        one(s, "allowance_unwritable", "gauge", "1 while what is left of the allowance cannot be written down, and so nothing is asked", brake.unwritable() ? 1 : 0);
        one(s, "allowed_requests_per_second", "gauge", "What the brake allows now", brake.inForce());
        one(s, "connections", "gauge", "Open connections to CERN", Jalien.open());
        one(s, "answers_unwritten", "gauge", "Answers waiting for the database", unwritten);
        one(s, "looks_failed_total", "counter", "Looks at the database that failed", looksFailed);
        one(s, "last_look_timestamp_seconds", "gauge", "When the jobs were last lined up", lastLook);
        one(s, "recent_jobs", "gauge", "Jobs whose last report is 7 to 60 minutes old", recent[0]);
        family(s, "recent_share", "gauge", "Of these, the share that has a detail");
        for (int i = 0; i < SHARES.length; i++) sample(s, "recent_share", "{what=\"" + SHARES[i] + "\"}", recent[i + 1]);
        one(s, "recent_timestamp_seconds", "gauge", "When the recent jobs were last measured", lastMeasured);
        long[] spans = Spans.counts();
        if (spans != null) { // with paths on
            one(s, "path_spans_total", "counter", "Spans of paths that have ended and are to be sent", spans[0]);
            family(s, "path_spans_exported_total", "counter", "Spans sent to the receiver of paths, by whether it took them");
            sample(s, "path_spans_exported_total", "{result=\"sent\"}", spans[1]);
            sample(s, "path_spans_exported_total", "{result=\"failed\"}", spans[2]);
        }
        Jvm.write(s, "job_details_");
        return s.toString();
    }

    private long[] jobs(Kind kind, boolean backlog, String state) {
        return jobs.getOrDefault(List.of(kind, backlog, state), new long[2]);
    }

    private void waiting(StringBuilder s, String name, String state, int what) {
        for (Kind kind : QUESTIONS) {
            for (boolean backlog : new boolean[] {false, true}) sample(s, name, "{kind=\"" + kind.label + "\",backlog=\"" + backlog + "\"}", jobs(kind, backlog, state)[what]);
        }
    }

    private static void one(StringBuilder s, String name, String type, String help, double value) {
        family(s, name, type, help);
        sample(s, name, "", value);
    }

    private static void family(StringBuilder s, String name, String type, String help) {
        s.append("# HELP job_details_").append(name).append(' ').append(help).append(".\n# TYPE job_details_").append(name).append(' ').append(type).append('\n');
    }

    private static void sample(StringBuilder s, String name, String labels, double value) {
        s.append("job_details_").append(name).append(labels).append(String.format(Locale.ROOT, value == Math.rint(value) ? " %.0f\n" : " %.6f\n", value));
    }

    /** /metrics for Prometheus, /healthz for the kubelet. */
    void serve(int port) throws IOException {
        HttpServer http = HttpServer.create(new InetSocketAddress(port), 0);
        http.createContext("/", exchange -> {
            boolean health = exchange.getRequestURI().getPath().equals("/healthz");
            boolean well = !health || Pulse.allTurn();
            byte[] body = (health ? String.valueOf(well) : text()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            exchange.sendResponseHeaders(well ? 200 : 503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        http.start();
    }
}
