import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;

/**
 * The text of a trace as trace_text keeps it: the mask, the search behind it, what is left out, how it is shortened and packed,
 * and how a dictionary is learnt. test_text_units.py runs each method by its name. All made up.
 */
final class TextUnits {
    public static void main(String[] args) throws Exception {
        TextUnits.class.getDeclaredMethod(args[0], Path.class).invoke(null, Path.of(args[1]));
        System.exit(0);
    }

    private static void check(boolean ok, String what, Object... values) {
        if (!ok) throw new AssertionError(what + " " + Arrays.toString(values));
    }

    private static final byte[] DICTIONARY = ("1700000000 [trace     ]: Job inserted by central.example\n1700000000 [state     ]: Job state transition from "
            + "STARTED to RUNNING |=| procinfotime: \n1700000000 [trace     ]: Running JAliEn JobAgent\n").getBytes(StandardCharsets.UTF_8);
    private static final TraceText.Words WORDS = new TraceText.Words(1, DICTIONARY, 100);

    private static String unpacked(TraceText.Packed packed) {
        byte[] bytes = TraceText.unpacked(packed.bytes, DICTIONARY, packed.md5);
        check(bytes.length == packed.plain, "the bytes packed", bytes.length, packed.plain);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static TraceText of(String text) {
        return TraceText.of(text, Usage.of(text), WORDS);
    }

    // --- the mask and the search

    /**
     * One of each kind that the search knows, made up, by its name; the last two are no secrets. Some are made of two pieces
     * here, or the scan for secrets (make secrets) would find them in this file.
     */
    private static final String[][] PLANTED = {
        {"password with a value", "1700000000 [trace     ]: connecting with password=Tr0ub4dor"},
        {"a secret as an argument", "1700000000 [trace     ]: mysql --password hunter22 -u x"},
        {"secret with a value", "1700000000 [trace     ]: client_secret: abcd1234"},
        {"token with a value", "1700000000 [trace     ]: JALIEN_TOKEN=" + "abcdef" + "123456"},
        {"key with a value", "1700000000 [trace     ]: api_" + "key=\"0123456789ab\""},
        {"Bearer or Basic authorization", "1700000000 [trace     ]: Authorization: Bearer abcdefghijkl.mnop"},
        {"JWT", "1700000000 [trace     ]: got eyJhbGciOiJIUzI1NiJ9" + ".eyJzdWIiOiIxMjM0In0.c2lnbmF0dXJl"},
        {"PEM block", "1700000000 [trace     ]: -----BEGIN RSA PRIVATE KEY-----"},
        {"user:password@ in an address", "1700000000 [trace     ]: https://bob:s3cr3t@example.org/x"},
        {"signed access of a storage (authz, envelope)", "1700000000 [trace     ]: root://example.org//x?authz=abc"},
        {"key of a cloud", "1700000000 [trace     ]: AK" + "IAABCDEFGHIJKLMNOP"},
        {"long random text after =", "1700000000 [trace     ]: sid=Ab3dEf6hIj9lMn2pQr5tUv8x"},
        {"long random text anywhere (40 or more, mixed)", "1700000000 [trace     ]: Zm9vYmFyMTIzNDU2Nzg5MGFiY2RlZkdISUpLTE1OT1BRUlNU"},
        {"a line of base64", "1700000000 [trace     ]: Zm9v/mFyMTIzNDU2Nzg5MGFi+2RlZkdISUpLTE1OT1BRUlNUVVZXWFlaYWJjZGVm"},
        {"password of the monitoring", "1700000000 [trace     ]: export APMON_CONFIG='mon.example.org:8884 s3cret'"},
        {"path of a proxy", "1700000000 [trace     ]: proxy at /tmp/x509up_u1000"},
        {"a variable of the environment with a value", "1700000000 [trace     ]: HOMEDIR=/home/x"}};

    static void theSearchFindsEachKindPlantedAndNoneBehindTheMask(Path dir) {
        check(Secrets.kinds().size() == 18, "kinds of secrets", Secrets.kinds().size());
        for (String[] planted : PLANTED) {
            String kind = planted[0], text = planted[1];
            check(Pattern.kindFinds(kind, text), "not found though planted", kind);
            check(Secrets.anythingIn(text) != null, "not found at all", kind);
            String behind = Mask.of(text);
            check(Secrets.in(behind) == null, "still there behind the mask", kind, behind);
        }
        check(Secrets.in("1700000000 [trace     ]: proxy at /tmp/x509up_u1000 HOMEDIR=/home/x") == null, "no secret is none");
    }

    /** The one kind by itself, as the planted text can hold others. */
    private static final class Pattern {
        static boolean kindFinds(String kind, String text) {
            try {
                java.lang.reflect.Field field = Secrets.class.getDeclaredField("KINDS");
                field.setAccessible(true);
                return ((java.util.Map<?, ?>) field.get(null)).get(kind) instanceof java.util.regex.Pattern
                        && ((java.util.regex.Pattern) ((java.util.Map<?, ?>) field.get(null)).get(kind)).matcher(text).find();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** 64 characters of base64 as in an envelope, made up, the same for the same seed. */
    private static String base64(int seed, int length) {
        String of = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        Random random = new Random(seed);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < length; i++) out.append(i % 9 == 4 ? '/' : of.charAt(random.nextInt(62)));
        return out.toString();
    }

    private static String said(String text) {
        return "1700000000 [trace     ]: " + text + "\n";
    }

    /** A message of its own for each line, and others between them. */
    private static String messages(boolean others, String... lines) {
        StringBuilder out = new StringBuilder();
        for (String line : lines) out.append(said(line)).append(others ? said("the job goes on as before") : "");
        return out.toString();
    }

    /**
     * What both nets let through, as a review found it, and more of its sorts: what is secret in it, and the text. All made up.
     * Some are made of pieces here, or the scan for secrets (make secrets) would find them in this file.
     */
    private static List<String[]> leaks() {
        String rest = "Tr0ub" + "4dorZ", one = "0123abcdef" + "0123abcdef", mixed = "abc123" + "def456";
        String cipher = base64(1, 64), tail = base64(2, 44), envelope = base64(3, 24);
        String begin = "-----BEGIN SEALED CIPHER-----", end = "-----END SEALED CIPHER-----";
        List<String[]> leaks = new ArrayList<>();
        // the mask stops at , ; & < > and at a blank in quotes, and what follows its mask was taken for done
        for (String text : new String[] {"password=abcdef;" + rest, "password=abcdef," + rest, "tok" + "en=abcdefg;" + rest, "api_" + "key=abcdefg&" + rest, "password=abcdef<" + rest,
            "password=abcdef>" + rest, "password=\"my " + rest + " phrase\"", "password=\"abcdef " + rest + "\"", "password='abcdef " + rest + "'", "Bearer abcdefghijkl%2B" + rest,
            "export APMON_CONFIG=mon.example.org:8884 first,mon2.example.org:8884 " + rest, "APMON_CONFIG=mon.example.org first " + rest, "password=<masked_" + rest + ">",
            "authz=<masked_" + rest + ">", "token=<masked_" + rest, "://bob:pa@" + rest + "@example.org/x", "password=abcdef;x " + rest}) {
            leaks.add(new String[] {rest, said(text)});
        }
        // other ways to write it
        for (String text : new String[] {"authz=\"" + one + "\"", "{\"signature\": \"" + one + "\"}", "signature: " + one, "X-Amz-Signature: " + one, "authz%3D" + one,
            "x?a=1%26signature%3d" + one, "--authz " + one}) {
            leaks.add(new String[] {one, said(text)});
        }
        for (String text : new String[] {"secret-key=" + mixed, "token-id=" + mixed, "api-key-v2: " + mixed, "X-Token-Value: " + mixed,
            "{\\\"password\\\":\\\"" + mixed + "\\\"}", "{\\\"access_token\\\":\\\"" + mixed + "\\\"}", "{\\\"api_key\\\":\\\"" + mixed + "\\\"}", "run --token " + mixed,
            "run --secret " + mixed, "run --api-key " + mixed, "Authorization: Token " + mixed, "Cookie: session=" + mixed, "Set-Cookie: id=" + mixed}) {
            leaks.add(new String[] {mixed, said(text)});
        }
        String macaroon = "MDAxY2xvY2F0aW9u" + "IGh0dHBzOi8vZXhhbXBsZS_5vcmcK-abc";
        leaks.add(new String[] {macaroon, said("got " + macaroon + " from there")});
        String line = base64(4, 80);
        for (String text : new String[] {"x=%0a" + line, "x=%0A" + line, "stderr:" + line, "|" + line, "[err]:" + line, "[" + line + "]", ">" + line, line + ".", line + "_x", line + "|",
            "a\\n" + line}) {
            leaks.add(new String[] {line.substring(10, 70), said(text)});
        }
        // an envelope whose lines are messages of their own, with or without others between them; its short lines
        for (boolean others : new boolean[] {false, true}) {
            for (String mark : new String[] {"", "stderr:", "|", "[err]:", "> "}) {
                for (String behind : new String[] {"", ".", "_"}) {
                    String[] lines = {begin, mark + cipher + behind, mark + tail + behind, mark + envelope + behind, end};
                    for (String piece : new String[] {cipher.substring(0, 20), tail.substring(20), envelope}) {
                        leaks.add(new String[] {piece, messages(others, lines)});
                        leaks.add(new String[] {piece, messages(others, Arrays.copyOf(lines, 4))}); // never ended
                        leaks.add(new String[] {piece, messages(others, Arrays.copyOfRange(lines, 1, 5))}); // begun before the trace
                    }
                }
            }
        }
        // ... and with continuation lines, and the header alone in one message
        leaks.add(new String[] {envelope, said("x?authz=" + begin) + said(cipher.substring(0, 30)) + envelope + "\n" + said("after")});
        leaks.add(new String[] {tail.substring(20), said(begin + "\n" + cipher) + said(tail) + said("after")});
        return leaks;
    }

    /** Masked, or withheld, never through: in the text with all its lines and in the one without the course. */
    static void everyPlantedCaseIsMaskedOrWithheld(Path dir) {
        List<String[]> leaks = leaks();
        for (String[] leak : leaks) {
            TraceText made = of(leak[1]);
            check(!made.failed, "made", leak[1]);
            check(!unpacked(made.lean).contains(leak[0]) && !unpacked(made.all).contains(leak[0]), "through", leak[1], unpacked(made.lean), made.withheld);
        }
        check(leaks.size() > 200, "cases", leaks.size());
    }

    /** What an ordinary trace has, which looks a little like the rest: none of it is to be withheld. */
    static void ordinaryTextsAreNotWithheld(Path dir) {
        String[] ordinary = {"Uploading file to root://se.example.org:1094//eos/alice/data/2023/LHC23zzh/544116/apass5/0550/o2AOD/AOD.root",
            "Downloading /alice/cern.ch/user/a/aliprod/LHC24/x.root (Size: 12345678)", "Copying root://se.example.org:1094//pnfs/example.org/data/alice/aa/1234567890abcdefABCDEF.root",
            "md5sum d41d8cd98f00b204e9800998ecf8427e  o2sim.log", "guid: 1a2b3c4d-1234-5678-9abc-def012345678 size 42", "Job asks for a TTL of 72000 seconds",
            "root://se//f?authz=-----BEGIN SEALED CIPHER-----\n" + base64(1, 64) + "\n-----END SEALED CIPHER-----\n-----BEGIN SEALED ENVELOPE-----\n" + base64(2, 64)
                    + "\n-----END SEALED ENVELOPE----- /tmp/f", "o2-sim-digitizer-workflow --configKeyValues HBFUtils.startTime=1 --shm-segment-size 2000000000 --session 1234",
            "export APMON_CONFIG='mon.example.org' && echo ready", "The token certificate expires in 3600 s", "Signature verified, authorization failed for the old one",
            "Pinning job to CPUs 7,6,5", "Uploading /alice/sim/2024/LHC24abc1/anchored01+run/0/545289/001/AO2D.root to ALICE::CERN::EOS",
            "Running JAliEn JobAgent /1.6.1-1 on wn1.example.org", "a text ----- END of the job ----- and more", "Password:"};
        for (String one : ordinary) {
            TraceText made = of(said(one) + said("next"));
            check(made.withheld == null, "withheld", one, made.withheld);
        }
        // a header left open, with nothing that could be its lines behind it
        check(of(said("-----BEGIN SEALED CIPHER-----") + said("the copy failed") + said("Uploading /alice/x to CERN")).withheld == null, "an open header alone");
    }

    private static void is(String text, String expected) {
        check(Mask.of(text).equals(expected), "the mask", text, expected, Mask.of(text));
    }

    /** The cases that were asked for by those who load the texts, as they ran beside the mask on real texts (Scan.java). */
    static void theEnvelopesComeOutAsTheyShould(Path dir) {
        String cipher = "-----BEGIN SEALED CIPHER-----\nAb3dEf6h+/x\nIj9l==\n-----END SEALED CIPHER-----\n";
        String envelope = "-----BEGIN SEALED ENVELOPE-----\nMn2pQr5t\n-----END SEALED ENVELOPE-----";
        String a = "1700000000 [trace     ]: ", b = "\n1700000001 [trace     ]: next";
        is(a + "x" + cipher + "y" + b, a + "x<masked envelope>\ny" + b); // over several lines
        is(a + "root://se//f?authz=" + cipher + envelope + " /tmp/f" + b, a + "root://se//f?authz=<masked envelope>\n<masked envelope> /tmp/f" + b); // two, name and place stay
        is(a + "x" + cipher.substring(0, 40) + b, a + "x<masked envelope>" + b); // cut off: to the end of what was written there
        is(a + "x" + cipher.substring(0, 45), a + "x<masked envelope>"); // ... and at the end of the text
        is(a + cipher.substring(0, 42) + envelope + b, a + "<masked envelope><masked envelope>" + b); // one cut off, another behind it
        is(a + "x -----BEGIN SEAL", a + "x <masked envelope>"); // cut off in the header
        is(a + "root://se//f?a=1&signature=Ab3dEf6hIj&b=2" + b, a + "root://se//f?a=1&signature=<masked>&b=2" + b);
        is(a + "export APMON_CONFIG='m.example.org:8884 s3cret,n.example.org x' && y" + b, a + "export APMON_CONFIG='m.example.org:8884 <masked>' && y" + b);
        is(a + "echo export APMON_CONFIG=m.example.org s3cret && y" + b, a + "echo export APMON_CONFIG=m.example.org <masked> && y" + b);
        String late = "Qm9vYWJjZGVm\nVFVWV1hZWjAx=\n-----END SEALED CIPHER-----\n";
        is(a + "..." + late + envelope + " /tmp/f" + b, a + "<masked envelope>\n<masked envelope> /tmp/f" + b); // begun in the middle
        is(a + "..." + envelope.substring(20) + " /tmp/f" + b, a + "<masked envelope> /tmp/f" + b); // ... of a header
        is(a + "one" + b + late + "y" + b, a + "one" + b.replace("next", "") + "<masked envelope>\ny" + b); // the message before it stays
        for (String path : new String[] {"/alice/data/2023/LHC23zzh/544116/apass5/0550/o2AOD", "/alice/sim/2024/LHC24abc1/anchored01+run/0/545289/001",
            "alice/sim/2024/LHC24abc1/anchored01+run/0/545289/001", "alien:///alice/sim/2024/LHC24d1c/0/550536/AOD/002/AO2D.root", "/alice/cern.ch/user/a/aliprod/LHC24/x.root (Size: 12345678)"}) {
            is(a + "Uploading " + path + " to SE" + b, a + "Uploading " + path + " to SE" + b); // no path is taken for base64
        }
        String hosts = a + "export APMON_CONFIG='m.example.org' && y" + b + "\nAPMON_CONFIG=m.example.org && y\nAPMON_CONFIG=m.example.org\nHOME=/x";
        check(Mask.of(hosts) == hosts, "a destination without a password is not left as it is");
        String plain = a + "Uploading: file_1.root to /alice/cern.ch/x (Size: 3 MB)" + b + "\n1700000002 [proc      ]: 00:00:28 28 165.78 0.19\n"
                + "1700000003 [state     ]: Job state transition from ASSIGNED to STARTED";
        check(Mask.of(plain) == plain, "a text without any is not left as it is");
    }

    /**
     * Any user of the Grid can write into a trace, so nothing may take long on a text made to hurt. A mebibyte of each, through
     * all that is done to a text: the cut, the mask, the search, the packing.
     */
    static void textsMadeToHurtAreNoTrouble(Path dir) {
        String[] made = {"-----BEGIN X-----", "-----BEGIN ", "-----BEGIN X-----\n", "aB3", "a", "password=", "token   =   ", "://a:b", "://", "eyJaaaaaaaaaaaa", "eyJ",
            "=aB3aB3aB3aB3aB3aB3aB3", " ", "secret", "token", "api_key", "APMON_CONFIG=", "pwd ", "-pwd ", "bearer ", "signature=", "X=", "1700000001 [proc      ]: 00:00:28 28 165.78 0.19\n", "password=\"", "password=<masked> ", "password=\"<masked>",
            "authz=", "signature: ", "token-", "secret-", "Authorization: ", "cookie=", "MDAx", "APMON_CONFIG=a <masked> ", "://a:<masked>@", "-----BEGIN\n1700000001 [x]: ",
            "1700000001 [x]: -----BEGIN X-----\n", "1700000001 [x]: -----END X-----\n", "1700000001 [x]: aaaaaaaaaaaaaaaaaaaa\n", "[err]:", "stderr:aB3", "%0aaB3", "<masked>", "<masked>%0A"};
        for (String piece : made) {
            for (int size : new int[] {TraceText.LIMIT, 1 << 20}) {
                String text = piece.repeat(size / piece.length());
                long began = System.nanoTime();
                TraceText out = of(text);
                double seconds = (System.nanoTime() - began) / 1e9;
                check(seconds < 30 && !out.failed, "seconds, or not made", piece, seconds, out.failed);
                check(out.lean.plain <= TraceText.LIMIT && out.all.plain <= TraceText.LIMIT, "too long", piece, out.all.plain);
            }
        }
    }

    // --- TraceText

    static void aTextIsMaskedBeforeItIsKept(Path dir) {
        String text = "1700000000 [trace     ]: root://se//f?authz=-----BEGIN SEALED CIPHER-----\nAb3dEf6hIj9l\n-----END SEALED CIPHER----- /tmp/f\n";
        TraceText made = of(text);
        check(made.masked && made.withheld == null && !made.failed, "masked", made.masked, made.withheld);
        check(unpacked(made.lean).equals("1700000000 [trace     ]: root://se//f?authz=<masked envelope> /tmp/f\n"), "the text", unpacked(made.lean));
        check(made.lean == made.all && made.dictionary == 1, "one text, with its dictionary");
        String plain = "1700000000 [trace     ]: nothing to hide\n";
        check(!of(plain).masked && unpacked(of(plain).lean).equals(plain), "a text without any");
        check(unpacked(of("").lean).isEmpty(), "an empty one is a text, too");
    }

    /** The mask leaves "password=ab;cd": it takes a value to end at the semicolon. The search does not, and withholds the text. */
    static void aTextInWhichTheSearchFindsSomethingIsWithheld(Path dir) {
        String text = "1700000000 [trace     ]: before\n1700000001 [trace     ]: password=ab;cdefg\n";
        check(Mask.of(text) == text, "the mask leaves it", Mask.of(text));
        TraceText made = of(text);
        check("password with a value".equals(made.withheld) && !made.failed, "withheld", made.withheld);
        check(unpacked(made.lean).equals("text withheld: password with a value") && unpacked(made.all).equals(unpacked(made.lean)), "the line in its place", unpacked(made.lean));
        TraceText.Trial trial = TraceText.trial(text, null);
        check(trial.masked == null && "password with a value".equals(trial.withheld), "no dictionary is learnt from it", trial.withheld);
        // one in a line that is left out where the course is written withholds the text without that line, too
        String hidden = "100 [state     ]: Job state transition from ASSIGNED to STARTED\n" + proc(110, 10) + proc(700, 600).replace(" 1.00 1001.00 ", " password=ab;cdefg 1001.00 ");
        check(Usage.of(hidden).given.size() == 1 && Mask.of(hidden) == hidden, "as meant");
        check("password with a value".equals(of(hidden).withheld), "found in the text with all lines", of(hidden).withheld);
    }

    private static String proc(long at, int core) {
        return at + " [proc      ]: 00:00:01 " + core + " 150.50 0.25 42.00 1000.50 1200.25 8 6 2000 1.00 1001.00 1201.00 3 4\n";
    }

    static void theLinesThatTheTablesGiveBackAreLeftOutAndOnlyThose(Path dir) {
        String started = "100 [state     ]: Job state transition from ASSIGNED to STARTED |=| procinfotime: 100\n";
        String earlier = "10 [proc      ]: 00:00:01 5 1.00 1.00 1.00 1.00 1.00 8 6 2000 1.00 1.00 1.00 1 1\n";
        String assigned = "90 [state     ]: Job ASSIGNED to: ALICE::Made-Up::ARC\n";
        String first = proc(105, 10), second = proc(700, 600), third = proc(1300, 1200);
        String before = proc(95, 0); // before the start: run_seconds says 0, not when
        String otherMachine = proc(800, 700).replace(" 8 6 2000 ", " 8 6 2100 "); // the first line has it not
        String noPeak = proc(900, 800).replace(" 1001.00 1201.00 3 4", " null 1201.00 3 4"); // the list has the greater of others
        String users = "1000 [trace     ]: my program writes [proc ] 1 2 3\n";
        String text = earlier + assigned + before + started + first + second + otherMachine + noPeak + users + third;
        Usage course = Usage.of(text);
        check(course.lines == 6, "lines in the lists", course.lines);
        // the first of the run is `before`: by it `first` can be given back, and it stays itself
        check(course.given.equals(List.of(first.strip(), second.strip(), third.strip())), "given back with the first line", course.given);
        TraceText made = TraceText.of(text, course, WORDS);
        String left = earlier + assigned + before + started + otherMachine + noPeak + users;
        check(unpacked(made.lean).equals(left), "what is left", unpacked(made.lean));
        check(unpacked(made.all).equals(text), "where the course is not written, all stays", unpacked(made.all));
        TraceText without = TraceText.of(text, null, WORDS);
        check(unpacked(without.lean).equals(text) && without.lean == without.all, "and where none is kept");
        // two lines that are the same are taken out as often as the lists have them
        String twice = started + first + second + second + third;
        check(unpacked(TraceText.of(twice, Usage.of(twice), WORDS).lean).equals(started + first), "both", unpacked(of(twice).lean));
        // of a course too long for the lists only what they hold goes
        StringBuilder many = new StringBuilder(started);
        for (int i = 0; i < Usage.MOST_LINES + 5; i++) many.append(proc(200 + i, i + 1));
        String lean = unpacked(of(many.toString()).lean);
        check(lean.lines().filter(line -> line.contains("[proc")).count() == 6, "the 5 cut from the lists and the first of them", lean.lines().count());
    }

    /** A user can write a line that looks like one of the agent's and has something to hide: it is in the lists, and stays masked. */
    static void aLineOfTheCourseThatTheMaskChangesStaysAsMasked(Path dir) {
        String line = "1700000010 [proc      ]: 00:00:01 10 1.00 1.00 1.00 1.00 1.00 8 password=Tr0ub4dor 2000 1.00 1.00 1.00 1 1\n";
        String text = "1700000000 [state     ]: Job state transition from ASSIGNED to STARTED\n" + line + line.replace("1700000010", "1700000600").replace(" 10 ", " 600 ");
        Usage course = Usage.of(text);
        check(course.lines == 2 && course.given.size() == 1, "both count", course.lines, course.given.size());
        String lean = unpacked(TraceText.of(text, course, WORDS).lean);
        check(!lean.contains("Tr0ub4dor") && lean.contains("password=<masked>") && lean.lines().count() == 3, "masked, and there", lean);
    }

    static void noNulAndNoHalfOfAPairGetsIn(Path dir) {
        String text = "a\0b\uD800c\uDC00d\uD83D\uDE00e\uD834";
        String out = unpacked(of(text).lean);
        check(out.equals("a\uFFFDb\uFFFDc\uFFFDd\uD83D\uDE00e\uFFFD"), "out", out);
        String fine = "Za\u017C\u00F3\u0142\u0107 \u2713 \uD834\uDD1E \t\r\n'\\";
        check(unpacked(of(fine).lean).equals(fine), "as it is", unpacked(of(fine).lean));
    }

    private static int bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    private static final String SHORTENED = "text shortened: ";

    /** The head and the tail of a shortened text, and how many bytes its line says are left out. */
    private static String[] shortened(String out) {
        int at = out.indexOf(SHORTENED), end = out.indexOf('\n', at);
        check(at > 0 && out.indexOf(SHORTENED, end) < 0 && out.substring(at, end).endsWith(" bytes are left out here"), "one line that says so", at);
        return new String[] {out.substring(0, at), out.substring(end + 1), out.substring(at, end).split(" ")[2]};
    }

    static void aTextAboveTheLimitIsShortenedInItsMiddle(Path dir) {
        check(TraceText.LIMIT == 524_288, "the limit that was agreed", TraceText.LIMIT);
        StringBuilder messages = new StringBuilder();
        for (int j = 0; messages.length() < 2 * TraceText.LIMIT; j++) messages.append("1700000000 [trace     ]: message ").append(j).append("\n  goes on \u017C\u00F3\u0142\u0107 \uD834\uDD1E\n  and ends\n");
        String text = messages.toString();
        String out = unpacked(of(text).lean);
        check(bytes(out) <= TraceText.LIMIT && bytes(out) > TraceText.LIMIT - 1000, "bytes", bytes(out));
        String[] parts = shortened(out);
        check(text.startsWith(parts[0]) && text.endsWith(parts[1]), "its start and its end");
        check(Math.abs(bytes(parts[0]) - bytes(parts[1])) < 200, "about half each", bytes(parts[0]), bytes(parts[1]));
        check(Long.parseLong(parts[2]) == bytes(text) - bytes(parts[0]) - bytes(parts[1]), "how much is missing", parts[2]);
        // no message is halved: each part begins and ends where one does
        check(parts[0].endsWith("  and ends\n") && parts[1].startsWith("1700000000 [trace     ]: message "), "whole messages");
        // where no message begins near: anywhere, but no code point is cut
        String one = "\uD834\uDD1E".repeat(TraceText.LIMIT);
        String cut = unpacked(of(one).lean);
        parts = shortened(cut);
        check(bytes(cut) <= TraceText.LIMIT && bytes(cut) > TraceText.LIMIT - 1000 && !cut.contains("\uFFFD"), "whole code points", bytes(cut));
        check(one.startsWith(parts[0].substring(0, parts[0].length() - 1)) && one.endsWith(parts[1]), "its start and its end, also of one line");
        String exact = "x".repeat(TraceText.LIMIT);
        check(unpacked(of(exact).lean).equals(exact) && unpacked(of(exact + "x").lean).contains(SHORTENED), "the limit itself is kept whole");
    }

    /** The mask makes a short value longer: a text just below the limit can come above it. */
    static void aTextThatTheMaskMakesTooLongIsShortenedToo(Path dir) {
        String line = "1700000000 [trace     ]: x?authz=a\n";
        String text = line.repeat(TraceText.LIMIT / line.length());
        check(bytes(text) <= TraceText.LIMIT && bytes(Mask.of(text)) > TraceText.LIMIT, "as meant", bytes(text), bytes(Mask.of(text)));
        String out = unpacked(of(text).lean);
        check(bytes(out) <= TraceText.LIMIT && out.contains(SHORTENED) && out.contains("authz=<masked>"), "shortened", bytes(out));
    }

    /**
     * A made-up pass, the two envelopes of CERN behind authz=, with each of the two cuts falling into it at many places: in a
     * message of its own, in a long message of many lines, and in one endless line. Nothing of it is left, and the line that
     * says how much is missing is not taken along by the mask.
     */
    static void aPassThatLiesAcrossACutLeavesNothing(Path dir) {
        Random random = new Random(1);
        String of = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        String[] content = new String[4];
        for (int i = 0; i < content.length; i++) content[i] = random.ints(64, 0, 64).mapToObj(c -> String.valueOf(of.charAt(c))).collect(Collectors.joining());
        String pass = "xrdcp root://se.example.org//d/f?authz=-----BEGIN SEALED CIPHER-----\n" + content[0] + "\n" + content[1] + "\n-----END SEALED CIPHER-----\n"
                + "-----BEGIN SEALED ENVELOPE-----\n" + content[2] + "\n" + content[3] + "\n-----END SEALED ENVELOPE----- /tmp/f";
        String message = "1700000000 [trace     ]: " + "word ".repeat(14) + "\n";
        // what stands around the pass, and what begins its message
        String[][] around = {{message, "\n1700000001 [trace     ]: ", "\n1700000002 [trace     ]: "}, {"word word word\n", "", ""}, {"word ", "", ""}};
        for (String[] one : around) {
            for (boolean atTheTail : new boolean[] {false, true}) {
                for (int at = 0; at < pass.length(); at += 37) {
                    // so that the cut falls `at` characters into the pass: it is HALF from the start, or from the end. The other
                    // side is just long enough for the text to be cut at all.
                    int before = atTheTail ? TraceText.HALF + 2000 : TraceText.HALF - at;
                    int behind = atTheTail ? TraceText.HALF - (pass.length() - at) : TraceText.HALF + 2000;
                    String head = one[0].repeat(before / one[0].length() + 1).substring(0, before - one[1].length()) + one[1];
                    String tail = one[2] + one[0].repeat(behind / one[0].length() + 1).substring(0, behind - one[2].length());
                    String out = unpacked(of(head + pass + tail).lean);
                    check(bytes(out) <= TraceText.LIMIT && out.contains("\n" + SHORTENED), "shortened", one[0], atTheTail, at);
                    for (String line : content) {
                        for (int i = 0; i + 16 <= line.length(); i += 4) check(!out.contains(line.substring(i, i + 16)), "a piece of the pass is left", one[0], atTheTail, at);
                    }
                }
            }
        }
    }

    /**
     * A signed access is one word, an address or one written as in an address: where a cut falls into it, inside a long message,
     * nothing of its signature is left without what says what it is.
     */
    static void aSignedPassAcrossACutLeavesNothingOfIt(Path dir) {
        String signature = "0123456789abcdef".repeat(8);
        String plain = "root://se.example.org//f?authz=turl=root://se.example.org//f&access=read&expires=1700000000&signature=" + signature;
        String encoded = "root://se.example.org//f?authz=turl%3Droot%253A%252F%252Fse.example.org%252Ff%26expires%3D1700000000%26signature%3D" + signature;
        String word = "word ".repeat(5_000) + "\n"; // a message without another one near
        for (String pass : new String[] {plain, encoded}) {
            for (int at = 0; at < pass.length(); at += 17) {
                for (boolean atTheTail : new boolean[] {true, false}) {
                    int before = atTheTail ? TraceText.HALF + 2000 : TraceText.HALF - at;
                    int behind = atTheTail ? TraceText.HALF - (pass.length() - at) : TraceText.HALF + 2000;
                    String head = word.repeat(before / word.length() + 1);
                    String tail = word.repeat(behind / word.length() + 1);
                    String text = head.substring(head.length() - before + 1) + " " + pass + " " + tail.substring(0, behind - 1);
                    String out = unpacked(of("1700000000 [trace     ]: " + text).lean);
                    for (int i = 0; i + 16 <= signature.length(); i += 16) check(!out.contains(signature.substring(i, i + 12)), "a piece of the signature", at, atTheTail);
                }
            }
        }
    }

    /** A long course is no reason to shorten what is left without it. */
    static void theLinesOfTheCourseGoBeforeATextIsJudgedLong(Path dir) {
        StringBuilder course = new StringBuilder("100 [state     ]: Job state transition from ASSIGNED to STARTED\n");
        for (int i = 0; i < 1000; i++) course.append(proc(200 + 600L * i, 600 * i + 1));
        String rest = "1700000000 [trace     ]: " + "word ".repeat(14) + "\n";
        // without the course it fits, with the 100 kB of the course it does not
        String text = course + rest.repeat((TraceText.LIMIT - 40_000) / rest.length()) + "1700000001 [trace     ]: authz=Ab3dEf6h\n";
        check(bytes(text) > TraceText.LIMIT, "as meant", bytes(text));
        TraceText made = of(text);
        String lean = unpacked(made.lean);
        check(!lean.contains(SHORTENED) && made.masked, "whole without the course", bytes(lean));
        check(lean.lines().filter(line -> line.contains("[proc")).count() == 1 && lean.contains("word word") && lean.contains("authz=<masked>"), "the first of its lines stays", bytes(lean));
        String all = unpacked(made.all);
        check(all.contains(SHORTENED) && bytes(all) <= TraceText.LIMIT, "where the course is not written, all is too long", bytes(all));
    }

    static void ATextThatDoesNotGetSmallerIsNotKept(Path dir) {
        Random random = new Random(1);
        String of = "!#$%()*,-./;<>?[]^_{|}~ abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 230; i++) text.append(of.charAt(random.nextInt(of.length())));
        TraceText made = of(text.toString());
        check(made.failed && made.withheld == null, "not kept", made.failed, made.lean.plain, made.lean.bytes.length);
        check(unpacked(made.lean).equals("text not kept: could not be made") && unpacked(made.all).equals(unpacked(made.lean)), "the line that says so", unpacked(made.lean));
        check(unpacked(made.notMade).equals("text not kept: could not be made"), "and the same for where the database will not take a text");
        check(unpacked(TraceText.failed(WORDS).lean).equals("text not kept: could not be made"), "as for one that cannot be made at all");
        check(!of(text.substring(0, 100)).failed, "a short one need not get smaller");
    }

    static void whatIsPackedComesBackOnlyAsItWas(Path dir) {
        TraceText.Packed packed = of("1700000000 [trace     ]: Running JAliEn JobAgent\n".repeat(20)).lean;
        check(packed.bytes.length < 60, "with the dictionary", packed.bytes.length);
        check(packed.md5.equals(TraceText.md5("1700000000 [trace     ]: Running JAliEn JobAgent\n".repeat(20).getBytes(StandardCharsets.UTF_8))), "md5", packed.md5);
        check(TraceText.md5(new byte[0]).equals("d41d8cd98f00b204e9800998ecf8427e"), "md5 as PostgreSQL has it");
        for (String[] wrong : new String[][] {{"md5"}, {"words"}, {"bytes"}}) {
            try {
                byte[] words = wrong[0].equals("words") ? new byte[] {1} : DICTIONARY;
                byte[] bytes = wrong[0].equals("bytes") ? Arrays.copyOf(packed.bytes, packed.bytes.length / 2) : packed.bytes;
                TraceText.unpacked(bytes, words, wrong[0].equals("md5") ? "00000000000000000000000000000000" : packed.md5);
                check(false, "taken with the wrong", wrong[0]);
            } catch (IllegalArgumentException e) {
                // refused
            }
        }
    }

    /** The file that the loader's tests have, too: what it holds is what is made here, and comes back. */
    static void theMadeUpPairIsReadAndMadeAlike(Path dir) throws Exception {
        org.json.simple.JSONObject all = (org.json.simple.JSONObject) new org.json.simple.parser.JSONParser().parse(Files.readString(Path.of(System.getProperty("pairs"))));
        byte[] words = java.util.Base64.getDecoder().decode((String) all.get("words"));
        check(new String(words, StandardCharsets.UTF_8).equals(TextPairs.WORDS), "the words");
        TraceText.Words dictionary = new TraceText.Words(1, words, 0);
        int cases = 0;
        for (Object each : (org.json.simple.JSONArray) all.get("cases")) {
            org.json.simple.JSONObject one = (org.json.simple.JSONObject) each;
            String text = one.containsKey("text") ? (String) one.get("text") : ((String) one.get("unit")).repeat(((Long) one.get("times")).intValue()) + one.get("end");
            byte[] packed = java.util.Base64.getDecoder().decode((String) one.get("packed"));
            String md5 = (String) one.get("md5");
            check(new String(TraceText.unpacked(packed, words, md5), StandardCharsets.UTF_8).equals(text), "comes back", one.get("name"));
            TraceText.Packed made = TraceText.of(text, null, dictionary).all;
            check(made.md5.equals(md5) && made.plain == ((Long) one.get("bytes")).intValue(), "made alike", one.get("name"), made.md5, made.plain);
            check(new String(TraceText.unpacked(made.bytes, words, md5), StandardCharsets.UTF_8).equals(text), "and back", one.get("name"));
            cases++;
        }
        check(cases == 4, "cases", cases);
    }

    // --- Learn

    /** A text as CERN's look, with a few names that only it has. */
    private static String made(Random random, int job) {
        String[] people = {"alovelace", "bkernighan", "cshannon", "dknuth", "egodel"};
        String person = people[job % people.length], host = "wn" + random.nextInt(9000) + ".site" + random.nextInt(9) + ".example.ch";
        StringBuilder text = new StringBuilder();
        long at = 1_700_000_000L + job * 37L;
        text.append(at).append(" [trace     ]: Job inserted by ").append(person).append("@central.cern.ch [Masterjob is ").append(3_000_000_000L + job).append("]\n");
        text.append(at + 5).append(" [state     ]: Job state transition from WAITING to ASSIGNED |=| procinfotime: ").append(at + 5).append(" site: ALICE::Made-Up::ARC\n");
        text.append(at + 9).append(" [trace     ]: Running JAliEn JobAgent /1.6.1-1 on ").append(host).append('\n');
        text.append(at + 9).append(" [trace     ]: Job requested 8 CPU cores to run\n");
        text.append(at + 10).append(" [state     ]: Job state transition to STARTED |=| procinfotime: ").append(at + 10).append(" site: ALICE::Made-Up::ARC node: ").append(host).append(" \n");
        text.append(at + 11).append(" [trace     ]: Downloading /alice/cern.ch/user/x/").append(person).append("/work/macro.C from root://se").append(random.nextInt(99))
                .append(".example.org:1094//data/").append(random.nextInt(1_000_000)).append('\n');
        text.append(at + 12).append(" [trace     ]: Executing the command of this production: o2-sim-digitizer-workflow --configKeyValues HBFUtils.startTime=1\n");
        for (int i = 0; i < 4; i++) {
            text.append(at + 20 + i).append(" [trace     ]: Uploading: file_").append(random.nextInt(99)).append(".root to /alice/cern.ch/user/a/aliprod/LHC24/").append(random.nextInt(99999)).append('\n');
        }
        if (job == 7) text.append(at + 30).append(" [trace     ]: a remark of zaphod that nobody else has, to a friend called trillian\n");
        text.append(at + 4000).append(" [state     ]: Job state transition from SAVING to DONE |=| procinfotime: ").append(at + 4000).append('\n');
        return text.toString();
    }

    private static List<TraceText.Masked> texts(int from, int to) {
        Random random = new Random(from + 1);
        List<TraceText.Masked> texts = new ArrayList<>();
        for (int job = from; job < to; job++) {
            String text = made(random, job);
            texts.add(TraceText.trial(text, Usage.of(text)).masked);
        }
        return texts;
    }

    static void theDictionaryHasWhatTheTextsShareAndNoNameAndNoSecret(Path dir) {
        List<TraceText.Masked> learnt = texts(0, 400), later = texts(400, 500);
        byte[] words = Learn.words(learnt);
        String all = new String(words, StandardCharsets.UTF_8);
        check(words.length > 500 && words.length <= Learn.SIZE, "its size", words.length);
        check(all.contains("Running JAliEn JobAgent") && all.contains("Job state transition from "), "what they share", all.length());
        for (String name : new String[] {"alovelace", "bkernighan", "cshannon", "dknuth", "egodel", "zaphod", "trillian", "example.ch", "example.org", "cern.ch@", "3000000", "17000000"}) {
            check(!all.contains(name), "a name or a number", name);
        }
        check(!all.matches("(?s).*wn\\d.*"), "a machine");
        check(all.contains("/alice/cern.ch/user/"), "paths keep their parts", all.length());
        check(Learn.machines(all) == 0 && Secrets.anythingIn(all) == null, "machines and kinds left", Learn.machines(all), Secrets.anythingIn(all));
        TraceText.Words mine = new TraceText.Words(2, words, 0);
        TraceText.Words none = new TraceText.Words(3, "nothing of the kind".getBytes(StandardCharsets.UTF_8), 0);
        long with = 0, without = 0, plain = 0;
        for (TraceText.Masked text : later) {
            with += TraceText.packedLength(text, mine.words);
            without += TraceText.packedLength(text, none.words);
            plain += bytes(text.text);
        }
        check(with < 0.7 * without, "packs far better than with none: plain, with, without", plain, with, without);
        check(Arrays.equals(words, Learn.words(learnt)), "the same texts give the same");
        check(Learn.words(List.of()).length == 0, "of nothing nothing");
    }

    static void theNamesOfPersonsMachinesAndJobsAreTakenOut(Path dir) {
        List<String> texts = List.of("x /alice/cern.ch/user/a/alovelace/bin/x.sh and alovelace wrote", "y inserted by bkernighan@central.cern.ch");
        java.util.Set<String> persons = Learn.persons(texts);
        check(persons.equals(java.util.Set.of("alovelace", "bkernighan")), "persons", persons);
        String[][] cases = {
            {"owner bkernighan here", "owner  here"},
            {"inserted by aliprod@x.cern.ch", "inserted by "},
            {"/alice/cern.ch/user/a/alovelace/bin/x.sh y", "/alice/cern.ch/user/a/ y"},
            {"/alice/cern.ch/user/a/aliprod/bin/x.sh", "/alice/cern.ch/user/a/aliprod/bin/x.sh"},
            {"on wn17.farm.example.ch and cern.ch", "on  and "},
            {"node: wn17 up", "node:  up"},
            {"root://eoshome:1094//eos/x", "root:////eos/x"},
            {"Job 3000000001 at 1700000000", "Job  at "},
            {"at 2001:db8:0:1:1:1:1:1 now", "at  now"},
            {"run 00:00:28 of one.C and AO2D.root", "run 00:00:28 of one.C and AO2D.root"},
            {"?authz=abc&signature=def", "?authz=&signature="},
            {"?authz=<masked envelope>\n<masked envelope> /tmp/f password=<masked>", "?authz=<masked envelope>\n<masked envelope> /tmp/f password=<masked>"},
        };
        for (String[] one : cases) check(Learn.nameless(one[0], persons).equals(one[1]), "nameless", one[0], Learn.nameless(one[0], persons));
        check(Learn.machines("in /alice/cern.ch/user/a.b") == 0 && Learn.machines("on eos.cern.ch and b.example.pl") == 2, "parts of paths are no machines");
        check(Learn.machines("root://eos.example.ch/alice/cern.ch/x") == 1, "the machine of an address is one");
        // an account is a word of its own, also with an underscore beside it or a - in it
        java.util.Set<String> joined = Learn.persons(List.of("/alice/cern.ch/user/a/ada-byron/x.sh", "/alice/cern.ch/user/a/alovelace.root"));
        check(joined.equals(java.util.Set.of("ada-byron", "alovelace")), "names", joined);
        check(Learn.nameless("job_alovelace_1 of ada-byron, not alovelaces", joined).equals("job__1 of , not alovelaces"), "removed", Learn.nameless("job_alovelace_1 of ada-byron, not alovelaces", joined));
        List<String> naming = List.of("inserted by alovelace@central.example");
        check(Learn.personsLeft(naming, "x job_alovelace_1 y") == 1 && Learn.personsLeft(naming, "alovelace") == 1, "left, as a word");
        check(Learn.personsLeft(naming, "alovelaces and xalovelace, alovelace2") == 0, "other words are no account");
    }
}
