import java.io.Closeable;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The table job_status_changes, over one connection, used by one thread and opened again whenever it breaks; what else
 * that thread writes goes over it, too. A row is added and never changed. There is one partition for each day (UTC), so that
 * an old day is dropped whole, not deleted row by row: https://www.postgresql.org/docs/current/ddl-partitioning.html
 *
 * What the changes say of jobs goes into job_info in the same statement, if that is switched on: JobInfo.
 */
final class JobStatusTable implements Closeable {
    private static final String TABLE = "job_status_changes";
    private static final String SEQUENCE = TABLE + "_seq";
    /** Any numbers; they only have to be the same in every collector. */
    private static final long CREATING = 7_216_035_145L;
    private static final long DROPPING = 7_216_035_146L;
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;
    private static final Pattern PARTITION = Pattern.compile(TABLE + "_(\\d{8})");
    private static final Comparator<Changes.Change> BY_KEY = Comparator.<Changes.Change>comparingLong(c -> c.job).thenComparingLong(c -> c.time).thenComparingInt(c -> c.statusId);

    private static final String[] CREATE = {
        "CREATE SEQUENCE " + SEQUENCE,
        // Not an identity column: on partitioned tables those are supported only since PostgreSQL 17.
        "CREATE TABLE " + TABLE + " ("
                + "job_id bigint NOT NULL, "
                + "status_id integer NOT NULL, "
                + "status text NOT NULL, "
                + "status_time timestamptz NOT NULL, "
                + "host text, "
                + "written_at timestamptz NOT NULL DEFAULT now(), "
                + "seq bigint NOT NULL DEFAULT nextval('" + SEQUENCE + "'), "
                + "PRIMARY KEY (job_id, status_time, status_id)) "
                + "PARTITION BY RANGE (status_time)",
        "ALTER SEQUENCE " + SEQUENCE + " OWNED BY " + TABLE + ".seq",
        "CREATE INDEX " + TABLE + "_seq_idx ON " + TABLE + " (seq)",
        "COMMENT ON TABLE " + TABLE + " IS 'Every change of status of every ALICE job, as CERN reports it to MonALISA. Rows are added and never changed. One partition a day, UTC.'",
        "COMMENT ON COLUMN " + TABLE + ".job_id IS 'Number of the job in ALICE''s task queue'",
        "COMMENT ON COLUMN " + TABLE + ".status_id IS 'CERN''s number of the new status, as it came. It is in the key: a newer library may know more names'",
        "COMMENT ON COLUMN " + TABLE + ".status IS 'Name of the new status, as in job_info.status; UNKNOWN_n for a number without a name'",
        "COMMENT ON COLUMN " + TABLE + ".status_time IS 'When the job changed to it, by the clock of MonALISA, not ours'",
        "COMMENT ON COLUMN " + TABLE + ".host IS 'Host of the job as it came, NULL for NO_SITE. Not the site: thousands of hosts serve several'",
        "COMMENT ON COLUMN " + TABLE + ".written_at IS 'When the row was written'",
        "COMMENT ON COLUMN " + TABLE + ".seq IS 'For whoever loads the rows further. It has gaps, and with two writers a smaller number can become visible "
                + "after a larger one, up to the longest transaction (20 s) later: whoever reads by it has to look back a minute. After a failover, rows "
                + "that are written again can have numbers that a reader has passed already: whoever loads by it looks back by written_at, too'",
    };

    /** The key makes a repeat harmless: from the history after a start, or from a second collector. */
    private static final String CHANGES = "INSERT INTO " + TABLE + " (job_id, status_id, status, status_time, host) "
            + "SELECT job, id, status, to_timestamp(ms / 1000.0), host "
            + "FROM unnest(?::bigint[], ?::integer[], ?::text[], ?::bigint[], ?::text[]) AS change (job, id, status, ms, host) "
            + "ON CONFLICT (job_id, status_time, status_id) DO NOTHING";
    private static final String INSERT = CHANGES + " RETURNING (extract(epoch FROM status_time) * 1000)::bigint";
    private static final String INSERT_AND_JOB_INFO = JobInfo.together(CHANGES);
    private static final String INSERT_ALONE_FOR_JOB_INFO = JobInfo.alone(CHANGES);

    private final String url;
    private final Properties login = new Properties();
    private final Set<LocalDate> days = new HashSet<>(); // whose partitions are known to be there
    private final JobInfo jobInfo; // null: switched off
    private volatile Connection db;
    private volatile long busySince; // System.nanoTime, while a call is under way
    private volatile boolean busy;

    JobStatusTable(String url, String user, String password) {
        this(url, user, password, null);
    }

    /** @param jobInfo null: job_info is not written */
    JobStatusTable(String url, String user, String password, JobInfo jobInfo) {
        this.url = url;
        this.jobInfo = jobInfo;
        login.setProperty("user", user);
        login.setProperty("password", password);
        login.setProperty("ApplicationName", "jobs-collector");
        login.setProperty("connectTimeout", "5");
        login.setProperty("socketTimeout", "30");
        login.setProperty("tcpKeepAlive", "true");
        // after a failover the old primary may still answer, as a replica
        login.setProperty("targetServerType", "primary");
        // If this program's node vanishes, the server notices within a minute and gives up its locks. That is tcp_user_timeout:
        // where it is set, as in our database (3 minutes), Linux does not count the keepalives.
        login.setProperty("options", "-c lock_timeout=5s -c statement_timeout=20s -c idle_in_transaction_session_timeout=10s "
                + "-c tcp_keepalives_idle=30 -c tcp_keepalives_interval=10 -c tcp_keepalives_count=3 -c tcp_user_timeout=60000");
    }

    private void open() throws SQLException {
        if (db != null) return;
        Connection opened = DriverManager.getConnection(url, login);
        try (Statement s = opened.createStatement()) {
            s.execute(Time.IN_UTC);
        } catch (SQLException e) {
            opened.close();
            throw e;
        }
        db = opened;
        createIfMissing();
    }

    /** Two may start at once: whoever comes second waits for the lock, and finds it there. */
    private void createIfMissing() throws SQLException {
        try (Statement s = db.createStatement()) {
            if (exists(s, TABLE)) return;
            db.setAutoCommit(false);
            s.execute("SELECT pg_advisory_xact_lock(" + CREATING + ")");
            if (!exists(s, TABLE)) for (String statement : CREATE) s.execute(statement);
            db.commit();
            db.setAutoCommit(true);
        }
    }

    /**
     * A look into the catalog itself. `to_regclass` answers from the session's cache, which an advisory lock does not
     * refresh: after waiting for the other one, it still said that there is no table.
     */
    static boolean exists(Statement s, String table) throws SQLException {
        return yes(s, "SELECT EXISTS (SELECT FROM pg_class WHERE relname = '" + table + "' AND relnamespace = current_schema()::regnamespace)");
    }

    private static boolean yes(Statement s, String query) throws SQLException {
        try (ResultSet r = s.executeQuery(query)) {
            r.next();
            return r.getBoolean(1);
        }
    }

    /**
     * Makes the partition of a day, if it is not there: created beside the table and then attached, which unlike
     * CREATE TABLE ... PARTITION OF keeps nobody from reading or writing.
     */
    private void partition(LocalDate day) throws SQLException {
        if (days.contains(day)) return;
        String name = TABLE + "_" + DAY.format(day);
        db.setAutoCommit(false);
        try (Statement s = db.createStatement()) {
            s.execute("SELECT pg_advisory_xact_lock(" + CREATING + ")");
            // Attached, not merely there: a table of that name that is none of ours makes the next statement fail, loudly.
            if (!yes(s, "SELECT EXISTS (SELECT FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid "
                    + "WHERE i.inhparent = '" + TABLE + "'::regclass AND c.relname = '" + name + "')")) {
                s.execute("CREATE TABLE " + name + " (LIKE " + TABLE + " INCLUDING DEFAULTS INCLUDING CONSTRAINTS)");
                s.execute("ALTER TABLE " + TABLE + " ATTACH PARTITION " + name + " FOR VALUES FROM ('" + day + " 00:00:00+00') TO ('" + day.plusDays(1) + " 00:00:00+00')");
            }
            db.commit();
        }
        db.setAutoCommit(true);
        days.add(day);
    }

    private static LocalDate dayOf(long millis) {
        return Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate();
    }

    /** Tomorrow's is made a day ahead, so that midnight finds it there. */
    private void partitions(Set<LocalDate> needed) throws SQLException {
        LocalDate today = dayOf(System.currentTimeMillis());
        needed.add(today);
        needed.add(today.plusDays(1));
        for (LocalDate day : needed) partition(day);
    }

    /**
     * Makes the table, and the partitions that this batch needs. Apart from writing it: what fails here is no row's fault,
     * and no change may be given up for it.
     */
    void prepare(List<Changes.Change> batch) throws SQLException {
        busy();
        try {
            open();
            Set<LocalDate> needed = new TreeSet<>();
            for (Changes.Change c : batch) needed.add(dayOf(c.time));
            partitions(needed);
        } finally {
            busy = false;
        }
    }

    private void busy() {
        busySince = System.nanoTime();
        busy = true;
    }

    /**
     * Ends the connection if a call on it has taken longer than this; its thread then gets an error and tries again. For
     * another thread: a write into a dead connection waits in the kernel, where no timeout of Java's reaches it.
     */
    void breakOffAfter(long nanos) {
        Connection connection = db;
        if (!busy || connection == null || System.nanoTime() - busySince < nanos) return;
        busy = false;
        Log.line("the database has not answered for %.0f s: breaking the connection off", (System.nanoTime() - busySince) / 1e9);
        try {
            connection.abort(Runnable::run);
        } catch (SQLException e) {
            Log.line("that failed: %s", Log.sort(e));
        }
    }

    /**
     * Writes all of them or none, after prepare.
     *
     * @return for every row that is new, the time of its change in milliseconds
     */
    long[] write(List<Changes.Change> batch) throws SQLException {
        // In the order of the key, so that two writers cannot lock each other out.
        Changes.Change[] sorted = batch.toArray(new Changes.Change[0]);
        Arrays.sort(sorted, BY_KEY);
        busy();
        try {
            return insert(sorted);
        } catch (SQLException e) {
            // "no partition of relation found for row" is a check violation: someone has dropped one. Look again, once.
            if (!"23514".equals(e.getSQLState())) throw e;
            days.clear();
            prepare(batch);
            busy();
            return insert(sorted);
        } finally {
            busy = false;
        }
    }

    private long[] insert(Changes.Change[] sorted) throws SQLException {
        if (jobInfo == null) return run(INSERT, sorted, null);
        return jobInfo.write(db, (together, also) -> run(together ? INSERT_AND_JOB_INFO : INSERT_ALONE_FOR_JOB_INFO, sorted, also));
    }

    /** @param also reads what else each row of the answer says, after the time of the change; null: nothing */
    private long[] run(String statement, Changes.Change[] sorted, JobInfo.Also also) throws SQLException {
        try (PreparedStatement s = db.prepareStatement(statement)) {
            s.setArray(1, db.createArrayOf("bigint", Arrays.stream(sorted).map(c -> c.job).toArray(Long[]::new)));
            s.setArray(2, db.createArrayOf("integer", Arrays.stream(sorted).map(c -> c.statusId).toArray(Integer[]::new)));
            s.setArray(3, db.createArrayOf("text", Arrays.stream(sorted).map(c -> c.status).toArray(String[]::new)));
            s.setArray(4, db.createArrayOf("bigint", Arrays.stream(sorted).map(c -> c.time).toArray(Long[]::new)));
            s.setArray(5, db.createArrayOf("text", Arrays.stream(sorted).map(c -> c.host).toArray(String[]::new)));
            long[] added = new long[sorted.length];
            int n = 0;
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    if (also != null) also.read(r);
                    added[n++] = r.getLong(1);
                }
            }
            return Arrays.copyOf(added, n);
        }
    }

    /**
     * Whether job_info is owed something and it is time to try that. Only over a connection that is there: a new one behind
     * the back of the changes would keep their writer from learning of a failover.
     */
    boolean owedDue() {
        return jobInfo != null && db != null && jobInfo.due();
    }

    /** What job_info is still owed, one portion of it: only where owedDue() has just said so. */
    void writeOwed() throws SQLException {
        busy();
        try {
            jobInfo.writeOwed(db);
        } finally {
            busy = false;
        }
    }

    /**
     * The newest change in the table, whoever has written it, in milliseconds; 0 if there is none. Makes the table and the
     * partitions of today and tomorrow, if they are missing. By seq, which has an index: of the last thousand rows.
     */
    long newest() throws SQLException {
        busy();
        try {
            open();
            partitions(new TreeSet<>());
            try (Statement s = db.createStatement();
                    ResultSet r = s.executeQuery("SELECT coalesce((extract(epoch FROM max(status_time)) * 1000)::bigint, 0) "
                            + "FROM (SELECT status_time FROM " + TABLE + " ORDER BY seq DESC LIMIT 1000) newest")) {
                r.next();
                return r.getLong(1);
            }
        } finally {
            busy = false;
        }
    }

    /** Of these jobs and times, the times of those that the table does not have, whatever their status. */
    long[] missing(List<long[]> changes) throws SQLException {
        busy();
        try (PreparedStatement s = prepared("SELECT ms FROM (SELECT DISTINCT job, ms FROM unnest(?::bigint[], ?::bigint[]) AS of (job, ms)) past "
                + "WHERE NOT EXISTS (SELECT FROM " + TABLE + " WHERE job_id = past.job AND status_time = to_timestamp(past.ms / 1000.0))")) {
            s.setArray(1, db.createArrayOf("bigint", changes.stream().map(c -> c[0]).toArray(Long[]::new)));
            s.setArray(2, db.createArrayOf("bigint", changes.stream().map(c -> c[1]).toArray(Long[]::new)));
            try (ResultSet r = s.executeQuery()) {
                List<Long> times = new ArrayList<>();
                while (r.next()) times.add(r.getLong(1));
                return times.stream().mapToLong(Long::longValue).toArray();
            }
        } finally {
            busy = false;
        }
    }

    /** What else the thread that writes the changes has to say over this connection. */
    interface Work<T> {
        T with(Connection db) throws SQLException;
    }

    <T> T use(Work<T> work) throws SQLException {
        busy();
        try {
            open();
            return work.with(db);
        } finally {
            if (db != null) asFound();
            busy = false;
        }
    }

    /**
     * Back as the changes expect it, or broken for their next call to see. Never a new connection behind their back: the
     * writer would not learn of a failover, and not write again what a replica may not have had.
     */
    private void asFound() {
        try {
            if (db.isClosed() || db.getAutoCommit()) return;
            db.rollback();
            db.setAutoCommit(true);
        } catch (SQLException e) {
            try {
                db.close();
            } catch (SQLException also) {
                // it is gone either way
            }
        }
    }

    private PreparedStatement prepared(String statement) throws SQLException {
        open();
        return db.prepareStatement(statement);
    }

    /**
     * Drops the partitions whose whole day is more than `keepDays` days ago.
     *
     * @return how many
     */
    int dropOlderThan(int keepDays) throws SQLException {
        open();
        Instant oldest;
        // The database's clock, not ours: a program whose clock is ahead must not drop what is young.
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT (extract(epoch FROM now()) * 1000)::bigint")) {
            r.next();
            oldest = Instant.ofEpochMilli(r.getLong(1)).minus(keepDays, ChronoUnit.DAYS);
        }
        List<String> old = new ArrayList<>();
        List<LocalDate> oldDays = new ArrayList<>();
        try (Statement s = db.createStatement();
                ResultSet r = s.executeQuery("SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid WHERE i.inhparent = '" + TABLE + "'::regclass")) {
            while (r.next()) {
                Matcher name = PARTITION.matcher(r.getString(1));
                if (!name.matches()) continue;
                LocalDate day;
                try {
                    day = LocalDate.parse(name.group(1), DAY);
                } catch (DateTimeParseException e) {
                    continue; // eight digits that are no date: none of ours
                }
                if (day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).isAfter(oldest)) continue;
                old.add(name.group());
                oldDays.add(day);
            }
        }
        int dropped = 0;
        for (int i = 0; i < old.size(); i++) {
            days.remove(oldDays.get(i));
            try {
                if (drop(old.get(i))) dropped++;
            } catch (SQLException e) {
                // Tried again in an hour; the writing goes on.
                Log.line("%s cannot be dropped: %s", old.get(i), Log.said(e));
                if (db.isClosed()) throw e;
                if (!db.getAutoCommit()) db.rollback();
                db.setAutoCommit(true);
            }
        }
        return dropped;
    }

    /**
     * Whoever reads that day keeps it until the next time. Nobody waits for us long: DROP locks the whole table, and
     * whoever comes after our wish for that lock waits behind it.
     */
    private boolean drop(String partition) throws SQLException {
        db.setAutoCommit(false);
        boolean done = false;
        try (Statement s = db.createStatement()) {
            // One of two collectors is enough.
            if (yes(s, "SELECT pg_try_advisory_xact_lock(" + DROPPING + ")") && exists(s, partition)) {
                s.execute("LOCK TABLE " + partition + " IN ACCESS EXCLUSIVE MODE NOWAIT");
                // shorter than the server's deadlock check, so that a reader of the whole table is never the one to be ended
                s.execute("SET LOCAL lock_timeout = '500ms'");
                s.execute("DROP TABLE " + partition);
                done = true;
            }
            db.commit();
        } catch (SQLException e) {
            if (!"55P03".equals(e.getSQLState())) throw e; // lock_not_available
            Log.line("%s is in use, dropped another time", partition);
            db.rollback();
            done = false;
        }
        db.setAutoCommit(true);
        return done;
    }

    @Override
    public void close() {
        try {
            if (db != null) db.close();
        } catch (SQLException e) {
            // it is gone either way
        }
        db = null;
        days.clear();
    }
}
