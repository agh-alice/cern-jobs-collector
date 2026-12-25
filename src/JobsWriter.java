import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.List;

/**
 * Writes the changes into the table, in a thread of its own, oldest first. Whatever the database does, it tries again, for
 * ever: the collector inherited from 2022 stops after one refused login.
 *
 * A change leaves the queue when it is committed. What was committed in the last minute is written once more after the
 * connection has broken: an asynchronous replica that takes over may not have had it yet. A repeat changes nothing.
 */
final class JobsWriter {
    private static final int BATCH = 5000;
    private static final double EVERY = 1;
    private static final double LONGEST_WAIT = 10;
    private static final double REMEMBER = 60;
    /** So that `/readyz` knows about the database also when nothing is to be written. */
    private static final double CHECK = 10;
    private static final double DROP = 3600;

    private static final class Written {
        final List<Changes.Change> changes;
        final long at = System.nanoTime();

        Written(List<Changes.Change> changes) {
            this.changes = changes;
        }
    }

    private final Changes changes;
    private final JobStatusTable table;
    private final CollectorMetrics metrics;
    private final int keepDays;
    private final ArrayDeque<Written> recent = new ArrayDeque<>();
    private long reached = System.nanoTime() - Time.nanos(CHECK);
    private long dropAt = System.nanoTime();

    JobsWriter(Changes changes, JobStatusTable table, CollectorMetrics metrics, int keepDays) {
        this.changes = changes;
        this.table = table;
        this.metrics = metrics;
        this.keepDays = keepDays;
    }

    /** Never returns. */
    void run() throws InterruptedException {
        boolean broke = false;
        String said = "";
        for (double wait = 1;;) {
            Pulse.beat();
            try {
                if (broke) writeAgain();
                broke = false;
                List<Changes.Change> batch = changes.head(BATCH);
                if (!batch.isEmpty()) {
                    write(batch, true);
                    changes.done(batch.size());
                } else if (System.nanoTime() - reached >= Time.nanos(CHECK)) {
                    table.check();
                    reached();
                }
                if (keepDays > 0 && System.nanoTime() - dropAt >= 0) {
                    metrics.partitionsDropped(table.dropOlderThan(keepDays));
                    dropAt = System.nanoTime() + Time.nanos(DROP);
                }
                if (!said.isEmpty()) Log.line("the database takes rows again");
                said = "";
                wait = 1;
                // A full batch means there is more: at once.
                if (batch.size() < BATCH) changes.await(BATCH, Time.nanos(EVERY));
            } catch (SQLException e) {
                table.close();
                broke = true;
                metrics.writeFailed();
                if (!String.valueOf(e.getMessage()).equals(said)) {
                    said = String.valueOf(e.getMessage());
                    Log.line("the database takes no rows, trying again: %s", said);
                }
                Pulse.sleep(Time.nanos(wait));
                wait = Math.min(LONGEST_WAIT, wait * 2);
            }
        }
    }

    private void reached() {
        reached = System.nanoTime();
        metrics.reached();
    }

    private void writeAgain() throws SQLException {
        for (Written w : recent) write(w.changes, false);
    }

    /**
     * Writes a batch. If the database refuses a row for what is in it, the batch is halved until that one is found; the
     * others are written, and that one is counted.
     */
    private void write(List<Changes.Change> batch, boolean first) throws SQLException {
        // Many batches follow one another after a break, or in the search for a refused row: none of that is hanging.
        Pulse.beat();
        table.prepare(batch);
        long began = System.nanoTime();
        try {
            long[] added = table.write(batch);
            reached();
            metrics.wrote((System.nanoTime() - began) / 1e9, added, batch.size() - added.length);
            if (first) remember(batch);
        } catch (SQLException e) {
            if (!refusesTheRow(e)) throw e;
            if (batch.size() > 1) {
                write(batch.subList(0, batch.size() / 2), first);
                write(batch.subList(batch.size() / 2, batch.size()), first);
                return;
            }
            Log.line("the database refuses a change of job %d: %s", batch.get(0).job, e.getMessage());
            if (first) metrics.refused("by_database", 1);
        }
    }

    private void remember(List<Changes.Change> batch) {
        recent.add(new Written(List.copyOf(batch)));
        while (!recent.isEmpty() && System.nanoTime() - recent.peek().at > Time.nanos(REMEMBER)) recent.poll();
    }

    /** Bad or too much data, or a constraint: another try would end the same way. */
    private static boolean refusesTheRow(SQLException e) {
        String state = String.valueOf(e.getSQLState());
        return state.startsWith("22") || state.startsWith("23") || state.startsWith("54");
    }
}
