import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.regex.Pattern;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * The text of a trace as trace_text keeps it (docs/decisions/0013): without the lines that trace_usage gives back where that
 * is written (Usage.given), at most LIMIT bytes of UTF-8, masked (Mask), searched once more for what gives access to something
 * (Secrets), and packed with a dictionary. A longer text is shortened in its middle before the mask. A text in which an
 * envelope stands over several messages (Envelopes), or in which the search still finds something, is not kept: the line "text
 * withheld: KIND" stands for it, and for one that cannot be made, or that the database will not take, the line NOT_MADE.
 * Nothing of a text is ever logged. Of a text far too long only its ends are ever copied: CERN's answers can have 64 MB.
 *
 * A text is made in the thread that has the trace, and only its packed bytes are carried to the writer.
 */
final class TraceText {
    /**
     * The most bytes of UTF-8 that a text is kept with, and the most that whoever loads them bears. The longest real texts had
     * some 350 kB: jobs that CERN had put back again and again, with what each run did (docs/decisions/0013).
     */
    static final int LIMIT = 1 << 19;
    /** Of a longer text at most so many bytes of each end are kept, with a line between them. */
    static final int HALF = (LIMIT - 100) / 2;
    /** So many characters before or after a cut the start of a message is looked for: 16 Ki. */
    private static final int NEAR = LIMIT / 32;
    /** Where a message begins: its time and its tag, as Mask reads them. */
    private static final Pattern MESSAGE = Pattern.compile("[ \\t]*\\d{9,11} \\[[^\\]\\n]{0,12}\\]:");
    /**
     * The address of a job at an ARC computing element ends in an id of letters and digits that the second net takes for base64
     * (on real texts 12 of 19,688, 28 December 2026): it is masked, and the text kept. Here and not in Mask, which stays as it
     * was proved. Only where the id clearly ends, at a blank, a quote or the end, one mark of punctuation before them at most: of
     * a token that goes on, what stood behind the mark would be taken for done with. Anything else stays as it is, and is
     * searched as before.
     */
    private static final Pattern ARC_JOB = Pattern
            .compile("((?:gsiftp|https?)://[^/\\s]{1,200}/(?:jobs|arex)/)[A-Za-z0-9]{20,200}+(?=[/.,;:)\\]>]?(?:[\\s\"']|$))");
    /** What stands for a text that could not be made or written: an empty one says that nothing was left. */
    static final String NOT_MADE = "text not kept: could not be made";
    /** A text of fewer bytes need not get smaller: the header and the check of zlib alone are 10. */
    private static final int SMALL = 200;

    /** A dictionary of trace_text_dictionary. */
    static final class Words {
        final int number;
        final byte[] words;
        /** The bytes a text took packed with it, in the mean, when it was made; NaN where the table does not say. */
        final double madeAt;
        private final Packed notMade;

        Words(int number, byte[] words, double madeAt) {
            this.number = number;
            this.words = words.clone();
            this.madeAt = madeAt;
            notMade = pack(NOT_MADE, words);
        }
    }

    /** What goes into packed and md5: of the same bytes of UTF-8. */
    static final class Packed {
        final byte[] bytes;
        final String md5;
        final int plain;

        private Packed(byte[] bytes, String md5, int plain) {
            this.bytes = bytes;
            this.md5 = md5;
            this.plain = plain;
        }
    }

    /** A text behind the mask and the search, as it would be kept: what alone a dictionary is made of. */
    static final class Masked {
        final String text;

        private Masked(String text) {
            this.text = text;
        }
    }

    /** What the way to a kept text does with one, without packing it: for whoever makes a dictionary, and says what it saw. */
    static final class Trial {
        final Masked masked; // null where the text would be withheld: nothing else goes into a dictionary
        final String withheld; // the kind that the search has found; else null
        final boolean touched; // the mask has changed it
        final long maskNanos;
        final long searchNanos;

        private Trial(Kept kept) {
            masked = kept.withheld == null ? new Masked(kept.text) : null;
            withheld = kept.withheld;
            touched = kept.masked;
            maskNanos = kept.maskNanos;
            searchNanos = kept.searchNanos;
        }
    }

    /** Told what becomes of the texts, for Metrics. */
    interface Counts {
        /** A row written with a text: whether the mask has changed it, the search's kind where it is withheld, or neither. */
        void text(int plain, int packed, boolean masked, String withheld);

        /** Traces written without their text, or with NOT_MADE for it: it could not be made, or the database would not take it. */
        void textsRefused(long traces);
    }

    /** The text before it is packed, and what became of it. */
    private static final class Kept {
        final String text;
        final boolean masked;
        final String withheld;
        final long maskNanos;
        final long searchNanos;

        Kept(String text, boolean masked, String withheld, long maskNanos, long searchNanos) {
            this.text = text;
            this.masked = masked;
            this.withheld = withheld;
            this.maskNanos = maskNanos;
            this.searchNanos = searchNanos;
        }
    }

    final int dictionary;
    final Packed packed;
    /** The line NOT_MADE: for where the database refuses this one. */
    final Packed notMade;
    final boolean masked;
    final String withheld; // the kind that was found; else null
    final boolean failed; // could not be made: the line NOT_MADE stands for it

    private TraceText(Words words, Packed packed, boolean masked, String withheld, boolean failed) {
        this.dictionary = words.number;
        this.packed = packed;
        this.notMade = words.notMade;
        this.masked = masked;
        this.withheld = withheld;
        this.failed = failed;
    }

    /** For a text that could not be made: the line that says so, which replaces what an earlier run has left. */
    static TraceText failed(Words words) {
        return new TraceText(words, words.notMade, false, null, true);
    }

    /** @param given the lines of the course that are written elsewhere, and so left out */
    static TraceText of(String text, List<String> given, Words words) {
        Kept kept = kept(text, given);
        Packed packed = pack(kept.text, words.words);
        if (packed.plain > SMALL && packed.bytes.length >= packed.plain) return failed(words);
        return new TraceText(words, packed, kept.masked, kept.withheld, false);
    }

    /** The text as it would be kept, and what was done to it. */
    static Trial trial(String text, List<String> given) {
        return new Trial(kept(text, given));
    }

    /** How many bytes a text takes packed with these words. */
    static int packedLength(Masked text, byte[] words) {
        return pack(text.text, words).bytes.length;
    }

    private static Kept kept(String text, List<String> given) {
        // before the mask, which takes one message at a time and would not know the pieces for what they are
        if (Envelopes.overSeveralMessages(text)) return withheld(Envelopes.SPLIT, false, 0, 0);
        Behind behind = behind(text, given);
        // on exactly what is packed: lines that are taken out bring others together
        long began = System.nanoTime();
        String found = Secrets.in(behind.text);
        long searchNanos = System.nanoTime() - began;
        if (found == null) return new Kept(behind.text, behind.masked, null, behind.maskNanos, searchNanos);
        return withheld(found, behind.masked, behind.maskNanos, searchNanos);
    }

    /** The line that stands for a text in which something is: it says by what, and nothing of the text. */
    private static Kept withheld(String kind, boolean masked, long maskNanos, long searchNanos) {
        return new Kept("text withheld: " + kind, masked, kind, maskNanos, searchNanos);
    }

    /** A text behind the mask, whether that has changed it, and how long it took. */
    private static final class Behind {
        final String text;
        final boolean masked;
        final long maskNanos;

        Behind(String text, boolean masked, long maskNanos) {
            this.text = text;
            this.masked = masked;
            this.maskNanos = maskNanos;
        }
    }

    /** The text without the lines, at most LIMIT bytes, masked. */
    private static Behind behind(String text, List<String> given) {
        Map<String, Integer> lines = new HashMap<>();
        for (String line : given) lines.merge(line, 1, Integer::sum);
        long bytes = utf8(text, 0, text.length());
        int course = (int) given.stream().mapToLong(line -> utf8(line, 0, line.length()) + 1).sum();
        if (bytes - course <= LIMIT) {
            String rest = without(storable(text), lines);
            long left = utf8(rest, 0, rest.length());
            if (left <= LIMIT) return masked(new String[] {rest}, 0);
            String head = start(rest, HALF), tail = end(rest, HALF);
            return masked(new String[] {head, tail}, left - utf8(head, 0, head.length()) - utf8(tail, 0, tail.length()));
        }
        // far too long with or without them: only the ends are looked at, each with room for the lines that go from it
        String after = without(storable(end(text, HALF + course)), lines);
        String before = without(storable(start(text, HALF + course)), lines);
        String head = start(before, HALF), tail = end(after, HALF);
        return masked(new String[] {head, tail}, bytes - course - utf8(head, 0, head.length()) - utf8(tail, 0, tail.length()));
    }

    /**
     * @param parts a text, or the two ends of a longer one, each masked for itself
     * @param missing how many bytes of the longer one are left out between them
     */
    private static Behind masked(String[] parts, long missing) {
        boolean masked = false;
        long began = System.nanoTime();
        for (int i = 0; i < parts.length; i++) {
            String out = ARC_JOB.matcher(Mask.of(parts[i])).replaceAll("$1<masked>");
            masked |= !out.equals(parts[i]);
            parts[i] = out;
        }
        long nanos = System.nanoTime() - began;
        String head = parts[0], tail = parts[parts.length - 1];
        if (parts.length == 1 && utf8(head, 0, head.length()) <= LIMIT) return new Behind(head, masked, nanos);
        // the ends again where the mask has made them longer, as it does a short value: never inside one of its marks, whose rest
        // the search would take for a value
        String first = head.substring(0, outsideMask(head, start(head, HALF).length(), false));
        String last = tail.substring(outsideMask(tail, tail.length() - end(tail, HALF).length(), true));
        long gone = utf8(head, 0, head.length()) - utf8(first, 0, first.length()) - utf8(last, 0, last.length());
        if (parts.length == 2) gone += missing + utf8(tail, 0, tail.length());
        // the line between the two says how much is missing. It is added behind the mask, which can so not take it along
        String joined = first + (first.endsWith("\n") ? "" : "\n") + "text shortened: " + Math.max(0, gone) + " bytes are left out here\n" + last;
        return new Behind(joined, masked, nanos);
    }

    /**
     * Where to cut in place of `at`: where that is inside a mark of the mask, before the word that has it, or behind it. The
     * whole word goes, or the name left before the cut would be taken for one with a value.
     */
    private static int outsideMask(String text, int at, boolean behind) {
        int open = text.lastIndexOf('<', at - 1);
        int close = open < 0 ? -1 : text.indexOf('>', open);
        if (close < at || close - open >= Mask.ENVELOPE.length()) return at;
        int cut = behind ? close + 1 : open;
        while (behind && cut < text.length() && !ends(text.charAt(cut))) cut++;
        while (!behind && cut > 0 && !ends(text.charAt(cut - 1))) cut--;
        return cut;
    }

    /** As PostgreSQL and Parquet take it: no NUL and no half of a surrogate pair. The same text where there is none. */
    private static String storable(String text) {
        StringBuilder out = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++;
            } else if (c == 0 || Character.isSurrogate(c)) {
                if (out == null) out = new StringBuilder(text);
                out.setCharAt(i, '\uFFFD');
            }
        }
        return out == null ? text : out.toString();
    }

    private static int utf8(int codePoint) {
        if (codePoint < 0x80) return 1;
        if (codePoint < 0x800) return 2;
        return codePoint < 0x10000 ? 3 : 4;
    }

    private static long utf8(String text, int from, int to) {
        long bytes = 0;
        for (int i = from; i < to;) {
            int c = text.codePointAt(i);
            bytes += utf8(c);
            i += Character.charCount(c);
        }
        return bytes;
    }

    /** Whether a line that begins a message begins at `at`. */
    private static boolean message(String text, int at) {
        return MESSAGE.matcher(text).region(at, text.length()).lookingAt();
    }

    /** The start of the text, at most `most` bytes: to where a message begins, if one does near there, else to a whole character. */
    private static String start(String text, int most) {
        int end = 0;
        for (int bytes = 0; end < text.length();) {
            int c = text.codePointAt(end);
            bytes += utf8(c);
            if (bytes > most) break;
            end += Character.charCount(c);
        }
        if (end == text.length()) return text;
        for (int line = text.lastIndexOf('\n', end - 1); line >= 0 && end - line <= NEAR; line = text.lastIndexOf('\n', line - 1)) {
            if (message(text, line + 1)) return text.substring(0, line + 1);
        }
        return text.substring(0, end);
    }

    /** The end of the text, at most `most` bytes: from where a message begins, if one does near there, else from a whole character. */
    private static String end(String text, int most) {
        int from = text.length();
        for (int bytes = 0; from > 0;) {
            int c = text.codePointBefore(from);
            bytes += utf8(c);
            if (bytes > most) break;
            from -= Character.charCount(c);
        }
        if (from == 0) return text;
        for (int line = text.indexOf('\n', from - 1); line >= 0 && line - from < NEAR; line = text.indexOf('\n', line + 1)) {
            if (message(text, line + 1)) return text.substring(line + 1);
        }
        // Inside a message the first word is what a cut has left of one. A signed access is one word: without what stood
        // before it, nothing says what its pieces are.
        for (int at = from; !ends(text.charAt(from - 1)) && at < text.length() && at - from < NEAR; at++) {
            if (ends(text.charAt(at))) return text.substring(at + 1);
        }
        return text.substring(from);
    }

    /** Whether a word ends here. */
    private static boolean ends(char c) {
        return Character.isWhitespace(c) || c == '"' || c == '\'';
    }

    /**
     * The text without these lines, each taken as often as it is named there, which is counted down: of like lines the later go.
     * Nothing is copied of the text but what is compared and what stays: it can have millions of lines.
     */
    private static String without(String text, Map<String, Integer> lines) {
        if (lines.isEmpty()) return text;
        Set<Integer> lengths = lines.keySet().stream().map(String::length).collect(Collectors.toSet());
        List<int[]> gone = new ArrayList<>(); // where each begins and ends, the last first
        for (int end = text.length();;) {
            int start = text.lastIndexOf('\n', end - 1) + 1;
            if (lengths.contains(end - start)) {
                String line = text.substring(start, end);
                if (lines.getOrDefault(line, 0) > 0) {
                    lines.merge(line, -1, Integer::sum);
                    gone.add(new int[] {start, end});
                }
            }
            if (start == 0) break;
            end = start - 1;
        }
        if (gone.isEmpty()) return text;
        StringBuilder out = new StringBuilder(text.length());
        int from = 0;
        for (int i = gone.size() - 1; i >= 0; i--) {
            out.append(text, from, gone.get(i)[0]);
            from = Math.min(text.length(), gone.get(i)[1] + 1); // with its end
        }
        out.append(text, from, text.length());
        // the last line has gone: and what ended the one before it
        if (gone.get(0)[1] == text.length() && out.length() > 0 && out.charAt(out.length() - 1) == '\n') out.setLength(out.length() - 1);
        return out.toString();
    }

    private static Packed pack(String text, byte[] words) {
        byte[] plain = text.getBytes(StandardCharsets.UTF_8);
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION);
        try {
            deflater.setDictionary(words);
            deflater.setInput(plain);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(256 + plain.length / 4);
            byte[] some = new byte[8192];
            while (!deflater.finished()) out.write(some, 0, deflater.deflate(some));
            return new Packed(out.toByteArray(), md5(plain), plain.length);
        } finally {
            deflater.end(); // its memory is not the Java heap's
        }
    }

    static String md5(byte[] bytes) {
        try {
            return String.format("%032x", new BigInteger(1, MessageDigest.getInstance("MD5").digest(bytes)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java has it
        }
    }

    /**
     * The bytes of UTF-8 that were packed, checked as the loader checks them.
     *
     * @throws IllegalArgumentException where they are not those of md5, or more than LIMIT
     */
    static byte[] unpacked(byte[] packed, byte[] words, String md5) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(packed);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] some = new byte[8192];
            while (!inflater.finished() && out.size() <= LIMIT) {
                int n = inflater.inflate(some);
                out.write(some, 0, n);
                if (n > 0) continue;
                if (inflater.needsDictionary()) inflater.setDictionary(words);
                else if (!inflater.finished()) throw new IllegalArgumentException("the packed text ends too early");
            }
            if (out.size() > LIMIT) throw new IllegalArgumentException("more than " + LIMIT + " bytes");
            if (!md5(out.toByteArray()).equals(md5)) throw new IllegalArgumentException("not the text of this md5");
            return out.toByteArray();
        } catch (DataFormatException e) {
            throw new IllegalArgumentException("not a packed text: " + e.getMessage(), e);
        } finally {
            inflater.end();
        }
    }
}
