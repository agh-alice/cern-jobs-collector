import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Takes out of the text of a trace what gives access to something, before the text is kept. What was found in real texts (27 and
 * 28 December 2026): the envelopes with which CERN lets a job read or write one file, in one text of 50 to 900, where the
 * command of a failed copy is printed whole. They give access to files, so nothing of them may be kept. The other kinds were
 * not found, and are here because a program can print one tomorrow.
 *
 * A whole envelope goes by itself, and the names of the files beside it stay. Of one that is not whole, as a message can begin
 * or end in the middle, everything goes from there to the end of the message, or from its beginning to there: a mask that knew
 * only whole ones left pieces of it.
 */
final class Mask {
    static final String ENVELOPE = "<masked envelope>";
    static final String VALUE = "<masked>";

    private static final String BEGIN = "-----BEGIN";
    private static final String DASHES = "-----";
    /** The longest envelope that is looked for its end; one is some 1,500 characters. */
    private static final int LONGEST = 20_000;
    /** Where a message begins: its time and its tag. */
    private static final Pattern MESSAGE = Pattern.compile("(?:^|\\n)[ \\t]*\\d{9,11} \\[[^\\]\\n]{0,12}\\]: ?");
    /** An end that is whole, or any other sign of an envelope. A blank can be written + or %20. */
    private static final Pattern SIGN = Pattern.compile("(-----END[ +%][A-Z +%0-9]{2,60}-----)|-----\\s?(?:BEGIN|END)|SEALED|(?:CIPHER|ENVELOPE)-----");

    /** Each with its value in the last place: what stands before it, group 1, stays. */
    private static final Pattern[] VALUES = {
        Pattern.compile("(?i)\\b((?:authz|signature)=)(?!<masked)[^\\s\"'&<>]{1,20000}"),
        Pattern.compile("(?i)((?:pass(?:word|wd|phrase)?|pwd|secret\\w{0,30}|token\\w{0,30}|(?:api|access|private|encryption|ssh|auth)[_-]?key\\w{0,30})[\"']?\\s{0,5}[=:]\\s{0,5}[\"']?)(?!<masked)[^\\s\"',;&<>]{3,20000}"),
        Pattern.compile("(?i)(\\s--?(?:pass(?:word|wd|phrase)?|pwd)\\s{1,5})(?!<masked)[^\\s-]\\S{2,2000}"),
        Pattern.compile("(?i)\\b((?:bearer|basic)\\s{1,5})[A-Za-z0-9._~+/=-]{12,20000}"),
        Pattern.compile("(://[^/\\s:@]{1,200}:)[^/\\s@]{1,2000}(?=@)"),
        Pattern.compile("()(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{8,20000}+\\.[A-Za-z0-9_-]{8,20000}+(?:\\.[A-Za-z0-9_-]{0,20000}+)?"),
        Pattern.compile("()\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"),
        Pattern.compile("()\\bgh[pousr]_[A-Za-z0-9]{20,2000}"),
        Pattern.compile("(\\bssh-(?:rsa|ed25519) )AAAA[A-Za-z0-9+/=]{0,20000}"),
        // MonALISA's destinations, "host:port password" (ApMon, destPasswds): the hosts stay, in quotes all behind the first goes
        Pattern.compile("(\\bAPMON_CONFIG=[\"'][^\\s\"']{1,300}+[ \\t]{1,5}+)(?!<masked)[^\"'\\n]{1,2000}(?=[\"'])"),
        Pattern.compile("(\\bAPMON_CONFIG=[^\\s\"'&;|]{1,300}+[ \\t]{1,5}+)(?![&;|<-])[^\\s\"'&;|]{1,300}"),
        // a line of base64, by itself: of an envelope of which neither the beginning nor the end is there. No path: that begins
        // like /alice/ (some have a +, seen on 28 December), or it has a dot, a dash or a _
        Pattern.compile("((?:^|[\\s\"'\\\\-]|\\\\n|%0A))(?=[^\\s]{0,80}[0-9])(?=[^\\s]{0,80}[a-z])(?=[^\\s]{0,80}[A-Z])(?!/?(?:alice|eos|cvmfs|home|tmp|var|opt|usr|data|scratch|pool|lustre|gpfs|mnt|srv|afs|grid|storage)/)[A-Za-z0-9+/%]{48,20000}+={0,2}(?![A-Za-z0-9/_.])"),
        // long, with small and capital letters and digits, and no part of a path or a name: nothing that a reader could use
        Pattern.compile("()(?<![A-Za-z0-9+/_.-])(?=[A-Za-z0-9+]{0,200}[0-9])(?=[A-Za-z0-9+]{0,200}[a-z])(?=[A-Za-z0-9+]{0,200}[A-Z])[A-Za-z0-9+]{40,20000}={0,2}(?![A-Za-z0-9/_.-])"),
        Pattern.compile("(=[\"']?)(?=[A-Za-z0-9+/_-]{0,200}[0-9])(?=[A-Za-z0-9+/_-]{0,200}[a-z])(?=[A-Za-z0-9+/_-]{0,200}[A-Z])[A-Za-z0-9+_-]{24,20000}")};

    private Mask() {
    }

    /** @return the text without them; the same text, not a copy, where there is none */
    static String of(String text) {
        String out = envelopes(text);
        for (Pattern p : VALUES) {
            // most texts have none: then nothing is copied
            if (p.matcher(out).find()) out = p.matcher(out).replaceAll("$1" + VALUE);
        }
        return out;
    }

    /** For the trial only: which of them touch a text, by their number in VALUES; "envelope" for those. */
    static List<String> why(String text) {
        List<String> why = new ArrayList<>();
        String out = envelopes(text);
        if (!out.equals(text)) why.add("envelope");
        for (int i = 0; i < VALUES.length; i++)
            if (VALUES[i].matcher(out).find()) {
                why.add("value " + i);
                out = VALUES[i].matcher(out).replaceAll("$1" + VALUE);
            }
        return why;
    }

    /** Message by message, as an envelope never goes on in the next one. */
    private static String envelopes(String text) {
        if (!SIGN.matcher(text).find()) return text;
        StringBuilder out = new StringBuilder(text.length());
        int from = 0;
        for (Matcher m = MESSAGE.matcher(text); m.find();) {
            out.append(ofMessage(text.substring(from, m.start()))).append(text, m.start(), m.end());
            from = m.end();
        }
        return out.append(ofMessage(text.substring(from))).toString();
    }

    private static String ofMessage(String message) {
        if (!SIGN.matcher(message).find()) return message;
        StringBuilder out = new StringBuilder();
        int from = 0;
        for (int begin = message.indexOf(BEGIN); begin >= 0; begin = message.indexOf(BEGIN, from)) {
            // everything is looked for up to the next header only: so a text full of headers takes no longer than another
            int another = message.indexOf(BEGIN, begin + BEGIN.length());
            int limit = another < 0 ? message.length() : another;
            int named = message.indexOf(DASHES, begin + BEGIN.length());
            int end = -1;
            if (named >= 0 && named < limit && named - begin <= 70) {
                String last = "-----END" + message.substring(begin + BEGIN.length(), named) + DASHES;
                end = message.substring(named, Math.min(limit, Math.max(named, begin + LONGEST))).indexOf(last);
                if (end >= 0) end += named + last.length();
            }
            out.append(message, from, begin).append(ENVELOPE);
            from = end >= 0 ? end : another; // not whole: what follows goes, to the next one or to the end of the message
            if (from < 0) break;
        }
        if (from >= 0) out.append(message, from, message.length());
        // What is there of an envelope now had no beginning
        int rest = -1;
        for (Matcher m = SIGN.matcher(out); m.find();) rest = m.group(1) != null ? m.end() : Integer.MAX_VALUE;
        if (rest < 0) return out.toString();
        return ENVELOPE + (rest == Integer.MAX_VALUE ? "" : out.substring(rest));
    }
}
