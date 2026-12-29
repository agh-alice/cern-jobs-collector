import alien.taskQueue.Job;
import alien.taskQueue.JobStatus;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.stream.Collectors;

/**
 * Writes the answers, in a thread of its own, so that no connection to CERN waits for the database. Whatever has arrived
 * during one write goes into the next: the slower the database, the larger the portions, not the longer the queue.
 *
 * An answer is written only during the lease in which it was asked for. Otherwise it is dropped, and whoever has the next
 * lease finds it missing and asks again: a status from before might replace what another fetcher has written since.
 */
final class Writer {
    private static final int LONGEST_QUEUE = 500;

    static final class Answer {
        final long lease; // see Brake.whichLease
        final Instant sent; // when the question left
        final Kind kind;
        final List<Work.Job> jobs;
        final Object[] row; // of a JDL or a trace; null: only the flag
        final Usage course; // of a trace: what goes into trace_usage; null: there is no row of trace, or that table is not kept
        final TraceText text; // of a trace: what goes into trace_text; null: there is no row of trace, or no text is kept
        final Map<Long, Job> known; // for a status

        Answer(long lease, Instant sent, Kind kind, List<Work.Job> jobs, Object[] row, Usage course, TraceText text, Map<Long, Job> known) {
            this.lease = lease;
            this.sent = sent;
            this.kind = kind;
            this.jobs = jobs;
            this.row = row;
            this.course = course;
            this.text = text;
            this.known = known;
        }
    }

    private final BlockingQueue<Answer> answers = new ArrayBlockingQueue<>(LONGEST_QUEUE);
    private final Landing db;
    private final Work work;
    private final Brake brake;
    private final Metrics metrics;

    Writer(Landing db, Work work, Brake brake, Metrics metrics) {
        this.db = db;
        this.work = work;
        this.brake = brake;
        this.metrics = metrics;
    }

    void write(Answer answer) throws InterruptedException {
        Pulse.put(answers, answer);
    }

    int waiting() {
        return answers.size();
    }

    /** Never returns. */
    void run() throws InterruptedException {
        try {
            for (List<Answer> some = new ArrayList<>();; some.clear()) {
                some.add(Pulse.take(answers));
                answers.drainTo(some);
                long lease = brake.whichLease();
                List<Answer> dropped = some.stream().filter(a -> a.lease != lease).collect(Collectors.toList());
                some.removeAll(dropped);
                try {
                    db.writeWhile(() -> lease != 0 && brake.whichLease() == lease);
                    details(Kind.JDL, false, some);
                    details(Kind.TRACE, false, some);
                    details(Kind.TRACE, true, some);
                    statuses(some);
                } catch (Landing.Dropped e) {
                    dropped.addAll(some); // Work knows which of them are written
                }
                int jobs = 0;
                for (Answer a : dropped) jobs += work.dropped(a.jobs);
                if (jobs > 0) Log.line("the lease has ended: the answers about %d jobs are not written, they will be asked about again", jobs);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e); // the database refuses even a flag: ends the program, see Fetcher.main
        }
    }

    /** Of two answers about one job, which can overtake each other, the one to the question that was sent later. */
    static Map<Long, Answer> latest(List<Answer> answers) {
        Map<Long, Answer> latest = new LinkedHashMap<>();
        for (Answer a : answers) latest.merge(a.jobs.get(0).id, a, (one, other) -> other.sent.isBefore(one.sent) ? one : other);
        return latest;
    }

    /** @param reread of jobs that have had a trace already: written by themselves, so that what came of them can be counted */
    private void details(Kind kind, boolean reread, List<Answer> some) throws SQLException, InterruptedException, Landing.Dropped {
        List<Answer> these = some.stream().filter(a -> a.kind == kind && a.jobs.get(0).reread == reread).collect(Collectors.toList());
        if (these.isEmpty()) return;
        Map<Long, Object[]> rows = new LinkedHashMap<>();
        Map<Long, Instant> sent = new HashMap<>();
        Map<Long, Usage> courses = new HashMap<>();
        Map<Long, TraceText> texts = new HashMap<>();
        latest(these).forEach((job, a) -> {
            rows.put(job, a.row);
            sent.put(job, a.sent);
            if (a.course != null) courses.put(job, a.course);
            if (a.text != null) texts.put(job, a.text);
        });
        Set<Long> refused = new HashSet<>(); // of those read again: they keep their old row, and are not asked about any more
        int written = db.writeDetails(kind, rows, sent, courses, texts, reread ? refused::add : null);
        if (reread) metrics.readAgain(written, rows.size() - written - refused.size(), refused.size());
        if (kind == Kind.TRACE) metrics.withoutAnEnd(rows.entrySet().stream()
                .filter(row -> row.getValue() != null && !refused.contains(row.getKey()) && Rows.withoutAnEnd(row.getValue())).count());
        for (Answer a : these) {
            if (refused.contains(a.jobs.get(0).id)) work.giveUp(a.jobs.get(0));
            else work.written(a.jobs.get(0));
        }
    }

    private void statuses(List<Answer> some) throws InterruptedException, Landing.Dropped {
        for (Answer a : some) {
            if (a.kind != Kind.STATUS) continue;
            try {
                db.writeStatuses(a.known.values(), a.sent);
            } catch (SQLException e) {
                Log.line("the database refuses the status of one of %d jobs, asking again in parts: %s", a.jobs.size(), Landing.said(e));
                work.inVain(a.jobs, true);
                continue;
            }
            for (Work.Job job : a.jobs) {
                JobStatus now = a.known.get(job.id).status();
                work.status(job, JobStatus.finalStates().contains(now), now == JobStatus.DONE);
            }
        }
    }
}
