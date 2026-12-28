import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * The text of a trace as trace_text keeps it (docs/decisions/0013): first masked (Mask), then without the lines that
 * trace_usage gives back where that is written (Usage.given), at most a mebibyte of UTF-8, searched once more for what gives
 * access to something (Secrets), and packed with a dictionary. A text in which the search still finds something is not kept:
 * the line "text withheld: KIND" stands for it. Nothing of a text is ever logged.
 *
 * A text is made in the thread that has the trace, and only its packed bytes are carried to the writer.
 */
final class TraceText {
    /** The most bytes of UTF-8 that a text may have: the loader refuses more. */
    static final int LIMIT = 1 << 20;
    /** Of a longer text so many bytes of each end are kept, with a line between them. */
    private static final int HALF = (LIMIT - 100) / 2;
    /** And so many more of each end are masked, so that the mask has seen what stood around the cuts. */
    private static final int AROUND = 1 << 16;
    /** A text of fewer bytes need not get smaller: the header and the check of zlib alone are 10. */
    private static final int SMALL = 200;

    /** A dictionary of trace_text_dictionary. */
    static final class Words {
        final int number;
        final byte[] words;
        /** The bytes a text took packed with it, in the mean, when it was made; NaN where the table does not say. */
        final double madeAt;
        private final Packed empty;

        Words(int number, byte[] words, double madeAt) {
            this.number = number;
            this.words = words.clone();
            this.madeAt = madeAt;
            empty = pack("", words);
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

    /** Told what becomes of the texts, for Metrics. */
    interface Counts {
        /** A row written with a text: whether the mask has changed it, the search's kind where it is withheld, or neither. */
        void text(int plain, int packed, boolean masked, String withheld);

        /** Traces written without their text, or with an empty one: it could not be made, or the database would not take it. */
        void textsRefused(long traces);
    }

    /** The text before it is packed: with all its lines, without those of the course, and what became of it. */
    private static final class Kept {
        final String all;
        final String lean;
        final boolean masked;
        final String withheld;

        Kept(String all, String lean, boolean masked, String withheld) {
            this.all = all;
            this.lean = lean;
            this.masked = masked;
            this.withheld = withheld;
        }
    }

    final int dictionary;
    /** Without the lines that trace_usage gives back: for where the course is written. */
    final Packed lean;
    /** With all of them: for where it is not. */
    final Packed all;
    /** An empty text: for where the database refuses this one. */
    final Packed empty;
    final boolean masked;
    final String withheld; // the kind that the search has found; else null
    final boolean failed; // could not be made: empty stands for it

    private TraceText(Words words, Packed lean, Packed all, boolean masked, String withheld, boolean failed) {
        this.dictionary = words.number;
        this.lean = lean;
        this.all = all;
        this.empty = words.empty;
        this.masked = masked;
        this.withheld = withheld;
        this.failed = failed;
    }

    /** An empty text, which replaces what an earlier run has left: for one that could not be made. */
    static TraceText failed(Words words) {
        return new TraceText(words, words.empty, words.empty, false, null, true);
    }

    /** @param course of the trace, where trace_usage is kept; else null */
    static TraceText of(String text, Usage course, Words words) {
        Kept kept = kept(text, course);
        Packed lean = pack(kept.lean, words.words);
        Packed all = kept.all.equals(kept.lean) ? lean : pack(kept.all, words.words);
        if (tooLarge(lean) || tooLarge(all)) return failed(words);
        return new TraceText(words, lean, all, kept.masked, kept.withheld, false);
    }

    /** @return the text as it would be kept, without the course; null where it would be withheld */
    static Masked masked(String text, Usage course) {
        Kept kept = kept(text, course);
        return kept.withheld == null ? new Masked(kept.lean) : null;
    }

    /** How many bytes a text takes packed with these words. */
    static int packedLength(Masked text, byte[] words) {
        return pack(text.text, words).bytes.length;
    }

    private static Kept kept(String text, Usage course) {
        String clean = storable(text);
        long bytes = utf8(clean, 0, clean.length());
        // of a text far too long only the ends are masked: the mask has been tried up to a mebibyte
        String[] parts = bytes <= LIMIT ? new String[] {clean} : new String[] {start(clean, HALF + AROUND), end(clean, HALF + AROUND)};
        boolean masked = false;
        for (int i = 0; i < parts.length; i++) {
            String out = Mask.of(parts[i]);
            masked |= !out.equals(parts[i]);
            parts[i] = out;
        }
        String all = fitted(parts, bytes);
        List<String> given = course == null ? List.of() : course.given;
        String lean = all;
        if (!given.isEmpty()) {
            String[] rest = Arrays.stream(parts).map(part -> without(part, given)).toArray(String[]::new);
            long gone = 0;
            for (int i = 0; i < parts.length; i++) gone = Math.max(gone, utf8(parts[i], 0, parts[i].length()) - utf8(rest[i], 0, rest[i].length()));
            lean = fitted(rest, bytes - gone);
        }
        // on exactly what is packed: lines that are taken out bring others together
        String found = Secrets.in(all);
        if (found == null && !lean.equals(all)) found = Secrets.in(lean);
        if (found == null) return new Kept(all, lean, masked, null);
        String instead = "text withheld: " + found;
        return new Kept(instead, instead, masked, found);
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

    /** The start of the text, at most `most` bytes, to the end of a line where one ends in its second half. */
    private static String start(String text, int most) {
        int end = 0;
        for (int bytes = 0; end < text.length();) {
            int c = text.codePointAt(end);
            bytes += utf8(c);
            if (bytes > most) break;
            end += Character.charCount(c);
        }
        if (end == text.length()) return text;
        int line = text.lastIndexOf('\n', end - 1);
        return text.substring(0, line >= end / 2 ? line + 1 : end);
    }

    /** The end of the text, at most `most` bytes, from the start of a line where one starts in its first half. */
    private static String end(String text, int most) {
        int from = text.length();
        for (int bytes = 0; from > 0;) {
            int c = text.codePointBefore(from);
            bytes += utf8(c);
            if (bytes > most) break;
            from -= Character.charCount(c);
        }
        if (from == 0) return text;
        int line = text.indexOf('\n', from);
        return text.substring(line >= 0 && line - from < (text.length() - from) / 2 ? line + 1 : from);
    }

    /**
     * @param parts the whole text behind the mask; or of one far too long its two ends
     * @param bytes what the whole had
     * @return the text, or of one above LIMIT its start and its end with a line between them that says how much is missing
     */
    private static String fitted(String[] parts, long bytes) {
        if (parts.length == 1 && utf8(parts[0], 0, parts[0].length()) <= LIMIT) return parts[0];
        String head = start(parts[0], HALF);
        String tail = end(parts[parts.length - 1], HALF);
        long all = parts.length == 1 ? utf8(parts[0], 0, parts[0].length()) : bytes;
        long missing = Math.max(0, all - utf8(head, 0, head.length()) - utf8(tail, 0, tail.length()));
        return head + (head.endsWith("\n") ? "" : "\n") + "text shortened: " + missing + " bytes are left out here\n" + tail;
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
