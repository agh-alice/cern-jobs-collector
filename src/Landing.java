import alien.taskQueue.Job;
import org.postgresql.util.PSQLException;

import java.io.Closeable;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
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
import java.util.function.Function;
import java.util.function.LongConsumer;

/** One connection to the landing database, used by one thread and opened again whenever it breaks. */
final class Landing implements Closeable {
    /** Any number; it only has to be the same in every fetcher. */
    private static final long ONLY_ONE_FETCHER = 7_216_035_144L;
    /** Not written, because the writing was no longer allowed. */
    static final class Dropped extends Exception {
        private static final long serialVersionUID = 1;
    }

    interface Row {
        void read(long job, int seconds, boolean ended);
    }

    private final String url;
    private final Properties login;
    private final int patience;
    private Connection db;
    private boolean confirming; // a status that says a job still runs is written also when the row says so already
    private boolean only;
    private BooleanSupplier allowed = () -> false;
    private final Companions companions = new Companions(); // trace_usage and trace_text, beside trace
    private int refused; // jobs whose row the database has refused, ever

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

    /** The connection, for what others ask over it (TextTables); close() after an SQLException. */
    Connection open() throws SQLException {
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
                while (r.next()) row.read(r.getLong(1), r.getInt(2), r.getBoolean(3));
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

    /** How many rows the database has refused: what a write adds to it is that write's. */
    int refused() {
        return refused;
    }

    /** What a span says of a statement that has failed: its sort and the database's code, never its message. */
    static void failed(Spans.Span span, SQLException e) {
        if (e.getSQLState() != null) span.set(Spans.Key.DB_STATUS, e.getSQLState());
        span.failed(e);
    }

    /**
     * Runs one statement; tries again when the database, not the statement, is the problem, for as long as it is allowed.
     *
     * @param table what it writes, for its span
     * @param another whether the statement names a table beside trace: then one that cannot be done at all is thrown, too
     * @return the rows it has written; of one that ends in a SELECT, what its one row holds: numbers, and arrays of numbers
     */
    private Object[] write(String table, String statement, boolean another, Object[]... columns) throws SQLException, InterruptedException, Dropped {
        try (Spans.Span span = Spans.call("database write").set(Spans.Key.DB_SYSTEM, "postgresql").set(Spans.Key.DB_TABLE, table)) {
            int attempt = 1;
            SQLException before = null; // what the try before failed on
            // The span is an error only for what is thrown. One that succeeds at a later try says so by its attempts alone.
            for (double wait = 1;; wait = Math.min(10, wait * 2), attempt++) {
                if (!allowed.getAsBoolean()) {
                    span.failed("lease_ended", before);
                    throw new Dropped();
                }
                Pulse.beat();
                span.set(Spans.Key.WRITE_ATTEMPTS, attempt);
                try {
                    Object[] got = execute(statement, columns);
                    span.set(Spans.Key.WRITE_ROWS, (long) got[0]);
                    return got;
                } catch (SQLException e) {
                    close();
                    if (refusesTheRow(e) || another && refusesTheStatement(e)) {
                        failed(span, e);
                        throw e;
                    }
                    before = e;
                    Log.line("the database takes no rows, trying again: %s", said(e));
                }
                Pulse.sleep(Time.nanos(wait));
            }
        }
    }

    private Object[] execute(String statement, Object[][] columns) throws SQLException {
        try (PreparedStatement s = open().prepareStatement(statement)) {
            for (int i = 0; i < columns.length; i++) s.setArray(i + 1, db.createArrayOf(typeOf(columns[i]), columns[i]));
            if (!s.execute()) return new Object[] {(long) s.getUpdateCount()};
            try (ResultSet r = s.getResultSet()) {
                r.next();
                Object[] got = new Object[r.getMetaData().getColumnCount()];
                for (int i = 0; i < got.length; i++) got[i] = r.getMetaData().getColumnType(i + 1) == Types.ARRAY ? numbers(r, i + 1) : (Object) r.getLong(i + 1);
                return got;
            }
        }
    }

    private static String typeOf(Object[] column) {
        if (column instanceof Long[]) return "bigint";
        return column instanceof byte[][] ? "bytea" : "text";
    }

    private static Long[] numbers(ResultSet r, int column) throws SQLException {
        return r.getArray(column) == null ? new Long[0] : (Long[]) r.getArray(column).getArray();
    }

    /** What the database says, without the details of its report, which can quote the whole row that it refuses. */
    static String said(SQLException e) {
        if (e instanceof PSQLException && ((PSQLException) e).getServerErrorMessage() != null) return ((PSQLException) e).getServerErrorMessage().getMessage();
        return e.getMessage();
    }

    /** Whether the courses reach trace_usage: then the lines they give back may leave the text. For any thread. */
    boolean writesCourses() {
        return companions.coursesWritten();
    }

    /** The course of each job goes into trace_usage, with its row of trace. */
    void keepUsage(Usage.Counts counts) {
        companions.keepCourses(counts);
    }

    /** The text of each job's trace goes into trace_text, with its row of trace. */
    void keepTexts(TraceText.Counts counts) {
        companions.keepTexts(counts);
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
        write("job_info", Rows.statuses(confirming), false, jobs.stream().map(j -> j.queueId).toArray(Long[]::new), jobs.stream().map(Job::getStatusName).toArray(String[]::new),
                jobs.stream().map(j -> j.received > 0 ? j.received : null).toArray(Long[]::new), jobs.stream().map(j -> sent.toString()).toArray(String[]::new),
                jobs.stream().map(j -> (long) j.resubmission).toArray(Long[]::new), jobs.stream().map(Rows::errorCode).toArray(Long[]::new),
                jobs.stream().map(j -> (long) j.priority).toArray(Long[]::new), jobs.stream().map(j -> Float.toString(j.price)).toArray(String[]::new));
    }

    /**
     * Writes rows with their flags, in one statement: all of them or none. The collector writes one after the other, and
     * loses a row, or writes it twice, when it stops in between. If the database refuses one for what is in it, the others are
     * written in halves, and that one gets its flag only, as with the collector.
     *
     * With a trace go its rows of trace_usage and trace_text, in the same statement (keepUsage, keepTexts). Neither ever costs a
     * row of trace, nor the other: what the database will not take with them is written with empty lists, or for a text the line
     * that it is not kept, and failing that without a row there (Companions).
     *
     * @param sent of a trace: when the question about each job was sent
     * @param courses of traces: by job; a row of trace without one here gets empty lists
     * @param texts of traces: by job; a row of trace without one here gets no text
     * @param kept for traces that are read again, or null: told of a job whose new row the database refuses. Its old row stays,
     *             and nothing is noted for it
     * @param paths of each job, the path of the question whose answer is written: what the database says of the job goes to it
     * @return the rows written into mon_jdls or trace
     */
    int writeDetails(Kind kind, Map<Long, Object[]> unordered, Map<Long, Instant> sent, Map<Long, Usage> courses, Map<Long, TraceText> texts, LongConsumer kept,
            Function<Long, Spans.Span> paths) throws SQLException, InterruptedException, Dropped {
        Map<Long, Object[]> rows = new TreeMap<>(unordered); // see writeStatuses
        boolean traces = kind == Kind.TRACE;
        Beside beside = new Beside(traces && companions.coursesKept() ? courses : null, traces && companions.textsKept() && !texts.isEmpty() ? texts : null, paths);
        return details(kind, rows, sent, beside, kept);
    }

    /** What a batch has beside its rows, by job: for the tables beside trace, null where there is nothing for one, and the paths. */
    private static final class Beside {
        final Map<Long, Usage> courses;
        final Map<Long, TraceText> texts;
        final Function<Long, Spans.Span> paths;

        Beside(Map<Long, Usage> courses, Map<Long, TraceText> texts, Function<Long, Spans.Span> paths) {
            this.courses = courses;
            this.texts = texts;
            this.paths = paths;
        }
    }

    private int details(Kind kind, Map<Long, Object[]> rows, Map<Long, Instant> sent, Beside beside, LongConsumer kept)
            throws SQLException, InterruptedException, Dropped {
        Companions.With first = companions.first(beside.courses != null, beside.texts != null);
        try {
            if (rows.values().stream().allMatch(Objects::isNull)) {
                write("job_info", kind == Kind.JDL ? Rows.JDL_FLAGS : Rows.TRACE_FLAGS, false, parameters(kind, rows, sent));
                return 0;
            }
            if (kind == Kind.JDL) return (int) (long) write("mon_jdls", Rows.JDLS, false, parameters(kind, rows, sent))[0];
            return traces(rows, sent, beside, first);
        } catch (SQLException e) {
            if (first.another() && refusesTheStatement(e)) return withoutATable(rows, sent, beside, first, kept, e); // every trace would fail like this one
            List<Long> jobs = new ArrayList<>(rows.keySet());
            if (jobs.size() == 1) {
                if (rows.get(jobs.get(0)) == null) throw e;
                return withLess(kind, jobs.get(0), rows, sent, beside, first, kept, e);
            }
            Map<Long, Object[]> half = new LinkedHashMap<>(rows);
            half.keySet().retainAll(jobs.subList(0, jobs.size() / 2));
            int written = details(kind, half, sent, beside, kept);
            half = new LinkedHashMap<>(rows);
            half.keySet().retainAll(jobs.subList(jobs.size() / 2, jobs.size()));
            return written + details(kind, half, sent, beside, kept);
        }
    }

    /** One statement for traces and, beside them, what `with` says. @return the rows of trace written */
    private int traces(Map<Long, Object[]> rows, Map<Long, Instant> sent, Beside beside, Companions.With with)
            throws SQLException, InterruptedException, Dropped {
        List<Object[]> columns = new ArrayList<>(Arrays.asList(parameters(Kind.TRACE, rows, sent)));
        Long[] jobs = rows.keySet().stream().filter(job -> rows.get(job) != null).toArray(Long[]::new);
        if (with.course != Companions.Part.NONE) {
            Map<Long, Usage> courses = with.course == Companions.Part.ALL ? beside.courses : Collections.emptyMap();
            columns.add(jobs);
            for (int c = 0; c < Usage.COLUMNS; c++) {
                int column = c;
                columns.add(Arrays.stream(jobs).map(job -> courses.getOrDefault(job, Usage.NONE).lists[column]).toArray(String[]::new));
            }
        }
        if (with.text != Companions.Part.NONE) {
            Long[] texted = Arrays.stream(jobs).filter(beside.texts::containsKey).toArray(Long[]::new);
            columns.add(texted);
            columns.add(Arrays.stream(texted).map(job -> String.valueOf(beside.texts.get(job).dictionary)).toArray(String[]::new));
            columns.add(Arrays.stream(texted).map(job -> packed(beside.texts.get(job), with).bytes).toArray(byte[][]::new));
            columns.add(Arrays.stream(texted).map(job -> packed(beside.texts.get(job), with).md5).toArray(String[]::new));
        }
        Object[] got = write("trace", Rows.traces(with.course != Companions.Part.NONE, with.text != Companions.Part.NONE), with.another(), columns.toArray(new Object[0][]));
        int written = (int) (long) got[0];
        if (with.course != Companions.Part.NONE) companions.courses((long) got[1], (long) got[2]);
        if (with.text == Companions.Part.ALL) {
            for (Long job : (Long[]) got[got.length - 1]) companions.text(beside.texts.get(job), packed(beside.texts.get(job), with));
        }
        int texted = beside.texts == null ? 0 : (int) rows.keySet().stream().filter(job -> rows.get(job) != null && beside.texts.containsKey(job)).count();
        companions.wrote(with, beside.courses != null, Math.min(written, texted), written);
        if (written > 0) missed(rows, beside, with); // else nothing was to be written beside them either
        return written;
    }

    /** What was read for the tables beside trace and has not got there whole: said by the path of each job it is of. */
    private void missed(Map<Long, Object[]> rows, Beside beside, Companions.With with) {
        for (Map.Entry<Long, Object[]> row : rows.entrySet()) {
            if (row.getValue() == null) continue;
            long job = row.getKey();
            if (beside.courses != null && with.course != Companions.Part.ALL && beside.courses.getOrDefault(job, Usage.NONE).lines > 0) {
                beside.paths.apply(job).failed("course_refused");
            }
            if (beside.texts != null && with.text != Companions.Part.ALL && beside.texts.containsKey(job)) beside.paths.apply(job).failed("text_not_kept");
        }
    }

    private static TraceText.Packed packed(TraceText text, Companions.With with) {
        return with.text == Companions.Part.EMPTY ? text.notMade : text.packed;
    }

    /** For one trace that the database has refused: with less beside it, the least that can be lost first. */
    private int withLess(Kind kind, long job, Map<Long, Object[]> row, Map<Long, Instant> sent, Beside beside, Companions.With first, LongConsumer kept, SQLException why)
            throws SQLException, InterruptedException, Dropped {
        boolean lines = beside.courses != null && beside.courses.getOrDefault(job, Usage.NONE).lines > 0;
        boolean text = beside.texts != null && beside.texts.containsKey(job);
        for (Companions.With with : Companions.less(first, lines, text)) {
            try {
                int written = traces(row, sent, beside, with);
                String ids = beside.paths.apply(job).ids();
                if (with.course == Companions.Part.EMPTY) Log.line("trace of %d: the database refuses its course, written with empty lists: %s%s", job, said(why), ids);
                if (with.text == Companions.Part.EMPTY) Log.line("trace of %d: the database refuses its text, written as not kept: %s%s", job, said(why), ids);
                companions.took(first, with, why);
                return written;
            } catch (SQLException e) {
                why = e;
            }
        }
        return refused(kind, job, sent, kept, beside.paths, why); // the row of trace itself
    }

    /** A statement that cannot be done, whatever is in the rows, and that names a table beside trace. */
    private int withoutATable(Map<Long, Object[]> rows, Map<Long, Instant> sent, Beside beside, Companions.With first, LongConsumer kept, SQLException why)
            throws SQLException, InterruptedException, Dropped {
        if (first.course != Companions.Part.NONE && first.text != Companions.Part.NONE) {
            // which of the two? Without one of them the statement is done, or a row in it is refused
            for (Companions.With with : List.of(new Companions.With(first.course, Companions.Part.NONE), new Companions.With(Companions.Part.NONE, first.text))) {
                try {
                    int written = traces(rows, sent, beside, with);
                    companions.took(first, with, why);
                    return written;
                } catch (SQLException e) {
                    if (refusesTheStatement(e)) continue;
                    companions.took(first, with, why);
                    return details(Kind.TRACE, rows, sent, beside, kept);
                }
            }
        }
        companions.took(first, new Companions.With(Companions.Part.NONE, Companions.Part.NONE), why);
        return details(Kind.TRACE, rows, sent, beside, kept);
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

    /** For one row that the database refuses for what is in it. */
    private int refused(Kind kind, long job, Map<Long, Instant> sent, LongConsumer kept, Function<Long, Spans.Span> paths, SQLException why)
            throws SQLException, InterruptedException, Dropped {
        refused++;
        Spans.Span path = paths.apply(job).failed("refused", why);
        if (kept != null) {
            Log.line("%s of %d: the database refuses the new row, the old one stays: %s%s", kind.label, job, said(why), path.ids());
            kept.accept(job);
            return 0;
        }
        Log.line("%s of %d: noted as done without a row, as the collector does with one it cannot write%s", kind.label, job, path.ids());
        return details(kind, Collections.singletonMap(job, null), sent, new Beside(null, null, paths), null);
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
