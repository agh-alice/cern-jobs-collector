import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * What is not in the database yet, in the order of arrival. A change leaves only when it has been committed, so whatever
 * becomes of the database, it stays at the head and is written again.
 *
 * The queue has an upper limit; beyond it the newest are dropped. The oldest are the ones that cannot be got again.
 */
final class Changes {
    static final class Change {
        final long job;
        final int statusId; // CERN's number of it, as it came
        final String status; // its name, as far as our library knows one
        final long time; // when it changed to it, MonALISA's clock, milliseconds
        final String host; // null: NO_SITE
        final long arrived = System.nanoTime(); // when it was heard, by the clock that only goes on
        /**
         * From the change until it was heard, milliseconds: by the clock of the day as it was then, and never below 0. Taken
         * here and not from `arrived` later, so that a clock that is set while the change waits does not reach it.
         */
        final int untilHeard;

        Change(long job, int statusId, String status, long time, String host) {
            this.job = job;
            this.statusId = statusId;
            this.status = status;
            this.time = time;
            this.host = host;
            untilHeard = (int) Math.max(0, Math.min(System.currentTimeMillis() - time, Integer.MAX_VALUE));
        }
    }

    private final ArrayDeque<Change> queue = new ArrayDeque<>();
    private final int most;
    private long dropped;
    private int wanted = Integer.MAX_VALUE; // somebody waits for this many

    Changes(int most) {
        this.most = most;
    }

    /** Never blocks but for a moment. */
    synchronized void add(Change change) {
        if (queue.size() >= most) {
            dropped++;
            return;
        }
        queue.add(change);
        if (queue.size() >= wanted) notifyAll();
    }

    /** The oldest, at most `n` of them. They stay until done. */
    synchronized List<Change> head(int n) {
        List<Change> first = new ArrayList<>(Math.min(n, queue.size()));
        for (Iterator<Change> i = queue.iterator(); i.hasNext() && first.size() < n;) first.add(i.next());
        return first;
    }

    /** The oldest `n` are in the database. */
    synchronized void done(int n) {
        for (int i = 0; i < n; i++) queue.poll();
    }

    /** Waits until `atLeast` wait, or `nanos` have passed. */
    synchronized void await(int atLeast, long nanos) throws InterruptedException {
        long end = System.nanoTime() + nanos;
        wanted = atLeast;
        for (long left; queue.size() < atLeast && (left = end - System.nanoTime()) > 0;) wait(Math.max(1, left / 1_000_000));
        wanted = Integer.MAX_VALUE;
    }

    synchronized int waiting() {
        return queue.size();
    }

    synchronized long dropped() {
        return dropped;
    }

    synchronized double oldestSeconds() {
        return queue.isEmpty() ? 0 : (System.nanoTime() - queue.peek().arrived) / 1e9;
    }
}
