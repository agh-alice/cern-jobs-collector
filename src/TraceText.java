import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * The text of a trace as trace_text keeps it (docs/decisions/0013): masked (Mask), without the lines that trace_usage gives
 * back where that is written (Usage.given), at most LIMIT bytes of UTF-8, searched once more for what gives access to
 * something (Secrets), and packed with a dictionary. A longer text is shortened in its middle before the mask. A text in which
 * the search still finds something is not kept: the line "text withheld: KIND" stands for it, and for one that cannot be made,
 * or that the database will not take, the line NOT_MADE. Nothing of a text is ever logged.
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
            masked = kept.withheld == null ? new Masked(kept.lean) : null;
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

    /** The text before it is packed: with all its lines, without those of the course, and what became of it. */
    private static final class Kept {
        final String all;
        final String lean;
        final boolean masked;
        final String withheld;
        final long maskNanos;
        final long searchNanos;

        Kept(String all, String lean, boolean masked, String withheld, long maskNanos, long searchNanos) {
            this.all = all;
            this.lean = lean;
            this.masked = masked;
            this.withheld = withheld;
            this.maskNanos = maskNanos;
            this.searchNanos = searchNanos;
        }
    }

    final int dictionary;
    /** Without the lines that trace_usage gives back: for where the course is written. */
    final Packed lean;
    /** With all of them: for where it is not. */
    final Packed all;
    /** The line NOT_MADE: for where the database refuses this one. */
    final Packed notMade;
    final boolean masked;
    final String withheld; // the kind that the search has found; else null
    final boolean failed; // could not be made: the line NOT_MADE stands for it

    private TraceText(Words words, Packed lean, Packed all, boolean masked, String withheld, boolean failed) {
        this.dictionary = words.number;
        this.lean = lean;
        this.all = all;
        this.notMade = words.notMade;
        this.masked = masked;
        this.withheld = withheld;
        this.failed = failed;
    }

    /** For a text that could not be made: the line that says so, which replaces what an earlier run has left. */
    static TraceText failed(Words words) {
        return new TraceText(words, words.notMade, words.notMade, false, null, true);
    }

    /** @param course of the trace, where trace_usage is kept; else null */
    static TraceText of(String text, Usage course, Words words) {
        Kept kept = kept(text, course);
        Packed lean = pack(kept.lean, words.words);
        Packed all = kept.all.equals(kept.lean) ? lean : pack(kept.all, words.words);
        if (tooLarge(lean) || tooLarge(all)) return failed(words);
        return new TraceText(words, lean, all, kept.masked, kept.withheld, false);
    }

    /** The text as it would be kept, without the course, and what was done to it. */
    static Trial trial(String text, Usage course) {
        return new Trial(kept(text, course));
    }

    /** How many bytes a text takes packed with these words. */
    static int packedLength(Masked text, byte[] words) {
        return pack(text.text, words).bytes.length;
    }

    private static Kept kept(String text, Usage course) {
        String clean = storable(text);
        // before the mask, which takes one message at a time and would not know the pieces for what they are
        if (Envelopes.overSeveralMessages(clean)) return withheld(Envelopes.SPLIT, false, 0, 0);
        Behind whole = behind(clean);
        String lean = whole.text;
        boolean masked = whole.masked;
        long maskNanos = whole.maskNanos;
        List<String> given = course == null ? List.of() : course.given;
        if (!given.isEmpty()) {
            if (utf8(clean, 0, clean.length()) <= LIMIT) {
                lean = without(whole.text, given);
            } else {
                // the lines go first: a long course is no reason to shorten what is left without it
                Behind rest = behind(without(clean, given));
                lean = rest.text;
                masked |= rest.masked;
                maskNanos += rest.maskNanos;
            }
        }
        // on exactly what is packed: lines that are taken out bring others together
        long began = System.nanoTime();
        String found = Secrets.in(whole.text);
        if (found == null && !lean.equals(whole.text)) found = Secrets.in(lean);
        long searchNanos = System.nanoTime() - began;
        if (found == null) return new Kept(whole.text, lean, masked, null, maskNanos, searchNanos);
        return withheld(found, masked, maskNanos, searchNanos);
    }

    /** The line that stands for a text in which something is: it says by what, and nothing of the text. */
    private static Kept withheld(String kind, boolean masked, long maskNanos, long searchNanos) {
        String instead = "text withheld: " + kind;
        return new Kept(instead, instead, masked, kind, maskNanos, searchNanos);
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

    /** At most LIMIT bytes: the two ends of a longer text are cut out of it first, and each is masked for itself. */
    private static Behind behind(String text) {
        long bytes = utf8(text, 0, text.length());
        String[] parts = bytes <= LIMIT ? new String[] {text} : new String[] {start(text, HALF), end(text, HALF)};
        long missing = bytes <= LIMIT ? 0 : bytes - utf8(parts[0], 0, parts[0].length()) - utf8(parts[1], 0, parts[1].length());
        boolean masked = false;
        long began = System.nanoTime();
        for (int i = 0; i < parts.length; i++) {
            String out = Mask.of(parts[i]);
            masked |= !out.equals(parts[i]);
            parts[i] = out;
        }
        long nanos = System.nanoTime() - began;
        String joined = parts.length == 1 ? parts[0] : joined(parts[0], parts[1], missing);
        // the mask can lengthen a short value: then the ends are cut once more, now that nothing is left to hide
        long length = utf8(joined, 0, joined.length());
        if (length > LIMIT) {
            String head = start(joined, HALF), tail = end(joined, HALF);
            joined = joined(head, tail, missing + length - utf8(head, 0, head.length()) - utf8(tail, 0, tail.length()));
        }
        return new Behind(joined, masked, nanos);
    }

    /** The line between the two says how much is missing. It is added behind the mask, which can so not take it along. */
    private static String joined(String head, String tail, long missing) {
        return head + (head.endsWith("\n") ? "" : "\n") + "text shortened: " + missing + " bytes are left out here\n" + tail;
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

    /** The text without these lines, each as often as it is named. */
    private static String without(String text, List<String> lines) {
        Map<String, Integer> gone = new HashMap<>();
        for (String line : lines) gone.merge(line, 1, Integer::sum);
        StringBuilder out = new StringBuilder(text.length());
        boolean first = true;
        for (String line : text.split("\n", -1)) {
            Integer left = gone.get(line);
            if (left != null && left > 0) {
                gone.put(line, left - 1);
                continue;
            }
            if (!first) out.append('\n');
            out.append(line);
            first = false;
        }
        return out.toString();
    }

    private static boolean tooLarge(Packed packed) {
        return packed.plain > SMALL && packed.bytes.length >= packed.plain;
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
