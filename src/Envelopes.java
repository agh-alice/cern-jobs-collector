import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether an envelope of a text stands over several messages: its header left open in one, and its end or lines of it in later
 * ones. The mask takes one message at a time, as CERN's programs write an envelope, and of such pieces the short last lines get
 * past it and the search behind it (found by a review, on made-up ones). So a text where that looks so is withheld as a whole.
 */
final class Envelopes {
    /** The kind under which such a text is withheld. */
    static final String SPLIT = "an envelope over several messages";
    /** So many characters after a header left open, or before an end without one, its other lines are looked for: as Mask. */
    private static final int SPAN = 20_000;
    /** Where a message begins: its time and its tag, as Mask reads them. */
    private static final Pattern MESSAGE = Pattern.compile("[ \\t]*\\d{9,11} \\[[^\\]\\n]{0,12}\\]:");
    /** The first or the last line of an envelope, or of a key, also as in an address. */
    private static final Pattern EDGE = Pattern.compile("-----(?:\\s|\\+|%20)?(BEGIN|END)");
    /** A line that can be one of an envelope's: base64 alone, behind a mark or two and before a dot or a mark. */
    private static final Pattern BASE64 = Pattern.compile("[ \\t:|\\[\\]>]*+(?:[A-Za-z]{1,12}[:|\\]>][ \\t:|\\[\\]>]*+)?+[A-Za-z0-9+/%]{16,}+={0,2}+[._| \\t\\r]*+");

    private Envelopes() {
    }

    /** One pass over the lines, and nothing is copied: the text can be of 64 MB. */
    static boolean overSeveralMessages(String text) {
        if (!text.contains("-----")) return false;
        Matcher message = MESSAGE.matcher(text), base64 = BASE64.matcher(text), edge = EDGE.matcher(text);
        int open = -1; // where a header stands that the message at hand has not closed
        int left = -1; // where an earlier message has left one open
        int lines = -1; // where the last line of base64 of an earlier message stood
        int here = -1; // ... and of the message at hand
        for (int at = 0, end; at < text.length(); at = end + 1) {
            end = text.indexOf('\n', at);
            if (end < 0) end = text.length();
            int body = at;
            if (message.region(at, end).lookingAt()) {
                if (open >= 0) left = open;
                if (here >= 0) lines = here;
                open = -1;
                here = -1;
                body = message.end();
            }
            if (base64.region(body, end).matches()) {
                if (left >= 0 && body - left <= SPAN) return true; // lines that follow a header left open
                here = body;
            }
            for (edge.region(body, end); edge.find();) {
                if (edge.group(1).equals("BEGIN")) open = edge.start();
                else if (open >= 0) open = -1; // closed in its own message
                else if (left >= 0 && edge.start() - left <= SPAN) return true; // the end that follows it
                else if (lines >= 0 && edge.start() - lines <= SPAN) return true; // an end without its header, after such lines
            }
        }
        return false;
    }
}
