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
    private static final String END = "(?:" + ID + "|pin@[0-9]{1,7})\\|(?:" + ID + ")?\\|" + COORD + "\\|" + COORD;
    private static final Pattern CELL = Pattern.compile("C" + ID + ";1\\{sch}\\|\\|schematic\\|[0-9]{1,16}\\|[0-9]{1,16}\\|");
    private static final Pattern PIN = Pattern.compile("NWire_Pin\\|pin@[0-9]{1,7}\\|\\|" + COORD + "\\|" + COORD + "\\|-0\\.5\\|-0\\.5\\|\\|");
    private static final Pattern FET = Pattern.compile("NTransistor\\|" + ID + "\\|D5G1;\\|" + COORD + "\\|" + COORD
            + "\\|\\|\\|(?:Y?R)?\\|2?\\|ATTR_length\\(D5G1;\\)D[0-9]{1,5}\\.0\\|ATTR_width\\(D5G1;\\)D[0-9]{1,5}\\.0");
    private static final Pattern ARC = Pattern.compile("Awire\\|(?:net@[0-9]{1,7}|" + ID + ")\\|(?:D5G1;)?\\|\\|[0-9]{0,4}\\|" + END + "\\|" + END);
    private static final Pattern EXPORT = Pattern.compile("E" + ID + "\\|\\|D5G2;\\|pin@[0-9]{1,7}\\|\\|[IOPG]");

    private static final String NODE_ID = "(?:contact|pin|nmos|pmos|plnode|substr|well)@[0-9]{1,6}";
    private static final String LAYOUT_PORT = NODE_ID + "\\|(?:poly-left|diff-top|diff-bottom)?\\|" + COORD + "\\|" + COORD;
    private static final Pattern LAYOUT_CELL = Pattern.compile("C" + ID + ";1\\{lay}\\|\\|mocmos\\|0\\|0\\|");
    private static final Pattern LAYOUT_NODE = Pattern.compile(
            "N(?:Metal-1-(?:Polysilicon-1-Con|[NP]-Active-Con|Metal-2-Con|[NP]-Well-Con|Pin)|[NP]-(?:Transistor|Well-Node))\\|" +
            NODE_ID + "\\|\\|" + COORD + "\\|" + COORD + "\\|[0-9]{0,2}\\|[0-9]{0,2}\\|\\|");
    private static final Pattern LAYOUT_ARC = Pattern.compile(
            "A(?:Metal-[12]|Polysilicon-1|[NP]-Active)\\|net@[0-9]{1,6}\\|\\|\\|S(?:0|900|1800|2700)\\|" +
            LAYOUT_PORT + "\\|" + LAYOUT_PORT);
    private static final Pattern LAYOUT_EXPORT = Pattern.compile("E" + ID + "\\|\\|D5G2;\\|contact@[0-9]{1,6}\\|\\|[IOPG]");

    private JelibGuard() {}

    public static void layout(Path path) throws IOException {
        if (Files.isSymbolicLink(path) || Files.size(path) > 4 * 1024 * 1024) throw new IOException("Invalid layout size or type");
        int block = 0, count = 0;
        try (var reader = Files.newBufferedReader(path)) {
            for (String line; (line = reader.readLine()) != null;) {
                if (++count > 30000 || line.length() > 512) throw new IOException("Oversized layout record");
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (block == 0 && line.equals("Hlayout|9.08") || block == 1 && line.equals("Vlayout|lay") ||
                        block == 2 && LAYOUT_CELL.matcher(line).matches() || block == 3 && line.equals("X")) {
                    block++;
                    continue;
                }
                if (block == 3 && (line.equals("Ngeneric:Facet-Center|art@0||0|0||||AV") ||
                        LAYOUT_NODE.matcher(line).matches() || LAYOUT_ARC.matcher(line).matches() ||
                        LAYOUT_EXPORT.matcher(line).matches())) continue;
                throw new IOException("Unexpected layout record at line " + count);
            }
        }
        if (block != 4) throw new IOException("Missing layout cell");
    }

    private static final Pattern INSTANCE = Pattern.compile("I" + ID + ";1\\{sch}\\|" + ID +
            "\\|D5G1;\\|" + COORD + "\\|" + COORD + "\\|\\|\\|D5G4;");
    private record Terminal(String node, String port) {}
    private static final class Block {
        final Set<String> pins = new java.util.HashSet<>();
        final Set<String> transistors = new java.util.HashSet<>();
        final Set<String> ports = new java.util.HashSet<>();
        final java.util.Map<String,String> children = new java.util.HashMap<>();
        final java.util.List<Terminal> terminals = new java.util.ArrayList<>();
        boolean center;
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Malformed or ambiguous JELIB structure");
    }

    public static void validate(Path path) throws IOException {
        require(!Files.isSymbolicLink(path) && Files.size(path) <= 4 * 1024 * 1024);
        var cells = new java.util.HashMap<String,Block>();
        var names = new java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        Block cell = null;
        int count = 0, headers = 0;
        try (var reader = Files.newBufferedReader(path)) {
            for (String line; (line = reader.readLine()) != null;) {
                if (++count > 65000 || line.length() > 1024) throw new IOException("Oversized JELIB record");
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (headers == 0 && line.equals("Hdesign|9.08") || headers == 1 && line.equals("Vschematic|sch")) {
                    headers++;
                    continue;
                }
                require(headers == 2);
                if (cell == null && CELL.matcher(line).matches()) {
                    String name = line.substring(1,line.indexOf(';'));
                    require(cells.size() < 17 && names.add(name));
                    cell = new Block();
                    cells.put(name,cell);
                    continue;
                }
                require(cell != null);
                if (line.equals("X")) {
                    require(cell.center && !cell.ports.isEmpty() && cell.ports.size() <= 20);
                    require(cell.children.isEmpty() != cell.transistors.isEmpty());
                    cell = null;
                    continue;
                }
                if (line.equals("Ngeneric:Facet-Center|art@0||0|0||||AV")) {
                    require(!cell.center);
                    cell.center = true;
                    continue;
                }
                String[] row = line.split("\\|",-1);
                if (PIN.matcher(line).matches()) require(cell.pins.add(row[1]));
                else if (FET.matcher(line).matches()) require(cell.transistors.size() < 512 && cell.transistors.add(row[1]));
                else if (INSTANCE.matcher(line).matches()) {
                    String proto = row[0].substring(1,row[0].indexOf(';'));
                    require(cell.children.size() < 64 && cell.children.put(row[1],proto) == null);
                } else if (ARC.matcher(line).matches()) {
                    cell.terminals.add(new Terminal(row[5],row[6]));
                    cell.terminals.add(new Terminal(row[9],row[10]));
                } else if (EXPORT.matcher(line).matches()) {
                    require(cell.ports.add(row[0].substring(1)));
                    cell.terminals.add(new Terminal(row[3],""));
                } else throw new IOException("Unsupported JELIB record at line " + count);
            }
        }
        require(cell == null && !cells.isEmpty());
        int parents = 0, expanded = 0;
        var used = new java.util.HashSet<String>();
        for (var c : cells.values()) {
            if (!c.children.isEmpty()) parents++;
            for (String prototype : c.children.values()) {
                Block leaf = cells.get(prototype);
                require(leaf != null && leaf.children.isEmpty() && leaf != c);
                used.add(prototype);
                expanded += leaf.transistors.size();
                require(expanded <= 512);
            }
            for (var end : c.terminals) {
                if (end.port.isEmpty()) require(c.pins.contains(end.node));
                else if (c.transistors.contains(end.node)) require(Set.of("g","s","d").contains(end.port));
                else require(c.children.containsKey(end.node) && cells.get(c.children.get(end.node)).ports.contains(end.port));
            }
        }
        require(cells.size() == 1 ? parents == 0 : parents == 1 && used.size() == cells.size()-1);
    }
}
