import alien.taskQueue.Job;

import java.io.Closeable;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** One connection to the landing database, used by one thread and opened again whenever it breaks. */
final class Landing implements Closeable {
    /** Any number; it only has to be the same in every fetcher. */
    private static final long ONLY_ONE_FETCHER = 7_216_035_144L;
    /** Seconds until trace_usage is tried again after the database has refused the statement that names it. */
    private static final double USAGE_AGAIN = 60;

    /** Not written, because the writing was no longer allowed. */
    static final class Dropped extends Exception {
        private static final long serialVersionUID = 1;
    }

    interface Row {
        void read(long job, int seconds);
    }

    private final String url;
    private final Properties login;
    private final int patience;
    private Connection db;
    private boolean confirming; // a status that says a job still runs is written also when the row says so already
    private boolean only;
    private BooleanSupplier allowed = () -> false;
    private Usage.Counts usage; // null: trace_usage is not written
    private long usageAgain = System.nanoTime(); // until then the statements do not name trace_usage

    /** @param patience seconds after which a silent database counts as away */
    Landing(String url, Properties login, double patience) {
        this.url = url;
        this.patience = (int) (Time.steady(patience) / 1_000_000);
        this.login = new Properties();
        this.login.putAll(login);
        this.login.setProperty("ApplicationName", "job-details-fetcher");
        this.login.setProperty("connectTimeout", "5");
        this.login.setProperty("socketTimeout", "10"); // for the login; then `patience`
        this.login.setProperty("tcpKeepAlive", "true");
        // after a failover the old primary may still answer, as a replica
        this.login.setProperty("targetServerType", "primary");
        // If this program's node vanishes, the server notices within a minute and gives the lock to its replacement. That is
        // tcp_user_timeout: where it is set, as in our database (3 minutes), Linux does not count the keepalives.
        // statement_timeout is for one portion of a look, not for all of it.
        this.login.setProperty("options", "-c tcp_keepalives_idle=30 -c tcp_keepalives_interval=10 -c tcp_keepalives_count=3 -c tcp_user_timeout=60000 "
                + "-c statement_timeout=60s");
    }

    private Connection open() throws SQLException {
        if (db == null) {
            Connection opened = DriverManager.getConnection(url, login);
            try (Statement s = opened.createStatement()) {
                opened.setNetworkTimeout(Runnable::run, patience);
                s.execute(Time.IN_UTC);
            } catch (SQLException e) {
                opened.close();
                throw e;
            }
            db = opened;
        }
        return db;
    }

    /**
     * Whether this connection holds the lock. The database gives it up when the connection ends, which this side may
     * notice much later, and after a failover the new primary knows nothing of it. So a yes is worth something only for
     * a while: Fetcher.hold.
     */
    boolean only() throws SQLException {
        open();
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery(only ? "SELECT true" : "SELECT pg_try_advisory_lock(" + ONLY_ONE_FETCHER + ")")) {
            r.next();
            only = r.getBoolean(1);
            return only;
        }
    }

    /** Reads (job, seconds) rows, a portion at a time: after a long break there can be a million. */
    void read(String query, Row row) throws SQLException {
        open().setAutoCommit(false); // otherwise the driver fetches everything at once
        try (Statement s = db.createStatement()) {
            s.setFetchSize(10_000);
            try (ResultSet r = s.executeQuery(query)) {
                while (r.next()) row.read(r.getLong(1), r.getInt(2));
            }
            db.commit();
        }
        db.setAutoCommit(true);
    }

    /** The one row of a query of numbers, which may take `seconds`; NaN where it says NULL. */
    double[] row(String query, double seconds) throws SQLException {
        double[] row;
        open().setAutoCommit(false); // SET LOCAL holds until the end of a transaction
        try (Statement s = db.createStatement()) {
            s.execute("SET LOCAL statement_timeout = " + Time.steady(seconds) / 1_000_000);
            try (ResultSet r = s.executeQuery(query)) {
                r.next();
                row = new double[r.getMetaData().getColumnCount()];
                for (int i = 0; i < row.length; i++) {
                    double value = r.getDouble(i + 1);
                    row[i] = r.wasNull() ? Double.NaN : value;
                }
            }
            db.commit();
        }
        db.setAutoCommit(true);
        return row;
    }

    /** @param allowed asked before every statement and every repetition; when it says no, that one is Dropped */
    void writeWhile(BooleanSupplier allowed) {
        this.allowed = allowed;
    }

    /**
     * Runs one statement; tries again when the database, not the statement, is the problem, for as long as it is allowed.
     * @return the rows it has written; of one that ends in a SELECT, the numbers of its one row
     */
    private long[] write(String statement, Object[]... columns) throws SQLException, InterruptedException, Dropped {
        for (double wait = 1;; wait = Math.min(10, wait * 2)) {
            if (!allowed.getAsBoolean()) throw new Dropped();
            Pulse.beat();
            try (PreparedStatement s = open().prepareStatement(statement)) {
                for (int i = 0; i < columns.length; i++) s.setArray(i + 1, db.createArrayOf(columns[i] instanceof Long[] ? "bigint" : "text", columns[i]));
                if (!s.execute()) return new long[] {s.getUpdateCount()};
                try (ResultSet r = s.getResultSet()) {
                    r.next();
                    long[] numbers = new long[r.getMetaData().getColumnCount()];
                    for (int i = 0; i < numbers.length; i++) numbers[i] = r.getLong(i + 1);
                    return numbers;
                }
            } catch (SQLException e) {
                close();
                if (refusesTheRow(e) || statement.equals(Rows.TRACES_AND_USAGE) && refusesTheStatement(e)) throw e;
                Log.line("the database takes no rows, trying again: %s", e.getMessage());
            }
            Pulse.sleep(Time.nanos(wait));
        }
    }

    /** The course of each job goes into trace_usage, with its row of trace. */
    void keepUsage(Usage.Counts counts) {
        usage = counts;
    }

    /** The fetcher needs to know when a job was last seen to run: then each such answer is written. */
    void noteWhenSeenRunning() {
        confirming = true;
    }

    /**
     * Many rows of job_info in one statement go in the order of job_id, as the new collector writes them: two that lock rows
     * in the same order do not lock each other out. (If they ever do, the database ends one, which is tried again.)
     *
     * @param sent when the question was sent that these answer
     */
    void writeStatuses(Collection<Job> answered, Instant sent) throws SQLException, InterruptedException, Dropped {
        List<Job> jobs = new ArrayList<>(answered);
        jobs.sort(Comparator.comparingLong(j -> j.queueId));
        write(Rows.statuses(confirming), jobs.stream().map(j -> j.queueId).toArray(Long[]::new), jobs.stream().map(Job::getStatusName).toArray(String[]::new),
                jobs.stream().map(j -> j.received > 0 ? j.received : null).toArray(Long[]::new), jobs.stream().map(j -> sent.toString()).toArray(String[]::new),
                jobs.stream().map(j -> (long) j.resubmission).toArray(Long[]::new), jobs.stream().map(Rows::errorCode).toArray(Long[]::new),
                jobs.stream().map(j -> (long) j.priority).toArray(Long[]::new), jobs.stream().map(j -> Float.toString(j.price)).toArray(String[]::new));
    }

    /**
     * Writes rows with their flags, in one statement: all of them or none. The collector writes one after the other, and
     * loses a row, or writes it twice, when it stops in between. If the database refuses one for what is in it, the others are
     * written in halves, and that one gets its flag only, as with the collector.
     *
     * With a trace goes its row of trace_usage, in the same statement (keepUsage). That never costs a row of trace: what the
     * database will not take with its course is written with empty lists, and failing that without a row there.
     *
     * @param sent of a trace: when the question about each job was sent
     * @param courses of traces: by job; a row of trace without one here gets empty lists
     * @param kept for traces that are read again, or null: told of a job whose new row the database refuses. Its old row stays,
     *             and nothing is noted for it
     * @return the rows written into mon_jdls or trace
     */
    int writeDetails(Kind kind, Map<Long, Object[]> unordered, Map<Long, Instant> sent, Map<Long, Usage> courses, LongConsumer kept)
            throws SQLException, InterruptedException, Dropped {
        Map<Long, Object[]> rows = new TreeMap<>(unordered); // see writeStatuses
        return details(kind, rows, sent, kind == Kind.TRACE && usage != null ? courses : null, kept);
    }

    /** @param courses of traces where trace_usage is kept, as of writeDetails; else null */
    private int details(Kind kind, Map<Long, Object[]> rows, Map<Long, Instant> sent, Map<Long, Usage> courses, LongConsumer kept)
            throws SQLException, InterruptedException, Dropped {
        boolean named = courses != null && System.nanoTime() - usageAgain >= 0; // whether the statement names trace_usage
        try {
            if (rows.values().stream().allMatch(Objects::isNull)) {
                write(kind == Kind.JDL ? Rows.JDL_FLAGS : Rows.TRACE_FLAGS, parameters(kind, rows, sent));
                return 0;
            }
            return named ? withUsage(rows, sent, courses) : withoutUsage(kind, rows, sent, courses != null);
        } catch (SQLException e) {
            if (named && refusesTheStatement(e)) {
                pauseUsage(e); // every trace would fail like this one
                return details(kind, rows, sent, courses, kept);
            }
            List<Long> jobs = new ArrayList<>(rows.keySet());
            if (jobs.size() == 1) {
                if (rows.get(jobs.get(0)) == null) throw e;
                return named ? withoutItsCourse(jobs.get(0), rows, sent, courses, kept, e) : refused(kind, jobs.get(0), sent, kept, e);
            }
            Map<Long, Object[]> half = new LinkedHashMap<>(rows);
            half.keySet().retainAll(jobs.subList(0, jobs.size() / 2));
            int written = details(kind, half, sent, courses, kept);
            half = new LinkedHashMap<>(rows);
            half.keySet().retainAll(jobs.subList(jobs.size() / 2, jobs.size()));
            return written + details(kind, half, sent, courses, kept);
        }
    }

    /** What the statements of Rows want: what the flags need, then the columns of the rows that are there. */
    private static Object[][] parameters(Kind kind, Map<Long, Object[]> rows, Map<Long, Instant> sent) {
        List<Object[]> columns = new ArrayList<>();
        columns.add(rows.keySet().toArray(new Long[0]));
        if (kind == Kind.TRACE) {
            columns.add(rows.keySet().stream().map(job -> sent.get(job).toString()).toArray(String[]::new));
            columns.add(rows.values().stream().map(Rows::element).toArray(String[]::new));
        }
        Object[][] full = rows.values().stream().filter(Objects::nonNull).toArray(Object[][]::new);
        for (int c = 0; full.length > 0 && c < full[0].length; c++) {
            int column = c;
            columns.add(Arrays.stream(full).map(row -> row[column]).toArray(full[0][column] instanceof Long ? Long[]::new : String[]::new));
        }
        return columns.toArray(new Object[0][]);
    }

    /** Traces with their rows of trace_usage: empty lists for a job that has none in `courses`. */
    private int withUsage(Map<Long, Object[]> rows, Map<Long, Instant> sent, Map<Long, Usage> courses)
            throws SQLException, InterruptedException, Dropped {
        List<Object[]> columns = new ArrayList<>(Arrays.asList(parameters(Kind.TRACE, rows, sent)));
        Long[] with = rows.keySet().stream().filter(job -> rows.get(job) != null).toArray(Long[]::new);
        columns.add(with);
        for (int c = 0; c < Usage.COLUMNS; c++) {
            int column = c;
            columns.add(Arrays.stream(with).map(job -> courses.getOrDefault(job, Usage.NONE).lists[column]).toArray(String[]::new));
        }
        long[] written = write(Rows.TRACES_AND_USAGE, columns.toArray(new Object[0][]));
        usage.courses(written[1], written[2]);
        return (int) written[0];
    }

    /** @param lacking whether trace_usage is kept all the same: then the rows written here have none there, and are counted */
    private int withoutUsage(Kind kind, Map<Long, Object[]> rows, Map<Long, Instant> sent, boolean lacking)
            throws SQLException, InterruptedException, Dropped {
        int written = (int) write(kind == Kind.JDL ? Rows.JDLS : Rows.TRACES, parameters(kind, rows, sent))[0];
        if (lacking) usage.coursesRefused(written);
        return written;
    }

    /**
     * For one trace that the database has refused together with its row of trace_usage. Perhaps it is the course: then empty
     * lists go in its place, which still replace what an earlier run has left there. If those are refused too, or were what
     * was refused, the trace is written without naming trace_usage. Is it taken then, it was that table that refused.
     */
    private int withoutItsCourse(long job, Map<Long, Object[]> row, Map<Long, Instant> sent, Map<Long, Usage> courses, LongConsumer kept, SQLException why)
            throws SQLException, InterruptedException, Dropped {
        if (courses.getOrDefault(job, Usage.NONE).lines > 0) {
            try {
                int written = withUsage(row, sent, Collections.emptyMap());
                Log.line("trace of %d: the database refuses its course, written with empty lists: %s", job, why.getMessage());
                usage.coursesRefused(written);
                return written;
            } catch (SQLException e) {
                why = e;
            }
        }
        try {
            int written = withoutUsage(Kind.TRACE, row, sent, true);
            pauseUsage(why);
            return written;
        } catch (SQLException e) {
            return refused(Kind.TRACE, job, sent, kept, e); // the row of trace itself
        }
    }

    /** For one row that the database refuses for what is in it. */
    private int refused(Kind kind, long job, Map<Long, Instant> sent, LongConsumer kept, SQLException why)
            throws SQLException, InterruptedException, Dropped {
        if (kept != null) {
            Log.line("%s of %d: the database refuses the new row, the old one stays: %s", kind.label, job, why.getMessage());
            kept.accept(job);
            return 0;
        }
        Log.line("%s of %d: noted as done without a row, as the collector does with one it cannot write", kind.label, job);
        return details(kind, Collections.singletonMap(job, null), sent, null, null);
    }

    private void pauseUsage(SQLException why) {
        Log.line("trace_usage cannot be written, so traces are written without it for %.0f s: %s", USAGE_AGAIN, why.getMessage());
        usageAgain = System.nanoTime() + Time.nanos(USAGE_AGAIN);
    }

    /** Bad or too much data, or a constraint. */
    static boolean refusesTheRow(SQLException e) {
        String state = String.valueOf(e.getSQLState());
        return state.startsWith("22") || state.startsWith("23") || state.startsWith("54");
    }

    /**
     * The statement itself cannot be done, whatever is in the rows: a table or a right is missing (42), a trigger raises
     * (P0), something is not supported (0A) or broken (XX). Waiting does not help, unlike with a lock or a full disk.
     */
    static boolean refusesTheStatement(SQLException e) {
        String state = String.valueOf(e.getSQLState());
        return Arrays.asList("42", "P0", "0A", "XX").stream().anyMatch(state::startsWith);
    }

    @Override
    public void close() {
        try {
            if (db != null) db.close();
        } catch (SQLException e) {
            // it is gone either way
        }
        db = null;
        only = false;
    }
}
