package eh.electric;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Pattern;

/** Only the closed schematic subset can reach Electric's native loader. */
public final class JelibGuard {
    private static final String ID = "[A-Za-z][A-Za-z0-9_]{0,47}";
    private static final String COORD = "-?[0-9]{1,6}(?:\\.[0-9]{1,6})?";
    private static final String END = "(?:" + ID + "|pin@[0-9]{1,7})\\|[gsd]?\\|" + COORD + "\\|" + COORD;
    private static final Pattern CELL = Pattern.compile("C" + ID + ";1\\{sch}\\|\\|schematic\\|[0-9]{1,16}\\|[0-9]{1,16}\\|");
    private static final Pattern PIN = Pattern.compile("NWire_Pin\\|pin@[0-9]{1,7}\\|\\|" + COORD + "\\|" + COORD + "\\|-0\\.5\\|-0\\.5\\|\\|");
    private static final Pattern FET = Pattern.compile("NTransistor\\|" + ID + "\\|D5G1;\\|" + COORD + "\\|" + COORD
            + "\\|\\|\\|(?:Y?R)?\\|2?\\|ATTR_length\\(D5G1;\\)D[0-9]{1,5}\\.0\\|ATTR_width\\(D5G1;\\)D[0-9]{1,5}\\.0");
    private static final Pattern ARC = Pattern.compile("Awire\\|(?:net@[0-9]{1,7}|" + ID + ")\\|(?:D5G1;)?\\|\\|[0-9]{0,4}\\|" + END + "\\|" + END);
    private static final Pattern EXPORT = Pattern.compile("E" + ID + "\\|\\|D5G2;\\|pin@[0-9]{1,7}\\|\\|[IOPG]");
    private static final Set<String> HEADER = Set.of("Hdesign|9.08", "Vschematic|sch");

    private JelibGuard() {}

    public static void validate(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || Files.size(path) > 4 * 1024 * 1024) throw new IOException("Unsupported JELIB size or type");
        boolean cell = false, ended = false;
        int headers = 0, count = 0;
        try (var reader = Files.newBufferedReader(path)) {
            for (String line; (line = reader.readLine()) != null;) {
                if (++count > 65000 || line.length() > 1024) throw new IOException("Oversized JELIB record");
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (!cell && HEADER.contains(line)) { headers++; continue; }
                if (!cell && headers == 2 && CELL.matcher(line).matches()) { cell = true; continue; }
                if (!cell || ended) throw new IOException("Unexpected JELIB block");
                if (line.equals("X")) { ended = true; continue; }
                if (line.equals("Ngeneric:Facet-Center|art@0||0|0||||AV") || PIN.matcher(line).matches()
                        || FET.matcher(line).matches() || ARC.matcher(line).matches() || EXPORT.matcher(line).matches()) continue;
                throw new IOException("Unsupported JELIB record at line " + count);
            }
        }
        if (!ended) throw new IOException("Truncated JELIB");
    }
}
