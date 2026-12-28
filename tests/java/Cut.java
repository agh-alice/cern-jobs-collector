import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.regex.Pattern;

/**
 * test_text_units.py runs it, on its own: it takes half a minute.
 *
 * A made-up command with two envelopes, begun and cut off at every place, both at once too, and written in several ways: is
 * there a piece of the content left behind the mask? A piece: 48 characters in a row of the 64 of a
 * line, or 16 where a sign of an envelope still stands beside it. Shorter ones without any sign cannot be told from other words,
 * and nobody can use them: it takes both envelopes, whole.
 */
public class Cut {
    private static String line(Random r, int n) {
        String of = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < n; i++) s.append(of.charAt(r.nextInt(64)));
        return s.toString();
    }

    public static void main(String[] args) {
        Random r = new Random(1);
        String[] content = {line(r, 64), line(r, 64), line(r, 43) + "=", line(r, 64), line(r, 64), line(r, 22) + "=="};
        String cipher = "-----BEGIN SEALED CIPHER-----\n" + content[0] + "\n" + content[1] + "\n" + content[2] + "\n-----END SEALED CIPHER-----\n";
        String envelope = "-----BEGIN SEALED ENVELOPE-----\n" + content[3] + "\n" + content[4] + "\n" + content[5] + "\n-----END SEALED ENVELOPE-----\n";
        String pass = cipher + envelope;
        Map<String, String> written = new LinkedHashMap<>();
        written.put("lines", pass);
        written.put("lines with \\r", pass.replace("\n", "\r\n"));
        written.put("\\n as two characters", pass.replace("\n", "\\n"));
        written.put("in one line", pass.replace("\n", " "));
        written.put("nothing between", pass.replace("\n", ""));
        written.put("as in an address, %0A and %20", pass.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D").replace(" ", "%20").replace("\n", "%0A"));
        written.put("as in an address, + for a blank", pass.replace("+", "%2B").replace(" ", "+").replace("\n", "%0A"));
        int all = 0;
        for (Map.Entry<String, String> w : written.entrySet()) {
            String command = "xrdcp -f root://se.example.org//d/f?authz=" + w.getValue() + " /tmp/f";
            int tried = 0, left = 0;
            String example = null;
            int step = 3; // both ends at once: every third place of each
            for (int from = 0; from < command.length(); from++) {
                for (int to = command.length(); to > from; to -= from == 0 || to == command.length() ? 1 : step) {
                    if (from % step != 0 && to < command.length()) break;
                    String part = command.substring(from, to);
                    String out = Mask.of("1700000000 [trace     ]: before\n1700000001 [trace     ]: " + part + "\n1700000002 [trace     ]: after");
                    tried++;
                    if (!out.startsWith("1700000000 [trace     ]: before\n") || !out.endsWith("\n1700000002 [trace     ]: after")) throw new IllegalStateException("a line beside it is gone: " + out);
                    boolean piece = false, signs = out.matches("(?s).*(?:SEALED|-----(?:BEGIN|END)|CIPHER-|ENVELOPE-).*");
                    for (String c : content) for (int i = 0, n = signs ? 16 : 48; i + n <= c.length() && !piece; i += 4) piece = out.contains(c.substring(i, i + n).replace("+", w.getKey().startsWith("as in") ? "%2B" : "+").replace("/", w.getKey().contains("%20") ? "%2F" : "/"));
                    if (piece) {
                        left++;
                        if (example == null) example = "from " + from + " to " + to + " of " + command.length() + ": " + out.replaceAll("[A-Za-z0-9+/]{12,}", "<long>").replace("\n", "~");
                    }
                }
            }
            all += left;
            System.out.println(left + " of " + tried + " left, written: " + w.getKey() + (example == null ? "" : " | first: " + example));
        }
        System.out.println(all == 0 ? "nothing left anywhere" : "LEFT: " + all);
    }
}
