import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.jacoco.core.data.*;

/** Joins every per-JVM file: classes.tsv (index, name, probes) and tests.gz (name, then class index and probe bits). */
public class Compact {
    public static void main(String[] a) throws Exception {
        Map<String, Integer> classes = new LinkedHashMap<>(); List<Integer> probes = new ArrayList<>();
        Map<String, TreeMap<Integer, BitSet>> tests = new TreeMap<>();
        try (var files = Files.list(Path.of(a[0]))) {
            for (Path f : (Iterable<Path>) files.sorted()::iterator) {
                try (var in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(Files.newInputStream(f)), 1 << 16))) {
                    while (true) {
                        String name; try { name = in.readUTF(); } catch (EOFException end) { break; }
                        byte[] data = in.readNBytes(in.readInt());
                        var into = tests.computeIfAbsent(name.substring(0, name.lastIndexOf('\t')), k -> new TreeMap<>());
                        var reader = new ExecutionDataReader(new ByteArrayInputStream(data));
                        reader.setSessionInfoVisitor(s -> {});
                        reader.setExecutionDataVisitor(d -> {
                            Integer at = classes.get(d.getName());
                            if (at == null) { at = classes.size(); classes.put(d.getName(), at); probes.add(d.getProbes().length); }
                            boolean[] p = d.getProbes(); BitSet bits = into.computeIfAbsent(at, k -> new BitSet());
                            for (int i = 0; i < p.length; i++) if (p[i]) bits.set(i);
                        });
                        reader.read();
                    }
                } catch (EOFException | ZipException cut) { System.err.println("cut short: " + f + " " + cut); }
            }
        }
        Path to = Path.of(a[1]); Files.createDirectories(to);
        try (var w = Files.newBufferedWriter(to.resolve("classes.tsv"))) { int i = 0; for (String c : classes.keySet()) { w.write(i + "\t" + c + "\t" + probes.get(i) + "\n"); i++; } }
        try (var w = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(to.resolve("tests.gz")))))) {
            for (var t : tests.entrySet()) { w.write(t.getKey()); for (var c : t.getValue().entrySet()) if (!c.getValue().isEmpty()) { w.write("\t" + c.getKey() + ":"); boolean first = true; for (int b = c.getValue().nextSetBit(0); b >= 0; b = c.getValue().nextSetBit(b + 1)) { if (!first) w.write(','); w.write(Integer.toString(b, 36)); first = false; } } w.write("\n"); }
        }
        System.out.println("tests " + tests.size() + " classes " + classes.size());
    }
}
