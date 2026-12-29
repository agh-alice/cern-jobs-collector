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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Takes the results of MonALISA and hands on the changes of status in them. The library's threads call it, so it never
 * blocks and never throws.
 *
 * A live result has both values, `jobID` and `statusID`. The history that a subscription gets first, at the start and
 * after every new proxy, has them apart: one result with the job, another with the status, with the same time, node and
 * farm and nothing else that ties them. So halves are joined only once the whole past is there, and only where there are
 * as many jobs as statuses with the same three, and all the statuses are one: a master job that is split gives many
 * parts one status in one millisecond. The rest is counted as ambiguous, and so is the oldest millisecond of a past:
 * there its 5,000 are cut off, and a job could meet another one's status. A wrong row would stay for ever. The jobs of
 * what is ambiguous are handed on, to be looked for in the table.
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
    private final LongSupplier table; // its newest change, milliseconds; -1 before the first answer
    private final Consumer<List<long[]>> unnamed; // job and time of what could not be joined
    private final Map<List<Object>, Halves> halves = new LinkedHashMap<>(); // by time, node and farm
    private final Map<String, String> hosts = new HashMap<>(); // one object for each name, not one for each change
    private final AtomicLong heard = new AtomicLong(); // whole results newer than all before
    private long newest; // the time of the newest change received, milliseconds
    private long tableBefore; // the table's newest when a past began to arrive
    private long receivedBefore; // and ours
    private long unchecked; // the oldest time of a past whose gap is not yet looked for, or 0
    private int held; // halves
    private long pastBegan; // System.nanoTime of the first half of the past that is arriving
    private long pastLatest; // and of the latest one
    private long pastOldest; // the oldest time among them, milliseconds
    private int told; // of wrong values, in the log
    private volatile long heardAt = System.nanoTime();
    private volatile boolean closed;

    StatusStream(Changes changes, CollectorMetrics metrics, int keepDays, LongSupplier table, Consumer<List<long[]>> unnamed) {
        this.changes = changes;
        this.metrics = metrics;
        this.keepDays = keepDays;
        this.table = table;
        this.unnamed = unnamed;
    }

    @Override
    public void addResult(Result r) {
        try {
            take(r);
        } catch (Throwable e) {
            // The library's thread would swallow it: what is this bad ends the program.
            if (e instanceof Error) {
                try {
                    Log.line("ending: %s", Log.way(e));
                } finally {
                    Runtime.getRuntime().halt(1);
                }
            }
            refuse("malformed", "a result that cannot be read: " + Log.sort(e));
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
        if (job == null || status == null) {
            half(job, status, r);
            return;
        }
        // Only a change newer than all before is a sign that we hear: the past that comes with a new proxy is not.
        if (r.time > newest) {
            heardAt = System.nanoTime();
            heard.incrementAndGet();
            metrics.heardNew();
        }
        change(job.longValue(), status.intValue(), r.time, r.NodeName);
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
        // A clock far ahead must not make everything after it look old.
        newest = Math.max(newest, Math.min(time, System.currentTimeMillis()));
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
            tableBefore = table.getAsLong();
            receivedBefore = newest;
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
        List<long[]> lost = new ArrayList<>();
        long joined = 0;
        for (Map.Entry<List<Object>, Halves> one : halves.entrySet()) {
            List<Object> key = one.getKey();
            Halves h = one.getValue();
            long time = (Long) key.get(0);
            if (complete && !h.refused && time != pastOldest && oneStatus(h)) {
                for (long job : h.jobs) change(job, h.statuses.get(0), time, (String) key.get(1));
                joined += h.jobs.size();
            } else {
                metrics.refused("ambiguous", Math.max(h.jobs.size(), h.statuses.size()));
                if (keepDays == 0 || time >= System.currentTimeMillis() - keepDays * DAY) for (long job : h.jobs) lost.add(new long[] {job, time});
            }
        }
        metrics.pastJoined(joined);
        if (!lost.isEmpty()) unnamed.accept(lost);
        halves.clear();
        held = 0;
        unchecked = pastOldest;
        checkGap();
    }

    /** As many jobs as statuses, and one status: nothing to guess, whichever job is whose. */
    private static boolean oneStatus(Halves h) {
        return !h.jobs.isEmpty() && h.jobs.size() == h.statuses.size() && Collections.frequency(h.statuses, h.statuses.get(0)) == h.statuses.size();
    }

    /**
     * A past that begins after the newest change that was there before it: what happened in between is lost, and nothing
     * else would tell. To be called often: at the first start the table may not have answered yet.
     */
    synchronized void checkGap() {
        if (unchecked == 0) return;
        // The writer asks before it writes anything, so the first answer says what was there before this past.
        long was = tableBefore >= 0 ? tableBefore : table.getAsLong();
        if (was < 0) return;
        long before = Math.max(was, receivedBefore);
        if (before > 0 && unchecked > before) {
            metrics.gap((unchecked - before) / 1000.0);
            Log.line("what happened from %s to %s is lost: the past does not reach back over the break", Instant.ofEpochMilli(before), Instant.ofEpochMilli(unchecked));
        }
        unchecked = 0;
    }

    private void refuse(String reason, String what) {
        metrics.refused(reason, 1);
        synchronized (this) {
            if (told++ < 10) Log.line("refused, %s: %s", reason, what);
        }
    }

    /** How many whole results have come that were newer than all before them. */
    long heard() {
        return heard.get();
    }

    /** The time of the newest change received, milliseconds; 0 if none. */
    synchronized long newestHeard() {
        return newest;
    }

    /** Since the last of those, or since the start. */
    long silentNanos() {
        return System.nanoTime() - heardAt;
    }

    /** Whatever comes from now on is left out: once this returns, nothing is being taken either. */
    synchronized void close() {
        closed = true;
    }
}
