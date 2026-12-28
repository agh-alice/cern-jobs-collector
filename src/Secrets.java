import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Looks for what gives access to something, by kinds, in a text that Mask has been over: the second net (docs/decisions/0013).
 * A text in which one is found is not written. The kinds are those of the search that was run beside the mask on real texts
 * (27 and 28 December 2026), but for five of them, whose time grew with the square of the length on texts made to hurt (53 s
 * for 100 kB of "secretsecret...", hours for a mebibyte): any user of the Grid can write into a trace. There the parts that
 * could run to the end of a text are bounded, at Mask's bounds or more, and the one for a JWT looks at each word once.
 */
final class Secrets {
    private static final Map<String, Pattern> KINDS = new LinkedHashMap<>();
    /** No secrets, so no reason to withhold a text; but none of them has a place in a dictionary. */
    private static final Set<String> NO_SECRET = Set.of("path of a proxy", "a variable of the environment with a value");

    static {
        kind("password with a value", "(?i)(?:pass(?:word|wd|phrase)?|pwd)[\"']?\\s*[=:]\\s*[\"']?(?!<masked)[^\\s\"']{3,}");
        kind("password as an argument", "(?i)--?(?:pass(?:word|wd|phrase)?|pwd)\\s+(?!<masked)[^\\s-]\\S{2,}");
        kind("secret with a value", "(?i)secret\\w{0,200}+[\"']?\\s*[=:]\\s*[\"']?(?!<masked)[^\\s\"']{4,}");
        kind("token with a value", "(?i)token\\w{0,200}+[\"']?\\s*[=:]\\s*[\"']?(?!<masked)[^\\s\"']{6,}");
        kind("key with a value", "(?i)(?:api|access|private|encryption|ssh|auth)[_-]?key\\w{0,200}+[\"']?\\s*[=:]\\s*[\"']?(?!<masked)[^\\s\"']{6,}");
        kind("Bearer or Basic authorization", "(?i)\\b(?:bearer|basic)\\s+[A-Za-z0-9._~+/=-]{12,}");
        // a word with eyJ and 8 characters or more behind it, then a dot and 8 more
        kind("JWT", "(?<![A-Za-z0-9_-])(?=[A-Za-z0-9_-]*?eyJ[A-Za-z0-9_-]{8})[A-Za-z0-9_-]++\\.[A-Za-z0-9_-]{8}");
        kind("PEM block", "-----\\s?(?:BEGIN|END)[ +%]");
        kind("user:password@ in an address", "://[^/\\s:@]+:(?!<masked)[^/\\s@]+@");
        kind("signed access of a storage (authz, envelope)", "(?i)[?&]authz=(?!<masked)[^\\s\"'&<>]|SEALED(?: |\\+|%20)(?:CIPHER|ENVELOPE)|&?signature=[A-Za-z0-9+/=_-]{16,}");
        kind("key of a cloud", "\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b|\\bgh[pousr]_[A-Za-z0-9]{20,}|\\bssh-(?:rsa|ed25519) AAAA");
        kind("long random text after =", "=[\"']?(?=[A-Za-z0-9+/_-]*[0-9])(?=[A-Za-z0-9+/_-]*[a-z])(?=[A-Za-z0-9+/_-]*[A-Z])[A-Za-z0-9+_-]{24,}");
        kind("long random text anywhere (40 or more, mixed)", "(?<![A-Za-z0-9+/_.-])(?=[A-Za-z0-9+]*[0-9])(?=[A-Za-z0-9+]*[a-z])(?=[A-Za-z0-9+]*[A-Z])[A-Za-z0-9+]{40,}={0,2}(?![A-Za-z0-9/_.-])");
        kind("a line of base64", "(?:^|[\\s\"'-])(?=\\S{0,80}[0-9])(?=\\S{0,80}[a-z])(?=\\S{0,80}[A-Z])(?!/?(?:alice|eos|cvmfs|home|tmp|var|opt|usr|data|scratch|pool|lustre|gpfs|mnt|srv|afs|grid|storage)/)[A-Za-z0-9+/]{60,}={0,2}(?![A-Za-z0-9/_.])");
        kind("password of the monitoring", "APMON_CONFIG=[\"']?[^\\s\"'&;|]{1,2000}+[ \\t]+(?![<&;|-])[^\\s\"'&;|]+");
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
