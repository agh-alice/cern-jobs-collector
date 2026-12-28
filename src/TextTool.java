import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Two things done by hand in the fetcher's container (docs/operations/job-details-fetcher.md):
 *
 * <pre>
 * java TextTool dictionary TEXTS MINUTES       make a dictionary of the texts of the traces that the fetcher reads meanwhile
 * java TextTool dictionary TEXTS MINUTES dry   the same way to the end, and nothing written: it says what it saw
 * java TextTool read JOB                       print the text of a job that trace_text has
 * </pre>
 *
 * The first looks at the files that the fetcher writes its traces into to read them, so CERN is asked nothing. Nothing of a
 * text is written anywhere or printed by it: only counts. It runs beside the fetcher, in its memory: only one at a time, and
 * only as long as whoever has started it holds its input open.
 */
final class TextTool {
    /** Fewer texts make a poor dictionary. */
    private static final int FEWEST = 100;
    /** Of texts, in bytes: what the program's memory is made for; and no file above MOST_OF_ONE is read. */
    private static final long MOST = 16L << 20;
    private static final long MOST_OF_ONE = 1L << 20;

    private TextTool() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length >= 3 && args.length <= 4 && args[0].equals("dictionary") && (args.length == 3 || args[3].equals("dry"))) {
            alone(() -> dictionary(Integer.parseInt(args[1]), Double.parseDouble(args[2]), args.length == 4));
        } else if (args.length == 2 && args[0].equals("read")) {
            read(Long.parseLong(args[1]));
        } else {
            throw new IllegalArgumentException("TextTool dictionary TEXTS MINUTES [dry], or TextTool read JOB");
        }
    }

    private interface Work {
        void run() throws InterruptedException;
    }

    /** Runs the work if no other is at it, and ends with the input: Ctrl-C at the other end of a kubectl exec ends it here. */
    private static void alone(Work work) throws IOException, InterruptedException {
        Path lock = Path.of(need("STATE_DIR"), "dictionary.lock");
        try (FileChannel file = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock held = file.tryLock()) {
            if (held == null) throw new IllegalStateException("another dictionary is being made here");
            Thread input = new Thread(() -> {
                try {
                    while (System.in.read() >= 0) continue;
                } catch (IOException e) {
                    // gone is closed
                }
                Log.line("its input is closed: ending");
                Runtime.getRuntime().halt(2);
            });
            input.setDaemon(true);
            input.start();
            work.run();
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
            for (File dir : sorted(top)) {
                for (File file : sorted(dir)) {
                    byte[] before = seen.get(file.getName());
                    long length = file.length();
                    // once enough are there, no new ones: only those that have grown are read again
                    if (length <= (before == null ? 0 : before.length) || length > MOST_OF_ONE || before == null && enough != 0) continue;
                    try {
                        byte[] read = Files.readAllBytes(file.toPath());
                        if (read.length <= MOST_OF_ONE) {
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
            Thread.sleep(0, 400_000); // the fetcher has a file for a millisecond or so: every 5 ms caught one in eight
        }
        return new ArrayList<>(seen.values());
    }

    /** What is in a directory, by name; nothing where it has gone meanwhile. */
    private static File[] sorted(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return new File[0];
        Arrays.sort(files);
        return files;
    }

    /** What was seen of the texts: counts and times only. */
    private static final class Seen {
        final List<TraceText.Masked> texts = new ArrayList<>(); // behind the mask, those that the search would keep
        private final Map<String, Integer> withheld = new TreeMap<>(); // by kind
        private int looked;
        private int touched;
        private long maskNanos;
        private long searchNanos;

        void look(byte[] file) {
            try {
                String text = new String(file, StandardCharsets.UTF_8);
                TraceText.Trial trial = TraceText.trial(text, Usage.of(text).given);
                looked++;
                if (trial.touched) touched++;
                maskNanos += trial.maskNanos;
                searchNanos += trial.searchNanos;
                if (trial.masked == null) withheld.merge(trial.withheld, 1, Integer::sum);
                else texts.add(trial.masked);
            } catch (RuntimeException | StackOverflowError e) {
                Log.line("a text is left out: %s", e.getClass().getSimpleName()); // a message could quote it
            }
        }

        void say() {
            int of = Math.max(1, looked);
            Log.line("%d texts; the mask has touched %d, %.2f%%; in the mean %.1f ms for the mask and %.1f ms for the search", looked, touched,
                    100.0 * touched / of, maskNanos / 1e6 / of, searchNanos / 1e6 / of);
            Log.line("withheld by the search: %d", looked - texts.size());
            withheld.forEach((kind, n) -> Log.line("  %d: %s", n, kind));
        }
    }

    /**
     * Learns a dictionary and says, in counts, what it saw. It is written only if the search finds nothing in it, no account of
     * a person that the texts name is left, and this is not a dry run.
     */
    private static void dictionary(int wanted, double minutes, boolean dry) throws InterruptedException {
        if (wanted < FEWEST) throw new IllegalArgumentException("a dictionary is made of " + FEWEST + " texts at least");
        Seen seen = new Seen();
        for (byte[] file : seen(new File(need("STATE_DIR"), "traces"), wanted, minutes)) seen.look(file);
        seen.say();
        List<TraceText.Masked> texts = seen.texts;
        if (texts.size() < FEWEST) throw new IllegalStateException("too few texts, no dictionary is made");
        // learnt from the earlier ones, tried on the later: as it will be used
        int later = texts.size() / 5;
        List<TraceText.Masked> learnt = texts.subList(0, texts.size() - later);
        List<TraceText.Masked> tried = texts.subList(texts.size() - later, texts.size());
        byte[] words = Learn.words(learnt);
        if (words.length == 0) throw new IllegalStateException("these texts have nothing in common, no dictionary is made");
        String all = new String(words, StandardCharsets.UTF_8);
        double plain = tried.stream().mapToInt(t -> t.text.getBytes(StandardCharsets.UTF_8).length).average().orElse(0);
        double packed = tried.stream().mapToInt(t -> TraceText.packedLength(t, words)).average().orElse(0);
        Log.line("a dictionary of %d bytes, learnt from %d texts, tried on %d later ones: %.0f bytes each in the mean, %.0f packed",
                words.length, learnt.size(), tried.size(), plain, packed);
        long persons = Learn.personsLeft(texts.stream().map(t -> t.text).collect(Collectors.toList()), all);
        Log.line("left in it: %d of the accounts of persons that these texts name, %d names of machines", persons, Learn.machines(all));
        // none that is written can be taken back
        String found = Secrets.anythingIn(all);
        if (found != null) throw new IllegalStateException("the search finds something in the dictionary, it is not written: " + found);
        if (persons > 0) throw new IllegalStateException("an account of a person is left in the dictionary, it is not written");
        if (dry) {
            Log.line("a dry run: nothing is written");
            return;
        }
        try (Landing db = landing()) {
            Log.line("dictionary %d written", TextTables.addWords(db.open(), words, packed));
        } catch (SQLException e) {
            // without the database's details, which can quote the row, and so the dictionary
            throw new IllegalStateException("the dictionary is not written: " + Landing.said(e));
        }
    }
}
