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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Takes the results of MonALISA and hands on the changes of status in them. The library's threads call it, so it never
 * blocks and never throws.
 *
 * A live result has both values, `jobID` and `statusID`. The history that a subscription gets first, at the start and
 * after every new proxy, has them apart: one result with the job, another with the status, with the same time, node and
 * farm and nothing else that ties them. So halves are joined only once the whole past is there, and only where one job
 * and one status have the same three. The rest is counted as ambiguous, and so is the oldest millisecond of a past: there
 * its 5,000 are cut off, and a job could meet another one's status. A wrong row would stay for ever.
 */
final class StatusStream implements DataReceiver {
    private static final long EARLIEST = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli();
    private static final long LARGEST_EXACT = 1L << 53; // a double above that may stand for another number
    private static final long DAY = 86_400_000;
    /** So long no half has come: the past is there. */
    private static final double QUIET = 3;
    /** Nor is it waited for longer than this, from its first half. */
    private static final double LONGEST = 30;
    /** A history has 5,000 of each. */
    private static final int MOST_HALVES = 100_000;

    /** What has come apart for one time, node and farm. */
    private static final class Halves {
        final List<Long> jobs = new ArrayList<>(1);
        final List<Integer> statuses = new ArrayList<>(1);
        boolean refused; // one of its halves found no room: what is here cannot be trusted
    }

    private final Changes changes;
    private final CollectorMetrics metrics;
    private final int keepDays;
    private final Map<List<Object>, Halves> halves = new LinkedHashMap<>(); // by time, node and farm
    private final Map<String, String> hosts = new HashMap<>(); // one object for each name, not one for each change
    private final AtomicLong results = new AtomicLong(); // usable ones, halves too
    private int held; // halves
    private long pastBegan; // System.nanoTime of the first half of the past that is arriving
    private long pastLatest; // and of the latest one
    private long pastOldest; // the oldest time among them, milliseconds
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

    private synchronized void take(Result r) {
        if (closed) return;
        if (!MonalisaSource.CLUSTER.equals(r.ClusterName)) {
            metrics.refused("other_cluster", 1);
            return;
        }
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
        if (job != null && status != null) change(job.longValue(), status.intValue(), r.time, r.NodeName);
        else half(job, status, r);
    }

    private static boolean whole(double value) {
        return Double.isFinite(value) && value == Math.rint(value);
    }

    private static String name(int number) {
        JobStatus status = JobStatus.getStatusByAlien(number);
        return status == null || status == JobStatus.ANY ? "UNKNOWN_" + number : status.name();
    }

    private void change(long job, int statusId, long time, String node) {
        if (keepDays > 0 && time < System.currentTimeMillis() - keepDays * DAY) {
            metrics.refused("too_old", 1); // or it would bring back a day that has been dropped
            return;
        }
        String status = name(statusId);
        changes.add(new Changes.Change(job, statusId, status, time, host(node)));
        metrics.change(status);
    }

    private String host(String node) {
        if (node == null || node.isEmpty() || node.equals("NO_SITE")) return null;
        return hosts.size() < 100_000 ? hosts.computeIfAbsent(node, n -> n) : node;
    }

    private void half(Double job, Double status, Result r) {
        long now = System.nanoTime();
        if (halves.isEmpty()) {
            pastBegan = now;
            pastOldest = r.time;
        }
        pastLatest = now;
        pastOldest = Math.min(pastOldest, r.time);
        Halves h = halves.computeIfAbsent(Arrays.asList(r.time, r.NodeName, r.FarmName), key -> new Halves());
        if (held >= MOST_HALVES) {
            h.refused = true;
            metrics.refused("ambiguous", 1);
            return;
        }
        if (job != null) h.jobs.add(job.longValue());
        else h.statuses.add(status.intValue());
        held++;
    }

    /**
     * Joins the halves of a past once it is all there. To be called often.
     *
     * @param last nothing more will come: what is not all there by now is not joined
     */
    synchronized void settle(boolean last) {
        if (halves.isEmpty()) return;
        long now = System.nanoTime();
        boolean complete = now - pastLatest >= Time.nanos(QUIET) || now - pastBegan >= Time.nanos(LONGEST);
        if (!complete && !last) return;
        halves.forEach((key, h) -> {
            long time = (Long) key.get(0);
            if (complete && !h.refused && h.jobs.size() == 1 && h.statuses.size() == 1 && time != pastOldest) {
                change(h.jobs.get(0), h.statuses.get(0), time, (String) key.get(1));
            } else {
                metrics.refused("ambiguous", Math.max(h.jobs.size(), h.statuses.size()));
            }
        });
        halves.clear();
        held = 0;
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

    /** Whatever comes from now on is left out: once this returns, nothing is being taken either. */
    synchronized void close() {
        closed = true;
    }
}
