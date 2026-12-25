import alien.taskQueue.JobStatus;

import lia.Monitor.monitor.AccountingResult;
import lia.Monitor.monitor.DataReceiver;
import lia.Monitor.monitor.ExtResult;
import lia.Monitor.monitor.MFarm;
import lia.Monitor.monitor.Result;
import lia.Monitor.monitor.eResult;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Takes the results of MonALISA and hands on the changes of status in them. The library's threads call it, so it never
 * blocks and never throws.
 *
 * A live result has both values, `jobID` and `statusID`. The history that a subscription gets first, at the start and
 * after every new proxy, has them apart: one result with the job, another with the status, with the same time and node
 * and nothing else that ties them. When several jobs changed on one node in the same millisecond, which status is whose
 * cannot be told. So halves are joined only where there is nothing to guess, and the rest is counted as ambiguous: a
 * wrong row would stay for ever.
 */
final class StatusStream implements DataReceiver {
    private static final long EARLIEST = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli();
    private static final long LARGEST_EXACT = 1L << 53; // a double above that may stand for another number
    private static final long DAY = 86_400_000;
    /** So long nothing more has come for a time and node, and there are as many jobs as statuses: they are all there. */
    private static final double QUIET = 3;
    /** So long a half waits for the other one. */
    private static final double ALONE = 30;
    /** A history has 5,000 of each. */
    private static final int MOST_HALVES = 100_000;

    /** What has come apart for one time and node. */
    private static final class Halves {
        final List<Long> jobs = new ArrayList<>(1);
        final List<String> statuses = new ArrayList<>(1);
        final long since = System.nanoTime();
        long latest = since;
    }

    private final Changes changes;
    private final CollectorMetrics metrics;
    private final int keepDays;
    private final Map<List<Object>, Halves> halves = new LinkedHashMap<>(); // by time and node
    private final Map<String, String> hosts = new HashMap<>(); // one object for each name, not one for each change
    private final AtomicLong results = new AtomicLong(); // usable ones, halves too
    private int held; // halves
    private int told; // of wrong values, in the log
    private volatile long heardAt = System.nanoTime();
    private volatile boolean closed;

    StatusStream(Changes changes, CollectorMetrics metrics, int keepDays) {
        this.changes = changes;
        this.metrics = metrics;
        this.keepDays = keepDays;
    }

    @Override
    public void addResult(Result r) {
        if (closed) return;
        try {
            take(r);
        } catch (RuntimeException e) {
            refuse("malformed", "a result that cannot be read: " + e);
        }
    }

    // Nothing else is asked for.

    @Override
    public void addResult(eResult r) {
    }

    @Override
    public void addResult(ExtResult r) {
    }

    @Override
    public void addResult(AccountingResult r) {
    }

    @Override
    public void updateConfig(MFarm farm) {
    }

    private void take(Result r) {
        Double job = null;
        Double status = null;
        for (int i = 0; i < r.param_name.length; i++) {
            if ("jobID".equals(r.param_name[i])) job = r.param[i];
            if ("statusID".equals(r.param_name[i])) status = r.param[i];
        }
        String wrong = null;
        if (job == null && status == null) wrong = "neither a job nor a status";
        else if (r.time < EARLIEST || r.time > System.currentTimeMillis() + 3_600_000) wrong = "the time " + r.time;
        else if (job != null && !(whole(job) && job > 0 && job <= LARGEST_EXACT)) wrong = "the job number " + job;
        else if (status != null && !(whole(status) && Math.abs(status) <= Integer.MAX_VALUE)) wrong = "the status " + status;
        if (wrong != null) {
            refuse("malformed", "a result with " + wrong);
            return;
        }
        heardAt = System.nanoTime();
        results.incrementAndGet();
        if (job != null && status != null) change(job.longValue(), name(status.intValue()), r.time, r.NodeName);
        else half(job, status, r.time, r.NodeName);
    }

    private static boolean whole(double value) {
        return Double.isFinite(value) && value == Math.rint(value);
    }

    private static String name(int number) {
        JobStatus status = JobStatus.getStatusByAlien(number);
        return status == null || status == JobStatus.ANY ? "UNKNOWN_" + number : status.name();
    }

    private void change(long job, String status, long time, String node) {
        if (keepDays > 0 && time < System.currentTimeMillis() - keepDays * DAY) {
            metrics.refused("too_old", 1); // or it would bring back a day that has been dropped
            return;
        }
        changes.add(new Changes.Change(job, status, time, host(node)));
        metrics.change(status);
    }

    private synchronized String host(String node) {
        if (node == null || node.isEmpty() || node.equals("NO_SITE")) return null;
        return hosts.size() < 100_000 ? hosts.computeIfAbsent(node, n -> n) : node;
    }

    private synchronized void half(Double job, Double status, long time, String node) {
        if (held >= MOST_HALVES) {
            metrics.refused("ambiguous", 1);
            return;
        }
        Halves h = halves.computeIfAbsent(Arrays.asList(time, node), key -> new Halves());
        if (job != null) h.jobs.add(job.longValue());
        else h.statuses.add(name(status.intValue()));
        h.latest = System.nanoTime();
        held++;
    }

    /**
     * Joins the halves that are complete, and gives up on those that have waited long enough. To be called often.
     *
     * @param all nothing more will come: decide about all of them
     */
    synchronized void settle(boolean all) {
        long now = System.nanoTime();
        for (Iterator<Map.Entry<List<Object>, Halves>> i = halves.entrySet().iterator(); i.hasNext();) {
            Map.Entry<List<Object>, Halves> entry = i.next();
            Halves h = entry.getValue();
            boolean paired = h.jobs.size() == h.statuses.size();
            if (!all && !(paired && now - h.latest >= Time.nanos(QUIET)) && now - h.since < Time.nanos(ALONE)) continue;
            i.remove();
            held -= h.jobs.size() + h.statuses.size();
            if (paired && (h.jobs.size() == 1 || Collections.frequency(h.statuses, h.statuses.get(0)) == h.statuses.size())) {
                for (long job : h.jobs) change(job, h.statuses.get(0), (Long) entry.getKey().get(0), (String) entry.getKey().get(1));
            } else {
                metrics.refused("ambiguous", Math.max(h.jobs.size(), h.statuses.size()));
            }
        }
    }

    private void refuse(String reason, String what) {
        metrics.refused(reason, 1);
        synchronized (this) {
            if (told++ < 10) Log.line("refused, %s: %s", reason, what);
        }
    }

    /** How many usable results have come, halves too. */
    long results() {
        return results.get();
    }

    /** Since the last of them, or since the start. */
    long silentNanos() {
        return System.nanoTime() - heardAt;
    }

    /** Whatever comes from now on is left out. */
    void close() {
        closed = true;
    }
}
