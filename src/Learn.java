import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Makes a dictionary for deflate from texts that are behind the mask (docs/decisions/0013). The names of persons, machines and
 * jobs are taken out of them first. Then as zstd's dictionary builder does it (lib/dictBuilder/cover.c, after Liao, Petri,
 * Moffat and Wirth, WWW 2016): of each part of the texts the segment whose pieces of 8 bytes are in the most texts, whose
 * pieces then count no more, and the best segments at the end, where deflate reaches them with the fewest bits (zlib's manual,
 * deflateSetDictionary). Only what stands in several texts goes in, as Cloudflare's dictator does with its threshold: so a
 * name that the rules below do not know stays out all the same, unless it is in many texts.
 */
final class Learn {
    /** Deflate's window: more would never be reached. */
    static final int SIZE = 32_768;
    private static final int PIECE = 8;
    /** zstd's k: of 200 and 400 the larger packed made-up texts by 1% better. */
    private static final int SEGMENT = 400;
    private static final int BITS = 22;
    private static final Set<String> PRODUCTION = Set.of("aliprod", "alitrain", "alihyperloop", "alidaq", "aliperf");
    private static final String NOT_PRODUCTION = "(?!(?:" + String.join("|", PRODUCTION) + ")\\b)";
    /** The ends of names of machines; .cern.ch and the like, and CERN's own .cern. */
    private static final String MACHINE = "(?:[\\w-]{1,63}+\\.){1,10}?(?:ch|de|it|fr|gov|edu|uk|ro|pl|jp|kr|no|se|nl|cz|sk|hu|ru|in|br|mx|za|cn|at|fi|dk|org|net|com|cern)\\b";
    /** A name by itself: none that is a part of a path, as cern.ch is in /alice/cern.ch/user. */
    private static final String BY_ITSELF = "(?<![/\\w.-])" + MACHINE + "(?![\\w/-])";
    /** Those, and those of addresses. */
    private static final Pattern A_MACHINE = Pattern.compile("(?<=//)" + MACHINE + "|" + BY_ITSELF);
    private static final String ACCOUNT = "([\\w-]{1,60}+(?:\\.[\\w-]{1,60}+){0,5}+)";
    private static final Pattern A_PERSON = Pattern.compile("/user/\\w/" + NOT_PRODUCTION + ACCOUNT + "|\\binserted by " + NOT_PRODUCTION + ACCOUNT + "@");
    /** A word as an account is one: an underscore beside it, as in job_NAME_1, does not make it another. */
    private static final Pattern WORD = Pattern.compile("[A-Za-z0-9]{3,60}+");
    /** What names a person, a machine or one job, and what takes its place. */
    private static final String[][] NAMELESS = {
        // not a mask: what is left of one would be taken for a value by the search, and its whole piece dropped
        {"(?i)\\b(authz|signature)=(?!<masked)[^\\s\"'&]+", "$1="},
        {"(/user/\\w/)" + NOT_PRODUCTION + "[^\\s,;)\\]\"']*", "$1"},
        {"(\\binserted by )" + NOT_PRODUCTION + "\\S+", "$1"},
        {"(\\b(?:node|spyurl): )\\S+", "$1"},
        {"(\\bJobAgent [^ \\n]{0,60} on )\\S+", "$1"},
        {"(://)[^/\\s\"']+", "$1"}, // the machine of an address, whatever its name looks like
        {"[\\w.+-]{1,60}+@[\\w.-]{1,120}+", ""},
        {"\\b[\\w-]{1,63}+(?:\\.[\\w-]{1,63}+){2,30}+", ""}, // machines, versions, slots, numbers of machines
        {BY_ITSELF, ""},
        {"\\b[0-9a-fA-F]{8}-[0-9a-fA-F-]{20,40}+", ""},
        {"(?:[0-9a-fA-F]{0,4}+:){3,7}+[0-9a-fA-F]{0,4}+", ""},
        {"\\d{5,}+", ""}, // numbers of jobs, times
    };
    private static final List<Pattern> FIND = Arrays.stream(NAMELESS).map(rule -> Pattern.compile(rule[0])).collect(Collectors.toList());

    private Learn() {
    }

    /** @return the dictionary; empty where the texts have nothing in common */
    static byte[] words(List<TraceText.Masked> texts) {
        Set<String> persons = persons(texts.stream().map(t -> t.text).collect(Collectors.toList()));
        List<byte[]> samples = new ArrayList<>();
        for (TraceText.Masked text : texts) {
            try {
                samples.add(nameless(text.text, persons).getBytes(StandardCharsets.UTF_8));
            } catch (StackOverflowError e) {
                Log.line("a text is left out of the dictionary: too deep for the rules that take out names");
            }
        }
        int atLeast = Math.max(5, samples.size() / 200);
        return assembled(common(segments(samples), samples, atLeast));
    }

    /** The accounts of persons that the texts name, by a path or as who inserted a job; of one with a . also what stands before. */
    static Set<String> persons(List<String> texts) {
        Set<String> persons = new HashSet<>();
        for (String text : texts) {
            for (Matcher m = A_PERSON.matcher(text); m.find();) {
                String account = m.group(1) != null ? m.group(1) : m.group(2);
                int dot = account.indexOf('.');
                for (String name : dot < 0 ? new String[] {account} : new String[] {account, account.substring(0, dot)}) {
                    if (name.length() >= 3) persons.add(name);
                }
            }
        }
        return persons;
    }

    static String nameless(String text, Set<String> persons) {
        for (int i = 0; i < NAMELESS.length; i++) text = FIND.get(i).matcher(text).replaceAll(NAMELESS[i][1]);
        // an account with a . or a - or a _ in it is more than one word: gone as a whole, before its words are looked at
        for (String person : persons) if (!WORD.matcher(person).matches()) text = asAWord(person).matcher(text).replaceAll("");
        return WORD.matcher(text).replaceAll(word -> persons.contains(word.group()) ? "" : Matcher.quoteReplacement(word.group()));
    }

    private static Pattern asAWord(String name) {
        return Pattern.compile("(?<![A-Za-z0-9])" + Pattern.quote(name) + "(?![A-Za-z0-9])");
    }

    /**
     * How many of the accounts of persons that these texts name stand in the dictionary, each as a word of its own: then it is
     * not written. The texts it was tried on count, too, whose names the rules have not learnt.
     */
    static long personsLeft(List<String> texts, String words) {
        return persons(texts).stream().filter(person -> asAWord(person).matcher(words).find()).count();
    }

    /** How many names of machines are left, the parts of paths not among them: said when a dictionary is made. */
    static long machines(String text) {
        return A_MACHINE.matcher(text).results().count();
    }

    private static long piece(byte[] bytes, int at) {
        long piece = 0;
        for (int i = 0; i < PIECE; i++) piece = piece << 8 | bytes[at + i] & 0xff;
        return piece;
    }

    private static int bucket(long piece) {
        return (int) (piece * 0x9E3779B185EBCA87L >>> 64 - BITS);
    }

    /**
     * The segments, the best first, by zstd's COVER: the texts one after the other are cut into as many parts as segments are
     * wanted, and of each part in turn the best segment is taken, until there is enough. How many texts a piece of 8 bytes is
     * in is counted in buckets, which more than one piece can share: `common` counts again, exactly.
     */
    private static List<byte[]> segments(List<byte[]> samples) {
        int total = samples.stream().mapToInt(s -> s.length).sum();
        byte[] corpus = new byte[total];
        int[] buckets = new int[total]; // of the piece that starts at each place; -1: none, at the end of a text
        int[] texts = new int[1 << BITS];
        int[] last = new int[1 << BITS];
        int at = 0, number = 0;
        for (byte[] sample : samples) {
            System.arraycopy(sample, 0, corpus, at, sample.length);
            number++;
            for (int i = 0; i < sample.length; i++, at++) {
                if (i + PIECE > sample.length) {
                    buckets[at] = -1;
                    continue;
                }
                int bucket = bucket(piece(sample, i));
                buckets[at] = bucket;
                if (last[bucket] != number) {
                    last[bucket] = number;
                    texts[bucket]++;
                }
            }
        }
        List<byte[]> segments = new ArrayList<>();
        int parts = Math.max(1, Math.min(SIZE / SEGMENT, total / (10 * SEGMENT)));
        int[] inWindow = new int[1 << BITS];
        // half as much again as fits: `common` takes some away
        for (int part = 0, empty = 0, bytes = 0; bytes < SIZE + SIZE / 2 && empty < parts; part = (part + 1) % parts) {
            int from = part * (total / parts);
            int to = part == parts - 1 ? total : from + total / parts;
            int start = best(buckets, texts, inWindow, from, to);
            if (start < 0) {
                empty++;
                continue;
            }
            empty = 0;
            // from the first to the last piece that still counts: what is at its ends is taken already, or in one text only
            int first = -1, end = -1;
            for (int i = start; i < Math.min(start + SEGMENT, to); i++) {
                if (buckets[i] < 0 || texts[buckets[i]] < 2) continue;
                if (first < 0) first = i;
                end = i + PIECE;
                texts[buckets[i]] = 0;
            }
            byte[] segment = Arrays.copyOfRange(corpus, first, end);
            segments.add(segment);
            bytes += segment.length;
        }
        return segments;
    }

    /** Where in [from, to) the segment begins whose pieces, each once, are in the most texts; -1: none counts. */
    private static int best(int[] buckets, int[] texts, int[] inWindow, int from, int to) {
        long score = 0, most = 0;
        int best = -1;
        for (int i = from; i < to; i++) {
            if (buckets[i] >= 0 && inWindow[buckets[i]]++ == 0 && texts[buckets[i]] > 1) score += texts[buckets[i]];
            int out = i - SEGMENT;
            if (out >= from && buckets[out] >= 0 && --inWindow[buckets[out]] == 0 && texts[buckets[out]] > 1) score -= texts[buckets[out]];
            if (score > most) {
                most = score;
                best = Math.max(from, i - SEGMENT + 1);
            }
        }
        for (int i = Math.max(from, to - SEGMENT); i < to; i++) if (buckets[i] >= 0) inWindow[buckets[i]] = 0;
        return best;
    }

    /** Of each segment the runs whose every piece of 8 bytes is in `atLeast` of the texts, counted exactly. */
    private static List<byte[]> common(List<byte[]> segments, List<byte[]> samples, int atLeast) {
        Map<Long, int[]> counted = new HashMap<>(); // piece -> in how many texts, the last of them
        for (byte[] segment : segments) for (int i = 0; i + PIECE <= segment.length; i++) counted.put(piece(segment, i), new int[2]);
        int number = 0;
        for (byte[] sample : samples) {
            number++;
            for (int i = 0; i + PIECE <= sample.length; i++) {
                int[] count = counted.get(piece(sample, i));
                if (count != null && count[1] != number) {
                    count[0]++;
                    count[1] = number;
                }
            }
        }
        List<byte[]> runs = new ArrayList<>();
        for (byte[] segment : segments) {
            int from = -1;
            for (int i = 0; i + PIECE <= segment.length + 1; i++) {
                boolean common = i + PIECE <= segment.length && counted.get(piece(segment, i))[0] >= atLeast;
                if (common && from < 0) from = i;
                if (!common && from >= 0) {
                    runs.add(Arrays.copyOfRange(segment, from, i - 1 + PIECE));
                    from = -1;
                }
            }
        }
        return runs;
    }

    /** The runs, the best at the end, without any in which, or with what follows it, the search finds something. */
    private static byte[] assembled(List<byte[]> runs) {
        byte[] words = new byte[SIZE];
        int at = SIZE;
        for (byte[] run : runs) {
            if (at == 0) break;
            int take = Math.min(run.length, at);
            String with = new String(run, run.length - take, take, StandardCharsets.UTF_8) + new String(words, at, Math.min(200, SIZE - at), StandardCharsets.UTF_8);
            if (Secrets.anythingIn(with) != null) continue;
            at -= take;
            System.arraycopy(run, run.length - take, words, at, take);
        }
        return Arrays.copyOfRange(words, at, SIZE);
    }
}
