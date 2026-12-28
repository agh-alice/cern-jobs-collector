import org.json.simple.JSONValue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes tests/trace_text_pairs.json: a dictionary and texts with their packed form and md5, as the fetcher makes them, for
 * the tests here and for those of the loader in datalake-v2. All made up. The one argument is the file.
 */
public class TextPairs {
    static final String WORDS = "1700000000 [state     ]: Job state transition from STARTED to RUNNING |=| procinfotime: 1700000000 site: ALICE::Made-Up::ARC\n"
            + "1700000000 [trace     ]: Running JAliEn JobAgent\n1700000000 [trace     ]: Job inserted by central.example [Masterjob is \n"
            + "1700000000 [state     ]: Job state transition from SAVING to DONE |=| procinfotime: \n1700000000 [trace     ]: Uploading \n";

    private static Map<String, Object> of(String name, String text, Map<String, Object> saying, TraceText.Words words) {
        TraceText.Packed packed = TraceText.of(text, java.util.List.of(), words).packed;
        byte[] back = TraceText.unpacked(packed.bytes, words.words, packed.md5);
        if (!new String(back, StandardCharsets.UTF_8).equals(text)) throw new IllegalStateException("the text is changed: " + name);
        Map<String, Object> one = new LinkedHashMap<>();
        one.put("name", name);
        one.putAll(saying);
        one.put("bytes", packed.plain);
        one.put("md5", packed.md5);
        one.put("packed", Base64.getEncoder().encodeToString(packed.bytes));
        return one;
    }

    private static Map<String, Object> text(String name, String text, TraceText.Words words) {
        return of(name, text, Map.of("text", text), words);
    }

    public static void main(String[] args) throws Exception {
        TraceText.Words words = new TraceText.Words(1, WORDS.getBytes(StandardCharsets.UTF_8), 0);
        List<Object> cases = new ArrayList<>();
        cases.add(text("ordinary", "1700000000 [trace     ]: Job inserted by central.example [Masterjob is 7]\n"
                + "1700000005 [state     ]: Job state transition from WAITING to ASSIGNED |=| procinfotime: 1700000005 site: ALICE::Made-Up::ARC\n"
                + "1700000009 [trace     ]: Running JAliEn JobAgent /1.6.1-1 on wn1.made-up.example\n"
                + "1700000010 [proc      ]: 00:00:01 8 95.00 2.20 7.60 100.00 200.00 8 6 2000 15.20 100.00 200.00 10 12\n"
                + "1700000011 [state     ]: Job state transition from SAVING to DONE |=| procinfotime: 1700000011\n", words));
        cases.add(text("umlauts and odd characters", "Gr\u00FC\u00DFe \u00C4\u00D6\u00DC, Za\u017C\u00F3\u0142\u0107 g\u0119\u015Bl\u0105 ja\u017A\u0144\n\u4E2D\u6587 \uD83D\uDE80 \uD834\uDD1E \u2713 \u00B1 \u221E \uFFFD \uFEFF\n"
                + "tab\there, a return\r\nan escape \u001B[31mred\u001B[0m, a \u0001 and a \u007F\nback\\slashes \\n, 'quotes' and \"double\" ones, \\x41 <masked>", words));
        cases.add(text("empty", "", words));
        String unit = "1700000000 [trace     ]: Uploading file_1.root with Za\u017C\u00F3\u0142\u0107\n";
        int bytes = unit.getBytes(StandardCharsets.UTF_8).length;
        int times = (TraceText.LIMIT - 5) / bytes; // room for the end
        String end = "x".repeat(TraceText.LIMIT - 1 - times * bytes - 4) + "\uD834\uDD1E";
        cases.add(of("just below the limit", unit.repeat(times) + end, new LinkedHashMap<>(Map.of("unit", unit, "times", times, "end", end)), words));
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("about", "Made up, not of any real text. words: the preset dictionary of zlib (base64). Of each case: its text, or unit times over with end behind it; "
                + "the bytes of that in UTF-8, their md5, and packed (base64) as the fetcher makes it. Written by tests/java/TextPairs.java");
        all.put("dictionary", words.number);
        all.put("words", Base64.getEncoder().encodeToString(words.words));
        all.put("cases", cases);
        Files.writeString(Path.of(args[0]), JSONValue.toJSONString(all).replace("{\"name\"", "\n{\"name\"") + "\n");
        System.exit(0);
    }
}
