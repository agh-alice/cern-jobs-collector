import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The table job_counts and its views, written over the collector's connection to the database. A row is added and never
 * changed, and nothing is deleted: some 50,000 rows a day. Whoever uses the data takes its documentation from the comments.
 */
final class JobCountsTable {
    private static final String TABLE = "job_counts";
    /** Any number; it only has to be the same in every collector. */
    private static final long CREATING = 7_216_035_147L;
    /** A batch of so many of which none goes in is the table's fault, not the rows'. */
    private static final int ALL_OF_THEM = 10;
    private static final List<String> COLUMNS = JobCounts.NAMES.stream().map(JobCounts::column).collect(Collectors.toUnmodifiableList());

    private static final String INSERT = "INSERT INTO " + TABLE + " (at, site, " + list(c -> c) + ") "
            + "SELECT to_timestamp(ms / 1000.0), site, " + list(c -> c) + " "
            + "FROM unnest(?::bigint[], ?::text[], " + list(c -> "?::integer[]") + ") AS heard (ms, site, " + list(c -> c) + ") "
            + "ON CONFLICT (at, site) DO NOTHING";

    private static final String SITE = "Site as MonALISA spells it in these summaries: the spelling of job_info.site, not of trace.site. '" + JobCounts.ALL_JOBS
            + "' is CERN's total of all jobs, also of those without a site: not a site, and not the sum of the rows";

    /** What the halving of one batch has found. */
    private static final class Search {
        final List<String> refused = new ArrayList<>();
        boolean accepted; // something of it has gone in
    }

    private Connection there; // over which the table was last seen

    private static String list(UnaryOperator<String> each) {
        return COLUMNS.stream().map(each).collect(Collectors.joining(", "));
    }

    /** Looks again the next time whether the table is there: it may have been dropped, or not be ours. */
    void forget() {
        there = null;
    }

    /** Makes the table and its views, if they are not there. Two may start at once: whoever comes second waits for the lock. */
    Void create(Connection db) throws SQLException {
        if (there == db) return null;
        try (Statement s = db.createStatement()) {
            if (!JobStatusTable.exists(s, TABLE)) {
                db.setAutoCommit(false);
                s.execute("SELECT pg_advisory_xact_lock(" + CREATING + ")");
                if (!JobStatusTable.exists(s, TABLE)) {
                    // In one round trip: there are many, and this thread writes the changes, too.
                    for (String statement : statements()) s.addBatch(statement);
                    s.executeBatch();
                }
                db.commit();
                db.setAutoCommit(true);
            }
        }
        there = db;
        return null;
    }

    /**
     * Adds those of the rows that the table does not have. A row that the database refuses for what is in it is found by
     * halving, and reported into `refused`; if it refuses every one, nothing is given up.
     *
     * @return how many rows are new
     */
    int write(Connection db, List<JobCounts.Row> rows, List<String> refused) throws SQLException {
        // In the order of the key, so that two writers cannot lock each other out.
        List<JobCounts.Row> sorted = new ArrayList<>(rows);
        sorted.sort(Comparator.<JobCounts.Row>comparingLong(r -> r.time).thenComparing(r -> r.place));
        Search search = new Search();
        int added = write(db, sorted, search);
        refused.addAll(search.refused);
        return added;
    }

    private int write(Connection db, List<JobCounts.Row> rows, Search search) throws SQLException {
        Pulse.beat();
        try {
            int added = insert(db, rows);
            search.accepted = true;
            return added;
        } catch (SQLException e) {
            if (!JobsWriter.refusesTheRow(e)) throw e;
            if (rows.size() > 1) {
                int half = rows.size() / 2;
                return write(db, rows.subList(0, half), search) + write(db, rows.subList(half, rows.size()), search);
            }
            search.refused.add(rows.get(0).place + " at " + Instant.ofEpochMilli(rows.get(0).time) + ": " + e.getMessage());
            if (!search.accepted && search.refused.size() == ALL_OF_THEM) {
                throw new SQLException("every row tried is refused, so the table is at fault: " + e.getMessage(), "XX000");
            }
            return 0;
        }
    }

    private int insert(Connection db, List<JobCounts.Row> rows) throws SQLException {
        db.setAutoCommit(false);
        try (Statement s = db.createStatement(); PreparedStatement insert = db.prepareStatement(INSERT)) {
            // This thread writes the changes, too: whoever holds this table does not hold them up for long.
            s.execute("SET LOCAL lock_timeout = '1s'");
            insert.setArray(1, db.createArrayOf("bigint", rows.stream().map(r -> r.time).toArray(Long[]::new)));
            insert.setArray(2, db.createArrayOf("text", rows.stream().map(r -> r.place).toArray(String[]::new)));
            for (int i = 0; i < COLUMNS.size(); i++) {
                int column = i;
                insert.setArray(3 + i, db.createArrayOf("integer", rows.stream().map(r -> r.numbers[column]).toArray(Integer[]::new)));
            }
            int added = insert.executeUpdate();
            db.commit();
            db.setAutoCommit(true);
            return added;
        } catch (SQLException e) {
            if (!db.isClosed()) {
                db.rollback();
                db.setAutoCommit(true);
            }
            throw e;
        }
    }

    private static String quoted(String text) {
        return "'" + text.replace("'", "''") + "'";
    }

    private static List<String> statements() {
        List<String> statements = new ArrayList<>();
        statements.add("CREATE TABLE " + TABLE + " (at timestamptz NOT NULL, site text NOT NULL, " + list(c -> c + " integer") + ", "
                + "written_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (at, site))");
        BiConsumer<String, String> on = (what, comment) -> statements.add("COMMENT ON " + what + " IS " + quoted(comment));
        on.accept("TABLE " + TABLE, "CERN's own counts of ALICE's jobs, as its MonALISA sends them about every 120 s (at most 132): one row for each time and site, "
                + "and one for all jobs. Rows are added and never changed, nothing is deleted. NULL: the value did not come, which is not 0. No row: the set did not "
                + "come, or only in part. Not in it, of what CERN sends: ASSIGNED_jobs_R, the states SAVED, SAVED_WARNING, SPLIT, SPLITTING, INSERTING, MERGING "
                + "and the rest without a column, TOTAL_jobs and active_jobs");
        columnsOfTable().forEach(column -> on.accept("COLUMN " + TABLE + "." + column[0], column[1]));
        view(statements, on, "hourly", "hour", 30);
        view(statements, on, "daily", "day", 720);
        statements.add("CREATE VIEW " + TABLE + "_by_set AS SELECT (SELECT min(b.at) FROM " + TABLE + " b WHERE b.at > a.at - interval '10 seconds' AND b.at <= a.at) "
                + "AS set_at, a.* FROM " + TABLE + " a");
        on.accept("VIEW " + TABLE + "_by_set", TABLE + " with set_at, the first at of the sites of one set (rows less than ten seconds apart), so that sites can be "
                + "compared at one moment. To narrow it down, filter on at, which has an index; a filter on set_at reads the whole table");
        on.accept("COLUMN " + TABLE + "_by_set.set_at", "The first at of the rows of this set: the same for all sites of a set");
        columnsOfTable().forEach(column -> on.accept("COLUMN " + TABLE + "_by_set." + column[0], column[1]));
        return statements;
    }

    /** The name and the comment of every column of the table. */
    private static Stream<String[]> columnsOfTable() {
        Stream<String[]> key = Stream.of(
                new String[] {"at", "CERN's time of the set, by MonALISA's clock, not ours. The sites of one set can differ by a millisecond: do not join rows of "
                        + "different sites on equal at (see " + TABLE + "_by_set)"},
                new String[] {"site", SITE});
        Stream<String[]> numbers = JobCounts.NAMES.stream().map(name -> new String[] {JobCounts.column(name), meaning(name)});
        Stream<String[]> written = Arrays.stream(new String[][] {{"written_at", "When the row was written, by the database's clock"}});
        return Stream.concat(Stream.concat(key, numbers), written);
    }

    private static String meaning(String name) {
        String state = name.substring(0, name.lastIndexOf("_jobs"));
        if (!name.endsWith("_R")) {
            return "Jobs in state " + state + " at that moment (number of jobs)" + (state.equals("WAITING") ? ". Most waiting jobs have no site: see " + JobCounts.ALL_JOBS : "");
        }
        String entered = state.equals("ERR") ? "Jobs that entered an error state since CERN's set before, each job once, without EXPIRED, KILLED and ZOMBIE"
                : "Jobs that entered state " + state + " since CERN's set before";
        String more = state.equals("ERROR_EW") ? ". Incomplete in CERN's counting"
                : state.matches("ERROR_[IMW]") ? ". CERN sends it for all jobs only: NULL for sites"
                : state.equals("LOST") ? ". CERN sends it only while it has lost jobs: NULL otherwise" : "";
        return entered + " (number of jobs: CERN's rate times 120, which it divides by however long that was). Leaves out jobs that end before CERN's service "
                + "first looks at them; too small in the first set after that service has started" + more;
    }

    /** One view for another resolution: for each site and period of UTC. */
    private static void view(List<String> statements, BiConsumer<String, String> on, String name, String period, int expected) {
        String view = TABLE + "_" + name;
        List<String[]> columns = new ArrayList<>(); // name, what it is, comment
        columns.add(new String[] {"at", "date_trunc('" + period + "', at, 'UTC')", "Start of the " + period + " (UTC)"});
        columns.add(new String[] {"site", "site", SITE});
        for (String n : JobCounts.NAMES) {
            String column = JobCounts.column(n);
            if (n.endsWith("_R")) {
                columns.add(new String[] {column, "sum(" + column + ")", "Sum over the " + period + "'s sets that are there. " + meaning(n)});
                continue;
            }
            String mean = "round(avg(" + column + "), 1)";
            String of = " number of jobs in state " + n.substring(0, n.indexOf('_')) + " of the " + period + "'s sets that are there";
            if (n.equals("RUNNING_jobs")) columns.add(new String[] {column + "_min", "min(" + column + ")", "Least" + of});
            columns.add(new String[] {column + "_mean", mean, "Mean" + of});
            if (n.equals("RUNNING_jobs")) columns.add(new String[] {column + "_max", "max(" + column + ")", "Greatest" + of});
        }
        columns.add(new String[] {"sets", "count(*)", "How many sets of the site are there for the " + period});
        columns.add(new String[] {"sets_expected", String.valueOf(expected), "One every 120 s. CERN's service can take up to 132 s, so that a whole " + period + " may have fewer"});
        statements.add("CREATE VIEW " + view + " AS SELECT " + columns.stream().map(c -> c[1] + " AS " + c[0]).collect(Collectors.joining(", "))
                + " FROM " + TABLE + " GROUP BY 1, 2");
        on.accept("VIEW " + view, TABLE + " by the " + period + " (UTC), for each site. Where sets is below sets_expected, time is missing, not jobs");
        for (String[] column : columns) on.accept("COLUMN " + view + "." + column[0], column[2]);
    }
}
