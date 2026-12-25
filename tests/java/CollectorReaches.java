import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;

/**
 * CollectorReaches (classpath entry...): every class that the collector and MonALISA's client refer to, directly or
 * through others, by the constant pools of the classes, and by the class names in their strings, which the library loads
 * them by. Prints those that neither these entries nor this Java have. Nothing is started, so nothing can reach CERN.
 */
public final class CollectorReaches {
    private static final String[] ROOTS = {
        "JobsCollector", "JobsWriter", "JobStatusTable", "MonalisaSource", "lia/Monitor/JiniClient/Store/Main",
        "lia/Monitor/monitor/LoggerConfigClass", "org/postgresql/Driver",
    };

    /** Where a class is: a jar, or a directory. */
    private interface Entry {
        InputStream open(String name) throws IOException;
    }

    private final Map<String, Entry> where = new HashMap<>(); // by class name with slashes; the first entry wins

    private void add(String part) throws IOException {
        File file = new File(part);
        if (file.isDirectory()) {
            for (String name : file.list()) if (name.endsWith(".class")) where.putIfAbsent(name.substring(0, name.length() - 6), n -> new java.io.FileInputStream(new File(file, n + ".class")));
        } else if (part.endsWith(".jar")) {
            JarFile jar = new JarFile(file); // open until the program ends
            jar.stream().map(ZipEntry::getName).filter(n -> n.endsWith(".class"))
                    .forEach(n -> where.putIfAbsent(n.substring(0, n.length() - 6), name -> jar.getInputStream(jar.getEntry(name + ".class"))));
        }
    }

    private Set<String> missing() throws IOException {
        Deque<String> todo = new ArrayDeque<>(List.of(ROOTS));
        Set<String> seen = new HashSet<>(todo);
        Set<String> missing = new TreeSet<>();
        while (!todo.isEmpty()) {
            String name = todo.poll();
            Entry entry = where.get(name);
            if (entry == null) {
                if (!inJava(name)) missing.add(name);
                continue;
            }
            try (InputStream bytes = entry.open(name)) {
                for (String next : referred(bytes)) if (seen.add(next)) todo.add(next);
            }
        }
        return missing;
    }

    private static boolean inJava(String name) {
        try {
            Class.forName(name.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    /** The classes that one class file names (JVMS 4.4, the constant pool). */
    private List<String> referred(InputStream raw) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(raw));
        in.readInt();
        in.readInt(); // the version
        int count = in.readUnsignedShort();
        String[] texts = new String[count];
        int[] classes = new int[count];
        int[] strings = new int[count];
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            if (tag == 1) texts[i] = in.readUTF();
            else if (tag == 7) classes[i] = in.readUnsignedShort();
            else if (tag == 8) strings[i] = in.readUnsignedShort();
            else if (tag == 16 || tag == 19 || tag == 20) in.readUnsignedShort();
            else if (tag == 15) {
                in.readUnsignedByte();
                in.readUnsignedShort();
            } else if (tag == 5 || tag == 6) {
                in.readLong();
                i++; // these take two places
            } else in.readInt();
        }
        List<String> found = new ArrayList<>();
        for (int i = 1; i < count; i++) {
            if (classes[i] != 0) {
                String name = texts[classes[i]];
                while (name.startsWith("[")) name = name.substring(1);
                if (name.startsWith("L") && name.endsWith(";")) name = name.substring(1, name.length() - 1);
                if (name.length() > 1) found.add(name);
            }
            if (strings[i] != 0) {
                String name = texts[strings[i]].replace('.', '/');
                if (where.containsKey(name)) found.add(name);
            }
        }
        return found;
    }

    public static void main(String[] args) throws IOException {
        CollectorReaches reaches = new CollectorReaches();
        for (String part : args) reaches.add(part);
        reaches.missing().forEach(System.out::println);
    }
}
