import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** What is asked of trace_text and its dictionaries besides the writing, which is Landing's. */
final class TextTables {
    private TextTables() {
    }

    /** The newest dictionary, if its number is above this one; else null. */
    static TraceText.Words newerWords(Connection db, int known) throws SQLException {
        String query = "SELECT dictionary, words, packed_mean FROM trace_text_dictionary WHERE dictionary > ? ORDER BY dictionary DESC LIMIT 1";
        try (PreparedStatement s = db.prepareStatement(query)) {
            s.setInt(1, known);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) return null;
                double madeAt = r.getDouble(3);
                return new TraceText.Words(r.getInt(1), r.getBytes(2), r.wasNull() ? Double.NaN : madeAt);
            }
        }
    }

    /**
     * @param madeAt the bytes a text took packed with it, in the mean
     * @return the number of the new dictionary: the next one. None is ever changed
     */
    static int addWords(Connection db, byte[] words, double madeAt) throws SQLException {
        try (Statement s = db.createStatement()) {
            // on the disk before anybody packs with it, also where the database is set not to wait: without its dictionary no text
            // can be unpacked
            s.execute("SET synchronous_commit = on");
        }
        String insert = "INSERT INTO trace_text_dictionary (dictionary, words, made_at, packed_mean) "
                + "SELECT coalesce(max(dictionary), 0) + 1, ?, now(), ? FROM trace_text_dictionary RETURNING dictionary";
        try (PreparedStatement s = db.prepareStatement(insert)) {
            s.setBytes(1, words);
            s.setDouble(2, madeAt);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return r.getInt(1);
            }
        }
    }

    /** The bytes of a job's text, unpacked and checked; null where it has none. */
    static byte[] textOf(Connection db, long job) throws SQLException {
        String query = "SELECT t.packed, d.words, t.md5 FROM trace_text t JOIN trace_text_dictionary d USING (dictionary) WHERE t.job_id = ?";
        try (PreparedStatement s = db.prepareStatement(query)) {
            s.setLong(1, job);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? TraceText.unpacked(r.getBytes(1), r.getBytes(2), r.getString(3)) : null;
            }
        }
    }
}
