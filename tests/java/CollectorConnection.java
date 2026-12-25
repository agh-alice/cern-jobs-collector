import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * What a failure of something else that goes over the writer's connection leaves behind for the changes: the connection as
 * it was, or one that is broken for all to see. args[0]: the database's address for JDBC.
 */
public final class CollectorConnection {
    public static void main(String[] args) throws SQLException {
        JobStatusTable table = new JobStatusTable(args[0], "mon_user", "unused");
        table.newest();
        try {
            table.use(db -> {
                db.setAutoCommit(false);
                return run(db, "SELECT 1 / 0");
            });
        } catch (SQLException e) {
            // meant to fail: in a transaction of its own
        }
        table.newest();
        System.out.println("left as found: " + table.use(Connection::getAutoCommit));
        boolean failed = false;
        try {
            table.use(db -> run(db, "SELECT pg_terminate_backend(pg_backend_pid())"));
        } catch (SQLException e) {
            failed = true;
        }
        System.out.println("its own statement fails: " + failed);
        boolean noticed = false;
        try {
            table.newest();
        } catch (SQLException e) {
            noticed = true;
        }
        System.out.println("the changes notice: " + noticed);
    }

    private static boolean run(Connection db, String statement) throws SQLException {
        try (Statement s = db.createStatement()) {
            return s.execute(statement);
        }
    }
}
