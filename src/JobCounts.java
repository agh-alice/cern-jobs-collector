import lia.Monitor.monitor.AccountingResult;
import lia.Monitor.monitor.DataReceiver;
import lia.Monitor.monitor.ExtResult;
import lia.Monitor.monitor.MFarm;
import lia.Monitor.monitor.Result;
import lia.Monitor.monitor.eResult;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * CERN's own counts of jobs, by site: the summaries that MonALISA makes every two minutes. Their results are taken away
 * before the status stream sees them, the values of a time and place are joined into one row, and the rows are kept until
 * they are in the database. The library's threads call it, so it never blocks and never throws.
 *
 * A past has each value in a result of its own, and comes from several predicates. A row is never changed once it is in
 * the table, so a set is written only if nothing shows that it is but a part of one:
 * <ul>
 * <li>the past of every predicate reaches further back than the set: CERN cuts a past at 10,000 values, inside a set, and
 * the more values a predicate names the sooner;</li>
 * <li>it has a value from every predicate;</li>
 * <li>it has all that the set before it had, but for LOST, which CERN sends for all jobs only at times. The first set of a place has nothing
 * before it: it is waited for as long as a part is, in case more of it comes.</li>
 * </ul>
 * What did not come is NULL, never 0. What is only a part is waited for a while, then left out and counted: the other
 * program has it, or a later past. A set is compared only with one that has been taken, or given up: one that still waits
 * is no measure, and one that was given up lets a lasting change of what CERN sends cost that one set only.
 */
final class JobCounts {
    static final String SITES = "ALICE_Sites_Jobs_Summary";
    static final String USERS = "ALICE_Users_Jobs_Summary";
    /** The one node of the users' cluster that is ever asked for or read: all its others are users, by name. */
    static final String TOTALS = "_TOTALS_";
    static final String ALL_JOBS = "(all jobs)";

    /** The states of which CERN says how many jobs are in them, and those of which it says how many entered them. */
    private static final String[] STATES = {"RUNNING", "WAITING", "ASSIGNED", "STARTED", "SAVING"};
    private static final String[] ENTERED = {"STARTED", "DONE", "DONE_WARNING", "ERROR_A", "ERROR_E", "ERROR_EW", "ERROR_I", "ERROR_IB", "ERROR_M", "ERROR_R", "ERROR_RE",
            "ERROR_S", "ERROR_SPLT", "ERROR_SV", "ERROR_V", "ERROR_VN", "ERROR_VT", "ERROR_W", "EXPIRED", "FAILED", "KILLED", "ZOMBIE", "LOST", "ERR"};
    /** CERN's names of the table's columns, in their order. One that ends in _R is a rate: jobs a second. */
    static final List<String> NAMES = names();
    /**
     * The predicates of the sites, at most six names in each. CERN sends ERROR_I, ERROR_M and ERROR_W for all jobs only,
     * so far, so three of them bring five names for a site; the one with LOST brings six, for that comes for every site in
     * every set, and so the sites reach back some 49 minutes. In each is a state that CERN sends for every site in every
     * set, so that no site lacks a whole predicate for want of rare errors.
     */
    static final List<List<String>> OF_SITES = List.of(
            List.of("RUNNING_jobs", "WAITING_jobs", "DONE_WARNING_jobs_R", "ERROR_V_jobs_R", "ERROR_A_jobs_R", "ERROR_I_jobs_R"),
            List.of("ASSIGNED_jobs", "STARTED_jobs_R", "ERROR_E_jobs_R", "ERROR_EW_jobs_R", "ERROR_IB_jobs_R", "ERROR_M_jobs_R"),
            List.of("STARTED_jobs", "KILLED_jobs_R", "FAILED_jobs_R", "ERROR_SPLT_jobs_R", "EXPIRED_jobs_R", "ERROR_W_jobs_R"),
            List.of("SAVING_jobs", "ZOMBIE_jobs_R", "ERR_jobs_R", "ERROR_R_jobs_R", "ERROR_RE_jobs_R", "LOST_jobs_R"),
            List.of("DONE_jobs_R", "ERROR_VN_jobs_R", "ERROR_VT_jobs_R", "ERROR_S_jobs_R", "ERROR_SV_jobs_R"));
    /** For all jobs there is one predicate, after those of the sites in `reached`. */
    private static final int OF_ALL_JOBS = OF_SITES.size();
    /** The columns of each predicate of the sites, a bit for each. */
    private static final int[] PARTS = OF_SITES.stream().mapToInt(names -> names.stream().mapToInt(name -> 1 << NAMES.indexOf(name)).sum()).toArray();
    /** LOST: for all jobs CERN sends it only at times (for a site in every set), so its absence says nothing about a set. */
    private static final int AT_TIMES = 1 << NAMES.indexOf("LOST_jobs_R");
    private static final Map<String, Integer> COLUMN = columns();

    /** CERN divides what has happened since its set before by this, however long that really was (AliEnFilter's SLEEP_TIME). */
    private static final double SECONDS = 120;
    /** So long nothing has come: a set, and the past it may be of, are there. */
    private static final double QUIET = 10;
    /** So long a set of which only a part has come is waited for, from its first value. */
    private static final double HOLD = 120;
    /** So much older than a set the past has to reach, in CERN's milliseconds: the sets are two minutes apart. */
    private static final long EDGE = 10_000;
    /** MonALISA keeps some 10 hours: whatever says it is older is not to be believed. */
    private static final long OLDEST = 2 * 86_400_000;
    private static final int REMEMBERED = 64; // sets of a place: two hours
    /** So often at most is it said that parts are left out. */
    private static final double TELL = 60;
    private static final int MOST_NAMES = 200;

    /** One time and place: a row of job_counts. */
    static final class Row {
        final long time; // CERN's, milliseconds
        final String place;
        final boolean ofAllJobs;
        final Integer[] numbers = new Integer[NAMES.size()]; // as NAMES, null: not there
        private int has; // a bit for each that is
        private final long first = System.nanoTime();
        private long last = first;

        private Row(long time, String place, boolean ofAllJobs) {
            this.time = time;
            this.place = place;
            this.ofAllJobs = ofAllJobs;
        }
    }

    private final CollectorMetrics metrics;
    private final int most;
    private final Map<List<Object>, Row> joining = new LinkedHashMap<>(); // by time and place
    private final ArrayDeque<Row> ready = new ArrayDeque<>(); // whole, and not in the database yet
    private final Map<String, TreeMap<Long, Integer>> sets = new HashMap<>(); // of each place: what its latest sets had
    private final long[] reached = new long[OF_ALL_JOBS + 1]; // how far back each predicate's values go
    private final Set<String> others = new HashSet<>(); // names without a column
    private final List<String> newOthers = new ArrayList<>(); // and those not yet told
    private long lastValue = System.nanoTime();
    private int told; // of wrong values, in the log
    private boolean toldOfUser;
    private int leftUntold; // sets left out that the log does not have yet
    private Row latestLeft;
    private long toldLeftAt = System.nanoTime() - Time.nanos(TELL);
    private String wrong = ""; // with the judging, said once

    JobCounts(CollectorMetrics metrics, int most) {
        this.metrics = metrics;
        this.most = most;
        Arrays.fill(reached, Long.MAX_VALUE);
    }

    private static List<String> names() {
        List<String> names = new ArrayList<>();
        for (String state : STATES) names.add(state + "_jobs");
        for (String state : ENTERED) names.add(state + "_jobs_R");
        return List.copyOf(names);
    }

    private static Map<String, Integer> columns() {
        Map<String, Integer> columns = new HashMap<>();
        for (int i = 0; i < NAMES.size(); i++) columns.put(NAMES.get(i), i);
        return columns;
    }

    /** The column that keeps what CERN calls `name`. */
    static String column(String name) {
        if (!name.endsWith("_R")) return name.toLowerCase(Locale.ROOT);
        String state = name.substring(0, name.length() - "_jobs_R".length());
        return "entered_" + (state.equals("DONE_WARNING") ? "done_warn" : state.equals("ERR") ? "any_error" : state.toLowerCase(Locale.ROOT));
    }

    /** What MonALISA's results go to: those of the summaries stay here, all others go on to `next`. */
    DataReceiver before(DataReceiver next) {
        return new DataReceiver() {
            @Override
            public void addResult(Result r) throws Exception {
                if (r == null || !(SITES.equals(r.ClusterName) || USERS.equals(r.ClusterName))) {
                    next.addResult(r);
                    return;
                }
                try {
                    take(r);
                } catch (Throwable e) {
                    // As for the status stream: the library's thread would swallow it.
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

            @Override
            public void addResult(eResult r) throws Exception {
                next.addResult(r);
            }

            @Override
            public void addResult(ExtResult r) throws Exception {
                next.addResult(r);
            }

            @Override
            public void addResult(AccountingResult r) throws Exception {
                next.addResult(r);
            }

            @Override
            public void updateConfig(MFarm farm) throws Exception {
                next.updateConfig(farm);
            }
        };
    }

    private synchronized void take(Result r) {
        boolean ofAllJobs = USERS.equals(r.ClusterName);
        if (ofAllJobs && !TOTALS.equals(r.NodeName)) {
            // A user. It is not asked for; if it comes all the same, not a word of it is read or said.
            metrics.countsRefused("user", 1);
            if (!toldOfUser) Log.line("a result about a user has come, which is never asked for: left out");
            toldOfUser = true;
            return;
        }
        // The sum of the sites is no site, and the total of all jobs has those without a site, too.
        if (!ofAllJobs && TOTALS.equals(r.NodeName)) return;
        long now = System.currentTimeMillis();
        if (r.time < now - OLDEST || r.time > now + 3_600_000) {
            refuse("malformed", "a count with the time " + r.time);
            return;
        }
        if (!ofAllJobs && !named(r.NodeName)) {
            refuse("malformed", "a count of a site without a name that can be written");
            return;
        }
        lastValue = System.nanoTime();
        String place = ofAllJobs ? ALL_JOBS : r.NodeName;
        List<Object> key = Arrays.asList(r.time, place);
        Row row = joining.get(key);
        boolean noRoom = false;
        for (int i = 0; i < r.param_name.length; i++) {
            Integer column = COLUMN.get(r.param_name[i]);
            if (column == null) {
                other(r.param_name[i]);
                continue;
            }
            Integer number = number(r.param_name[i], r.param[i]);
            if (number == null) continue;
            int predicate = ofAllJobs ? OF_ALL_JOBS : predicateOf(column);
            reached[predicate] = Math.min(reached[predicate], r.time);
            // the two gauges, from the first two columns
            if (ofAllJobs && column < 2) metrics.allJobs(column, r.time, number);
            if (row == null && !noRoom) {
                // The newest are dropped: the older ones cannot be got again.
                noRoom = joining.size() + ready.size() >= most;
                if (noRoom) {
                    metrics.countsRefused("full", 1);
                } else {
                    row = new Row(r.time, place, ofAllJobs);
                    joining.put(key, row);
                }
            }
            if (row == null) continue; // the gauges and the past's reach are still kept up
            row.numbers[column] = number;
            row.has |= 1 << column;
            row.last = lastValue;
        }
    }

    private static int predicateOf(int column) {
        int i = 0;
        while ((PARTS[i] & 1 << column) == 0) i++;
        return i;
    }

    private static boolean named(String site) {
        return site != null && !site.isEmpty() && site.length() <= 100 && site.chars().noneMatch(Character::isISOControl);
    }

    /** The number of jobs that a value stands for, or null if it cannot be one. */
    private Integer number(String name, double value) {
        double jobs = name.endsWith("_R") ? value * SECONDS : value;
        if (!(jobs > -0.05 && jobs < Integer.MAX_VALUE)) {
            refuse("malformed", name + " = " + value);
            return null;
        }
        if (Math.abs(jobs - Math.rint(jobs)) > 0.05) {
            refuse("not_whole", name + " = " + value);
            return null;
        }
        return (int) Math.rint(jobs);
    }

    private void other(String name) {
        if (others.size() < MOST_NAMES && name.matches("[A-Za-z0-9_-]{1,64}") && others.add(name)) newOthers.add(name);
    }

    private synchronized void refuse(String reason, String what) {
        metrics.countsRefused(reason, 1);
        if (told++ < 10) Log.line("counts refused, %s: %s", reason, what);
    }

    /**
     * Judges what has been quiet long enough: whole, it is to be written; a part is waited for a while. To be called often,
     * also while the database is away, by the thread that watches the program: so it never throws.
     */
    void settle() {
        try {
            judge();
        } catch (RuntimeException e) {
            String sort = Log.sort(e);
            if (!sort.equals(wrong)) Log.line("the counts cannot be judged: %s", sort);
            wrong = sort;
        }
    }

    private synchronized void judge() {
        if (!newOthers.isEmpty()) {
            Log.line("the summaries have values without a column, each named here once: %s", String.join(", ", newOthers));
            newOthers.clear();
        }
        long now = System.nanoTime();
        boolean quiet = now - lastValue >= Time.nanos(QUIET);
        List<Row> open = new ArrayList<>(joining.values());
        open.sort(Comparator.comparingLong(row -> row.time)); // each is compared with the one before it
        int left = 0;
        for (Row row : open) {
            boolean waitedFor = now - row.first >= Time.nanos(HOLD);
            if (!waitedFor && !(quiet && now - row.last >= Time.nanos(QUIET))) continue;
            boolean whole = false;
            if (fromEveryPredicate(row)) {
                TreeMap<Long, Integer> place = sets.computeIfAbsent(row.place, name -> new TreeMap<>());
                Map.Entry<Long, Integer> before = place.lowerEntry(row.time);
                // Without one before it, only what may still come can show that it is a part.
                whole = before == null ? waitedFor : (before.getValue() & ~AT_TIMES & ~row.has) == 0;
                if (!whole && !waitedFor) continue;
                // taken, or given up: from now on the measure of the next one
                place.put(row.time, row.has);
                if (place.size() > REMEMBERED) place.pollFirstEntry();
            } else if (!waitedFor) {
                continue;
            }
            if (whole) {
                ready.add(row);
            } else {
                left++;
                latestLeft = row;
            }
            joining.remove(Arrays.<Object>asList(row.time, row.place));
        }
        if (left > 0) metrics.countsRefused("incomplete", left);
        leftUntold += left;
        if (leftUntold == 0 || now - toldLeftAt < Time.nanos(TELL)) return;
        Log.line("%d sets of which only a part has come are left out, the latest of %s at %s (after a start: those where the past ends)", leftUntold, latestLeft.place,
                Instant.ofEpochMilli(latestLeft.time));
        leftUntold = 0;
        toldLeftAt = now;
    }

    /** Whether the past of every predicate of its cluster reaches back beyond it, and it has something of each. */
    private boolean fromEveryPredicate(Row row) {
        int from = row.ofAllJobs ? OF_ALL_JOBS : 0;
        int to = row.ofAllJobs ? OF_ALL_JOBS + 1 : OF_ALL_JOBS;
        for (int i = from; i < to; i++) {
            if (reached[i] == Long.MAX_VALUE || row.time - reached[i] < EDGE) return false;
            if (!row.ofAllJobs && (row.has & PARTS[i]) == 0) return false;
        }
        return true;
    }

    /** The oldest of the rows to be written, at most `n` of them. They stay until done. */
    synchronized List<Row> head(int n) {
        List<Row> first = new ArrayList<>(Math.min(n, ready.size()));
        for (Iterator<Row> i = ready.iterator(); i.hasNext() && first.size() < n;) first.add(i.next());
        return first;
    }

    /** The oldest `n` are in the database, or are given up. */
    synchronized void done(int n) {
        for (int i = 0; i < n; i++) ready.poll();
    }
}
