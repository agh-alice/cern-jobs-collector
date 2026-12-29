import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * What to ask next.
 *
 * The database is the only list of what is missing: every few seconds it is read again, and what it does
 * not name any more is forgotten here. So nothing gets lost in a restart or a failover, and this class only
 * remembers what has been tried, and when to try again.
 *
 * There can be millions of jobs, and passing them all takes up to a second. Meanwhile no connection may have to wait. So the
 * maps belong to the one thread that looks (found, foundAll, lineUp, summary), which passes them without the lock, and the
 * lock is only for what has become of a job, and for the lines.
 */
final class Work {
    static final int BATCH = 500;
    static final int TRIES = 5;
    /** So many questions in a row are cut into parts when they fail. After that it is not one of the jobs. */
    private static final int IN_PARTS = 10;
    private static final int LINE = 20_000;

    static final class Job {
        final long id;
        final boolean backlog;
        final long since;
        final boolean wantsTrace;
        final boolean reread; // has a trace, which is asked for once more, see Missing
        private final boolean old; // one of those from before trace_read_at
        private final long rank; // in its group of Best, the highest first: the number, or of the old ones the seconds without a report
        // volatile: read without the lock, when all jobs are passed
        volatile Kind next;
        volatile long due;
        volatile boolean asked;
        volatile boolean over; // written, or given up
        long overSince;
        long seen; // the last look that has named it
        volatile int part = BATCH; // with how many others it may be asked about, see inVain
        volatile int vain; // questions about what is next without a useful answer; those in parts left out
        volatile int tries; // those of them that count, see inVain
        volatile int goesOn;
        volatile boolean ended; // its status, read after its last report, is a final one
        long usefulThen;

        Job(long id, Missing missing, boolean backlog, long since, long due, int seconds) {
            this.id = id;
            this.next = missing.first;
            this.wantsTrace = missing.wantsTrace;
            this.reread = missing.reread;
            this.old = missing.old;
            this.rank = old ? seconds : id;
            this.backlog = backlog;
            this.since = since;
            this.due = due;
        }

        boolean isDue(long now) {
            return !asked && !over && due - now <= 0;
        }

        boolean givenUp() {
            return over && tries >= TRIES;
        }

        /**
         * Whether a trace of it without an end is to be taken as it is (Rows): the job has ended by its status, and four tries
         * that count have failed, so that the next is the last that can give it up. That one comes an hour and more after the
         * first, in which an end that is only late has had its time.
         */
        boolean takenAsItIs() {
            return ended && tries >= TRIES - 1;
        }

        /**
         * For its path: seconds it has waited for its first question, for the one about its trace since it has ended, else since it
         * was first seen or last reported; as summary counts it. -1 where it has been asked about before, or lacks nothing and is
         * only checked (Missing).
         */
        double unasked(long now) {
            if (vain != 0 || goesOn != 0 || next == Kind.STATUS && !wantsTrace) return -1;
            return (now - (next == Kind.TRACE ? due : since)) / 1e9;
        }
    }

    /**
     * The jobs one query finds, and what has become of them.
     *
     * Those with their trace (wantsTrace is false, but they are asked about) lack nothing. They have failed, and are only
     * checked, because JAliEn lets anybody start any job again, whatever its state (TaskQueueUtils.resubmitJob). That is rare,
     * and shows: the job reports again. So they are asked about an hour after their last report, then after 2, 4, 8 hours
     * more; and from the beginning when they have reported again. 1% did, of 50,000 on 2026-12-23.
     *
     * Some have their trace, and it is read once more (reread): those that have reported since it was asked for
     * (trace_read_at), and have run again or reported late, and the rows from before that column was there, whose last report
     * is long after their trace's end (old). As of a job without one, first the status and then, once that is a final one, the
     * trace: a job that runs again reports when it starts, and is then silent like one that has ended. The old ones come behind
     * all others, the longest silent first, because CERN keeps a trace for five days only. None of them is in a hurry, so all
     * count as backlog.
     */
    static final class Missing {
        private final Kind first;
        private final boolean wantsTrace;
        private final long freshFor;
        private final boolean reread;
        private final boolean old;
        private final Map<Long, Job> jobs = new HashMap<>();
        private boolean known;

        /** @param freshFor seconds after which a job counts as backlog; 0: whatever the first look finds is backlog */
        Missing(Kind first, boolean wantsTrace, double freshFor) {
            this(first, wantsTrace, freshFor, false, false);
        }

        private Missing(Kind first, boolean wantsTrace, double freshFor, boolean reread, boolean old) {
            this.first = first;
            this.wantsTrace = wantsTrace;
            this.freshFor = Time.nanos(freshFor);
            this.reread = reread;
            this.old = old;
        }

        /** Jobs that have their trace, which is asked for once more. */
        static Missing reread() {
            return new Missing(Kind.STATUS, true, 0, true, false);
        }

        /** The same of the rows from before trace_read_at. */
        static Missing old() {
            return new Missing(Kind.STATUS, true, 0, true, true);
        }

        boolean onlyChecks() {
            return first == Kind.STATUS && !wantsTrace;
        }
    }

    /**
     * Of all jobs offered the first LINE: those that have just ended first, then new ones, then the rest, always the newest first;
     * and last the old ones whose trace is read once more, the longest silent first.
     */
    private static final class Best {
        private static final class Place {
            final long number; // of its own, because what it is made from can change meanwhile
            final Job job;

            Place(long number, Job job) {
                this.number = number;
                this.job = job;
            }
        }

        private final PriorityQueue<Place> places = new PriorityQueue<>(Comparator.comparingLong((Place p) -> p.number).reversed()); // the last one on top

        /** @param before what comes before all that: smaller first */
        void offer(Job job, Kind next, int before) {
            long number = before * 4L + (job.old ? 3 : job.backlog ? 2 : next == Kind.TRACE ? 0 : 1);
            number = (number << 48) - job.rank;
            if (places.size() == LINE) {
                if (number >= places.peek().number) return;
                places.poll();
            }
            places.add(new Place(number, job));
        }

        Deque<Job> inOrder() {
            Deque<Job> line = new ArrayDeque<>(places.size() + 1);
            while (!places.isEmpty()) line.addFirst(places.poll().job);
            return line;
        }
    }

    private final double runningAsk; // seconds until a job that has been seen to run is asked about again; 0: ever longer
    private final List<Missing> all;
    private final Map<Kind, Long> useful = new EnumMap<>(Kind.class);
    private Deque<Job> line = new ArrayDeque<>();
    private Deque<Job> statusLine = new ArrayDeque<>(); // jobs that lack a trace
    private Deque<Job> checkLine = new ArrayDeque<>(); // jobs that lack nothing
    private long lastStatuses = System.nanoTime() - Time.nanos(15);
    private int failedTogether; // status questions in a row

    Work(Missing... all) {
        this(0, all);
    }

    Work(double runningAsk, Missing... all) {
        this.runningAsk = runningAsk;
        this.all = Arrays.asList(all);
    }

    /** A look at the database, begun at `began`, names this job, which has been waiting for so many seconds. */
    void found(Missing missing, long began, long id, int seconds, boolean ended) {
        Job job = missing.jobs.get(id);
        long waited = Math.min(seconds, 5 * 86_400) * 1_000_000_000L; // no look goes further back
        long since = began - waited;
        // Looks find a job only when it has been silent for five minutes: a later report is at least that much later. (The
        // seconds are whole ones, hence one more than half of that.) What was found out and waited for is then of no use any
        // more: it begins anew, but not while a question is under way: the two answers could overtake each other. Mostly a
        // look has seen the report before the job was silent again, and forgotten the job; not when no look ran meanwhile.
        boolean again = (missing.first == Kind.STATUS || missing.reread) && job != null && !job.asked && since - job.since > Time.nanos(150) + 1_000_000_000L;
        if (job == null || again || job.over && lost(job, began)) {
            boolean backlog = missing.reread || (missing.freshFor > 0 ? waited > missing.freshFor : !missing.known);
            job = new Job(id, missing, backlog, since, missing.onlyChecks() ? since + Time.nanos(3600) : began, seconds);
            missing.jobs.put(id, job);
        }
        if (ended) job.ended = true; // what the database says; an answer about its status says more (status)
        job.seen = began;
    }

    /** Written before that look and still missing: a failover has lost it. */
    private synchronized boolean lost(Job job, long began) {
        return job.over && !job.givenUp() && job.overSince - began < 0;
    }

    /** That look is complete: what it has not named is not missing any more. */
    void foundAll(Missing missing, long began) {
        missing.jobs.values().removeIf(job -> job.seen != began);
        missing.known = true;
    }

    /**
     * Puts everything that is due into line. While this makes the new lines, the others go on taking jobs from the old ones. So
     * a place in a line is a proposal, and whoever takes a job looks again whether it still holds: ready().
     */
    void lineUp() {
        long now = System.nanoTime();
        Best due = new Best();
        Best statuses = new Best();
        Best checks = new Best();
        for (Missing missing : all) {
            for (Job job : missing.jobs.values()) {
                if (!job.isDue(now)) continue;
                Kind next = job.next;
                if (next == Kind.STATUS) (job.wantsTrace ? statuses : checks).offer(job, next, job.part);
                else due.offer(job, next, 0);
            }
        }
        Deque<Job> newLine = due.inOrder();
        Deque<Job> newStatusLine = statuses.inOrder();
        Deque<Job> newCheckLine = checks.inOrder();
        synchronized (this) {
            line = newLine;
            statusLine = newStatusLine;
            checkLine = newCheckLine;
            notifyAll();
        }
    }

    /** Whether there is a job in front that may be asked about; those that have been, or have moved on, since the line was made are dropped. */
    private static boolean ready(Deque<Job> line, boolean status, long now) {
        for (Job job; (job = line.peek()) != null; line.poll()) if (job.isDue(now) && (job.next == Kind.STATUS) == status) return true;
        return false;
    }

    /** Nothing more is handed out until the next lineUp. */
    synchronized void stop() {
        line.clear();
        statusLine.clear();
        checkLine.clear();
    }

    /** The next question: one job, or up to 500 whose status is asked for together. Null if there is none at the moment. */
    synchronized List<Job> next() throws InterruptedException {
        long now = System.nanoTime();
        List<Job> question = new ArrayList<>();
        int part = ready(statusLine, true, now) ? statusLine.peek().part : ready(checkLine, true, now) ? checkLine.peek().part : 0;
        // 500 jobs are work for CERN's database, 0.15 to 0.24 s (2026-12-23). While jobs that lack something fill a question, it
        // gets one every 2 seconds, a tenth of its time: 250 jobs a second, four times as many as can get their two other
        // questions meanwhile, at 120 requests a second, the mean. While these questions keep failing, it is every 15 seconds.
        double pause = failedTogether > IN_PARTS ? 15 : statusLine.size() >= BATCH ? 2 : statusLine.size() + checkLine.size() >= BATCH ? 5 : 15;
        if (part > 0 && (part < BATCH || now - lastStatuses >= Time.nanos(pause))) {
            for (Deque<Job> from : List.of(statusLine, checkLine)) { // those that lack nothing only fill it up
                while (question.size() < part && ready(from, true, now) && from.peek().part == part) question.add(from.poll());
            }
            if (part == BATCH) lastStatuses = now;
        } else if (ready(line, false, now)) {
            question.add(line.poll());
        }
        for (Job job : question) job.asked = true;
        if (!question.isEmpty()) return question;
        wait(100); // for the next lineUp, or until it is time to ask about the status again
        return null;
    }

    /** The answer about these was not written, for those where nothing has come of it. @return how many that are */
    synchronized int dropped(Collection<Job> question) {
        int dropped = 0;
        for (Job job : question) {
            if (!job.asked) continue;
            job.asked = false;
            dropped++;
        }
        return dropped;
    }

    /** Nothing more is asked about it, until it reports again or the next start. */
    synchronized void giveUp(Job job) {
        job.asked = false;
        job.over = true;
        job.tries = TRIES;
    }

    /** Its row is written. */
    synchronized void written(Job job) {
        useful.merge(job.next, 1L, Long::sum);
        job.asked = false;
        job.over = true;
        job.overSince = System.nanoTime();
        job.tries = 0; // over with tries left means written, see givenUp
    }

    /**
     * Its status is written. If it has ended, the trace is next. If not, its status is asked for again after 1, 2, 4 minutes
     * and so on, then every hour, or after runningAsk where that is set; if it is only checked, see Missing. With runningAsk
     * the look for jobs without a trace leaves it out meanwhile (Fetcher), so that it is forgotten here and comes back as new;
     * the wait holds until then, however late that look comes.
     */
    synchronized void status(Job job, boolean ended, boolean done) {
        job.ended = ended;
        if (ended && job.wantsTrace) {
            traceNext(job);
        } else if (done) {
            written(job);
        } else {
            job.asked = false;
            job.tries = 0;
            job.vain = 0;
            job.part = BATCH;
            double seconds = 60 * (job.wantsTrace ? Math.min(60, Math.pow(2, job.goesOn)) : 120 * Math.pow(2, job.goesOn));
            if (job.wantsTrace && runningAsk > 0) seconds = runningAsk;
            job.goesOn++;
            job.due = System.nanoTime() + Time.nanos(seconds);
        }
        useful.merge(Kind.STATUS, 1L, Long::sum);
        failedTogether = 0;
    }

    private static void traceNext(Job job) {
        job.next = Kind.TRACE;
        job.asked = false;
        job.tries = 0;
        job.vain = 0;
        job.goesOn = 0;
        job.usefulThen = 0;
        job.due = System.nanoTime();
    }

    /** CERN does not list these any more. What they have left is a trace, and that says itself whether they have ended. */
    synchronized void notListed(Collection<Job> jobs) {
        for (Job job : jobs) {
            if (job.wantsTrace) traceNext(job);
            else inVain(List.of(job), false);
        }
    }

    /**
     * No answer, or none of any use. Asked again after 10 seconds, 80 seconds, 11 minutes and then every hour,
     * and given up after five tries. But a try counts only if there has been a useful answer since the last one, to a
     * question of this kind: when CERN is out of order, that is not the job's fault, and it is asked again after 80 seconds,
     * then twice as long, and so on up to 10 minutes.
     *
     * One job with an answer nobody can read spoils it for all that were asked about with it. So these are
     * asked about again at once, in parts of a fifth, which finds it in four steps, and does not count as a try; unless
     * questions about the status keep failing, whoever they are about.
     *
     * After five tries for its status, a job goes on to its trace, which also says whether it has ended. So that this also
     * happens when CERN answers everything but questions about the status, any useful answer counts here.
     *
     * @param question the jobs that were asked about together
     * @param oneOfThem whether one of them may be the reason; false: CERN has answered, but without any of them
     * @return the number of jobs given up
     */
    synchronized int inVain(Collection<Job> question, boolean oneOfThem) {
        int givenUp = 0;
        boolean inParts = oneOfThem && question.size() > 1 && ++failedTogether <= IN_PARTS;
        long ofAnyKind = useful.values().stream().mapToLong(n -> n).sum();
        for (Job job : question) {
            job.asked = false;
            if (inParts) {
                job.part = Math.max(1, question.size() / 5);
                job.due = System.nanoTime();
                continue;
            }
            if (failedTogether > IN_PARTS) job.part = BATCH; // cutting up has not helped, so no small questions either
            boolean onlyStatus = job.next == Kind.STATUS && job.wantsTrace;
            long now = onlyStatus ? ofAnyKind : useful.getOrDefault(job.next, 0L);
            boolean counts = now > job.usefulThen || onlyStatus && !oneOfThem; // the latter: CERN did answer
            job.vain++;
            if (counts) job.tries++;
            job.usefulThen = now;
            job.due = System.nanoTime() + Time.nanos(counts ? Math.min(3600, 10 * Math.pow(8, job.tries - 1)) : Math.min(600, 40 * Math.pow(2, job.vain)));
            if (job.tries < TRIES) continue;
            if (onlyStatus) {
                traceNext(job);
            } else {
                job.over = true;
                givenUp++;
            }
        }
        return givenUp;
    }

    static final String WAITING = "waiting"; // for their turn, or for the answer
    static final String LATER = "later"; // asked about before, and not due yet: they still run, or the answer was of no use
    static final String GIVEN_UP = "given up";

    /**
     * Jobs without all their details: {kind, backlog, one of the above} to {how many, how long the oldest has waited, in
     * seconds, without having been asked about even once}. A job waits for the question about its JDL since it was first
     * seen here, for the one about its status since its last report, and for the one about its trace since CERN has said that
     * it has ended. Those that have their details, and are only checked for a second start, do not count; those whose trace
     * is read once more do, as the one they have may be of an earlier run.
     */
    Map<List<Object>, long[]> summary() {
        Map<List<Object>, long[]> summary = new HashMap<>();
        long now = System.nanoTime();
        for (Missing missing : all) {
            for (Job job : missing.jobs.values()) {
                Kind next = job.next;
                boolean givenUp = job.givenUp();
                if (job.over && !givenUp || next == Kind.STATUS && !job.wantsTrace) continue;
                String state = givenUp ? GIVEN_UP : job.asked || job.due - now <= 0 ? WAITING : LATER;
                long[] s = summary.computeIfAbsent(Arrays.asList(next, job.backlog, state), k -> new long[2]);
                s[0]++;
                if (!job.asked && job.vain == 0 && job.goesOn == 0) s[1] = Math.max(s[1], (now - (next == Kind.TRACE ? job.due : job.since)) / 1_000_000_000L);
            }
        }
        return summary;
    }
}
