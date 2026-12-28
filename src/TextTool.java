import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;

/**
 * Two things done by hand in the fetcher's container (docs/operations/job-details-fetcher.md):
 *
 * <pre>
 * java TextTool dictionary TEXTS MINUTES   make a dictionary of the texts of the traces that the fetcher reads meanwhile
 * java TextTool read JOB                   print the text of a job that trace_text has
 * </pre>
 *
 * The first looks at the files that the fetcher writes its traces into to read them, so CERN is asked nothing. Nothing of a
 * text is written anywhere or printed by it: only counts.
 */
final class TextTool {
    /** Fewer texts make a poor dictionary. */
    private static final int FEWEST = 100;
    /** Of texts, in bytes: what the program's memory is made for. */
    private static final long MOST = 16L << 20;

    private TextTool() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("dictionary")) {
            dictionary(Integer.parseInt(args[1]), Double.parseDouble(args[2]));
        } else if (args.length == 2 && args[0].equals("read")) {
            read(Long.parseLong(args[1]));
        } else {
            throw new IllegalArgumentException("TextTool dictionary TEXTS MINUTES, or TextTool read JOB");
        }
    }

    private static String need(String name) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) throw new IllegalArgumentException(name + " is not set: this runs in the fetcher's container");
        return value;
    }

    private static Landing landing() {
        Properties login = new Properties();
        login.setProperty("user", need("POSTGRES_USER"));
        login.setProperty("password", need("POSTGRES_PASSWORD"));
        return new Landing("jdbc:postgresql://" + need("POSTGRES_HOST") + ":" + need("POSTGRES_PORT") + "/" + need("POSTGRES_DB"), login, 60);
    }

    private static void read(long job) throws SQLException, IOException {
        try (Landing db = landing()) {
            db.open().setReadOnly(true);
            byte[] text = TextTables.textOf(db.open(), job);
            if (text == null) throw new IllegalStateException("trace_text has no text of job " + job);
            System.out.write(text);
            System.out.flush();
        }
    }

    /** The files of traces as the fetcher has them for the moment of reading them, the longest of each; in the order seen. */
    private static List<byte[]> seen(File top, int wanted, double minutes) throws InterruptedException {
        Map<String, byte[]> seen = new LinkedHashMap<>();
        long bytes = 0, begun = System.nanoTime(), said = begun, enough = 0;
        for (long now = begun; now - begun < minutes * 60e9; now = System.nanoTime()) {
            File[] dirs = top.listFiles(File::isDirectory);
            for (File dir : dirs == null ? new File[0] : dirs) {
                File[] files = dir.listFiles();
                for (File file : files == null ? new File[0] : files) {
                    try {
                        byte[] read = Files.readAllBytes(file.toPath());
                        byte[] before = seen.get(file.getName());
                        if (read.length > (before == null ? 0 : before.length)) {
                            bytes += read.length - (before == null ? 0 : before.length);
                            seen.put(file.getName(), read);
                        }
                    } catch (IOException e) {
                        // read and gone already
                    }
                }
            }
            if (enough == 0 && (seen.size() >= wanted || bytes >= MOST)) enough = now;
            if (enough != 0 && now - enough > 1_000_000_000L) break; // so that the last ones are whole
            if (now - said > 60e9) {
                Log.line("%d texts so far", seen.size());
                said = now;
            }
            Thread.sleep(0, 400_000);
        }
        return new ArrayList<>(seen.values());
    }

    private static void dictionary(int wanted, double minutes) throws InterruptedException {
        if (wanted < FEWEST) throw new IllegalArgumentException("a dictionary is made of " + FEWEST + " texts at least");
        List<byte[]> seen = seen(new File(need("STATE_DIR"), "traces"), wanted, minutes);
        List<TraceText.Masked> texts = new ArrayList<>();
        for (byte[] file : seen) {
            try {
                String text = new String(file, StandardCharsets.UTF_8);
                TraceText.Masked masked = TraceText.masked(text, Usage.of(text));
                if (masked != null) texts.add(masked);
            } catch (RuntimeException | StackOverflowError e) {
                Log.line("a text is left out: %s", e.getClass().getSimpleName()); // a message could quote it
            }
        }
        Log.line("%d texts, %d of them behind the mask with nothing left for the search", seen.size(), texts.size());
        if (texts.size() < FEWEST) throw new IllegalStateException("too few texts, no dictionary is made");
        // learnt from the earlier ones, tried on the later: as it will be used
        int later = texts.size() / 5;
        List<TraceText.Masked> learnt = texts.subList(0, texts.size() - later);
        List<TraceText.Masked> tried = texts.subList(texts.size() - later, texts.size());
        byte[] words = Learn.words(learnt);
        if (words.length == 0) throw new IllegalStateException("these texts have nothing in common, no dictionary is made");
        String all = new String(words, StandardCharsets.UTF_8);
        String found = Secrets.anythingIn(all);
        if (found != null) throw new IllegalStateException("the search finds something in the dictionary, it is not written: " + found);
        double plain = tried.stream().mapToInt(t -> t.text.getBytes(StandardCharsets.UTF_8).length).average().orElse(0);
        double packed = tried.stream().mapToInt(t -> TraceText.packedLength(t, words)).average().orElse(0);
        try (Landing db = landing()) {
            int number = TextTables.addWords(db.open(), words, packed);
            Log.line("dictionary %d written: %d bytes, learnt from %d texts", number, words.length, learnt.size());
        } catch (SQLException e) {
            // without the database's details, which can quote the row, and so the dictionary
            throw new IllegalStateException("the dictionary is not written: " + Landing.said(e));
        }
        Log.line("tried on %d later ones: %.0f bytes each in the mean, %.0f packed", tried.size(), plain, packed);
        long persons = Learn.persons(learnt.stream().map(t -> t.text).collect(Collectors.toList())).stream().filter(all::contains).count();
        Log.line("left in it: %d of the accounts of persons that these texts name, %d names of machines", persons, Learn.machines(all));
    }
}
