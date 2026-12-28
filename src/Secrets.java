import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Looks for what gives access to something, by kinds, in a text that Mask has been over: the second net (docs/decisions/0013).
 * A text in which one is found is not written. When in doubt, it is found: a text too many withheld is no harm.
 *
 * The kinds began as those of the search that was run beside the mask on real texts (27 and 28 December 2026), and go further:
 * what a review found that both nets let through is here, as Mask stays as it was proved. A masked value counts as done only
 * where nothing of the value can follow it. No kind may take long on a text made to hurt, as any user of the Grid can write
 * into a trace: the parts that could run to the end of a text are bounded, at Mask's bounds or more, and the one for a JWT
 * looks at each word once.
 */
final class Secrets {
    private static final Map<String, Pattern> KINDS = new LinkedHashMap<>();
    /** No secrets, so no reason to withhold a text; but none of them has a place in a dictionary. */
    private static final Set<String> NO_SECRET = Set.of("path of a proxy", "a variable of the environment with a value");

    private static final String ONE = "<masked(?: envelope)?>";
    /**
     * Not: a whole mask, and others behind it, with a blank, a quote or the end behind them. Whatever else follows a mask can be
     * the rest of the value: Mask stops at , ; & and others.
     */
    private static final String NOT_DONE = "(?!" + ONE + "(?:" + ONE + "|%0[AaDd]|\\\\[nr])*+(?=[\\s\"']|$))";
    /** A name of a secret, with what can stand behind it in the name. */
    private static final String PASSWORD = "(?:pass(?:word|wd|phrase)?|pwd)";
    private static final String SECRET = "secret[\\w-]{0,200}+";
    private static final String TOKEN = "token[\\w-]{0,200}+";
    // the look ahead only spares the time of trying each name at every place
    private static final String KEY = "(?=[apes])(?:api|access|private|encryption|ssh|auth)[_-]?key[\\w-]{0,200}+";
    /** Between a name and its value: = or :, with quotes around it, which can stand behind a backslash. */
    private static final String IS = "(?:\\\\?[\"'])?\\s*+[=:]\\s*+(?:\\\\?[\"'])?";

    /** What paths begin with. */
    private static final String ROOT = "(?:alice|eos|cvmfs|home|tmp|var|opt|usr|data|scratch|pool|lustre|gpfs|mnt|srv|afs|grid|storage|pnfs|dpm|castor|store|xrootd)";
    /** Where a line begins, or in it a message; and where it ends. */
    private static final String LINE = "(?:^|\\n|\\]: ?)[ \\t]*+";
    private static final String LINE_ENDS = "[ \\t\\r]*+(?=\\n|$)";
    /** A line, or what a cut has left of one, of nothing but the characters of base64. */
    private static final String ALONE = "[A-Za-z0-9+/]{4,}+={0,2}+[ \\t\\r]*+";

    static {
        kind("password with a value", "(?i)" + PASSWORD + IS + NOT_DONE + "[^\\s\"']{3,}");
        kind("a secret as an argument", "(?i)--?(?:" + PASSWORD + "|secret[\\w-]{0,30}+|token|api[_-]?key|authz)\\s+" + NOT_DONE + "[^\\s-]\\S{2,}");
        kind("secret with a value", "(?i)" + SECRET + IS + NOT_DONE + "[^\\s\"']{4,}");
        kind("token with a value", "(?i)" + TOKEN + IS + NOT_DONE + "[^\\s\"']{6,}");
        kind("key with a value", "(?i)" + KEY + IS + NOT_DONE + "[^\\s\"']{6,}");
        // whatever stands in quotes behind such a name, blanks and all, but a mask by itself
        kind("a secret in quotes", "(?i)(?=[apset])(?:" + PASSWORD + "|" + SECRET + "|" + TOKEN + "|" + KEY + ")(?:\\\\?[\"'])?\\s*+[=:]\\s*+(\\\\?[\"'])(?!(?:" + ONE + ")++\\1)[^\"'\\n]{3,}");
        kind("Bearer or Basic authorization", "(?i)\\b(?:bearer|basic)\\s+(?:" + NOT_DONE + "<masked|[A-Za-z0-9._~+/=%-]{12,})");
        kind("an authorization or a cookie", "(?i)\\b(?:authorization|cookie)(?:\\\\?[\"'])?\\s*+[=:]\\s*+(?:\\\\?[\"'])?(?:(?:bearer|basic|token|apikey|key)\\s+)?+"
                + NOT_DONE + "[^\\s\"']{6,}");
        // a word with eyJ and 8 characters or more behind it, then a dot and 8 more
        kind("JWT", "(?<![A-Za-z0-9_-])(?=[A-Za-z0-9_-]*?eyJ[A-Za-z0-9_-]{8})[A-Za-z0-9_-]++\\.[A-Za-z0-9_-]{8}");
        kind("a macaroon", "MDAx[A-Za-z0-9_-]{20,}");
        kind("PEM block", "-----\\s?(?:BEGIN|END)[ +%]");
        // done only where the address goes on behind the mask's @ with no other one
        kind("user:password@ in an address", "://[^/\\s:@]{1,200}+:(?!" + ONE + "@[^\\s\"'/@]*+(?=[\\s\"'/]|$))[^/\\s]{1,2000}?@");
        kind("signed access of a storage (authz, envelope)", "(?i)(?:authz|signature)(?:\\\\?[\"'])?\\s{0,5}+(?:[=:]|%3d)\\s{0,5}+(?:\\\\?[\"'])?" + NOT_DONE
                + "(?:<masked|[^\\s\"'&<>]{3,})|SEALED(?: |\\+|%20)(?:CIPHER|ENVELOPE)");
        kind("key of a cloud", "\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b|\\bgh[pousr]_[A-Za-z0-9]{20,}|\\bssh-(?:rsa|ed25519) AAAA");
        kind("long random text after =", "=[\"']?(?=[A-Za-z0-9+/_-]*[0-9])(?=[A-Za-z0-9+/_-]*[a-z])(?=[A-Za-z0-9+/_-]*[A-Z])[A-Za-z0-9+_-]{24,}");
        kind("long random text anywhere (40 or more, mixed)", "(?<![A-Za-z0-9+/_.-])(?=[A-Za-z0-9+]*[0-9])(?=[A-Za-z0-9+]*[a-z])(?=[A-Za-z0-9+]*[A-Z])[A-Za-z0-9+]{40,}={0,2}(?![A-Za-z0-9/_.-])");
        // no path: that begins like /alice/, also behind the number of a port, as in root://se:1094//eos/
        kind("a line of base64", "(?:^|[\\s\"'\\\\:|\\[\\]>-]|%0[Aa]|\\\\n)(?=\\S{0,80}[0-9])(?=\\S{0,80}[a-z])(?=\\S{0,80}[A-Z])"
                + "(?![0-9]{0,5}/{0,4}" + ROOT + "/)"
                + "[A-Za-z0-9+/]{60,}={0,2}(?![A-Za-z0-9/])");
        // Of an envelope that is cut, Mask leaves a line without a digit, and the short piece of the line in which the cut is. A line
        // of nothing else than such characters needs no digit here; and beside a line that is masked as a whole it needs no length.
        kind("a line of nothing but base64", LINE + "(?=\\S{0,80}[a-z])(?=\\S{0,80}[A-Z])(?!/?" + ROOT + "/)[A-Za-z0-9+/]{40,}+={0,2}+" + LINE_ENDS);
        kind("a line beside a masked one", LINE + ALONE + "\\n[ \\t]*+<masked>" + LINE_ENDS + "|" + LINE + "<masked>[ \\t\\r]*+\\n[ \\t]*+" + ALONE + "(?=\\n|$)");
        kind("password of the monitoring", "APMON_CONFIG=[\"']?[^\\s\"'&;|]{1,2000}+[ \\t]++(?:" + NOT_DONE + "<masked|(?![<&;|-])[^\\s\"'&;|]+)"
                // and a word behind the masked one: of the next destination
                + "|APMON_CONFIG=[\"']?[^\\s\"'&;|]{1,2000}+[ \\t]++" + ONE + "[ \\t]++(?![<&;|-])[^\\s\"'&;|]");
        kind("path of a proxy", "x509up|X509_USER_PROXY");
        kind("a variable of the environment with a value", "(?<![A-Za-z0-9_&?])[A-Z][A-Z0-9_]{3,}=\\S+");
    }

    private Secrets() {
    }

    private static void kind(String name, String regex) {
        KINDS.put(name, Pattern.compile(regex));
    }

    /** The kinds for which a text is withheld, as they are named there and in the metrics. */
    static List<String> kinds() {
        return KINDS.keySet().stream().filter(name -> !NO_SECRET.contains(name)).collect(java.util.stream.Collectors.toList());
    }

    /** @return the first kind of a secret that is in the text, or null */
    static String in(String text) {
        return first(text, NO_SECRET);
    }

    /** As `in`, and what is no secret by itself, too: a path of a proxy, a variable with its value. */
    static String anythingIn(String text) {
        return first(text, Collections.emptySet());
    }

    private static String first(String text, Set<String> but) {
        for (Map.Entry<String, Pattern> kind : KINDS.entrySet()) {
            if (!but.contains(kind.getKey()) && kind.getValue().matcher(text).find()) return kind.getKey();
        }
        return null;
    }
}
