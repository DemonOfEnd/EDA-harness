package eh.electric;

import com.sun.electric.database.EditingPreferences;
import com.sun.electric.database.hierarchy.Cell;
import com.sun.electric.database.hierarchy.Export;
import com.sun.electric.database.hierarchy.Library;
import com.sun.electric.database.network.Netlist;
import com.sun.electric.database.network.Network;
import com.sun.electric.database.prototype.PortCharacteristic;
import com.sun.electric.database.topology.ArcInst;
import com.sun.electric.database.topology.NodeInst;
import com.sun.electric.database.topology.PortInst;
import com.sun.electric.database.variable.VarContext;
import com.sun.electric.technology.PrimitiveNode;
import com.sun.electric.technology.technologies.Generic;
import com.sun.electric.technology.technologies.Schematics;
import com.sun.electric.tool.drc.DRC;
import com.sun.electric.tool.drc.Schematic;
import com.sun.electric.tool.io.output.Spice;
import com.sun.electric.util.math.Orientation;

import java.awt.geom.Point2D;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static java.util.Objects.requireNonNull;

/** One flat, scalar, three-terminal CMOS cell. No expressions or model files. */
final class SchematicIO {
    private final Schematics tech = Schematics.tech();
    private final EditingPreferences prefs = EditingPreferences.getInstance();
    private final Map<String, PortCharacteristic> ports = new TreeMap<>();
    private final List<Mos> devices = new ArrayList<>();
    private final Map<String, List<PortInst>> connections = new TreeMap<>();
    private Cell cell;

    record Mos(String id, boolean p, String gate, String source, String drain, int width, int length) {}

    static String id(String value) {
        if (!value.matches("[A-Za-z][A-Za-z0-9_]{0,47}"))
            throw new IllegalArgumentException("Invalid circuit identifier");
        return value;
    }

    private static int dimension(String value) {
        int n = Integer.parseInt(value);
        if (n < 1 || n > 10000) throw new IllegalArgumentException("Invalid dimensions in lambda");
        return n;
    }

    record Net(String name, List<Mos> devices, Map<String, PortCharacteristic> ports) {}

    static Net parse(Path input) throws IOException { return parse(Files.readAllLines(input)); }

    static Net parse(List<String> lines) {
        var devices = new ArrayList<Mos>();
        var ports = new TreeMap<String, PortCharacteristic>();
        if (lines.size() < 3 || lines.size() > 4096) throw new IllegalArgumentException("Invalid circuit size");
        String[] header = lines.get(0).split("\t", -1);
        if (header.length != 2 || !header[0].equals("cell")) throw new IllegalArgumentException("Missing cell");
        String name = id(header[1]);
        for (String line : lines.subList(1, lines.size())) {
            String[] t = line.split("\t", -1);
            if (t[0].equals("port") && t.length == 3) {
                if (ports.put(id(t[1]), PortCharacteristic.valueOf(t[2])) != null)
                    throw new IllegalArgumentException("Duplicate port");
            } else if (t[0].equals("mos") && t.length == 8 && (t[2].equals("N") || t[2].equals("P"))) {
                devices.add(new Mos(id(t[1]), t[2].equals("P"), id(t[3]), id(t[4]), id(t[5]),
                        dimension(t[6]), dimension(t[7])));
            } else throw new IllegalArgumentException("Unknown schematic instruction");
        }
        if (devices.isEmpty() || ports.isEmpty()) throw new IllegalArgumentException("Empty design");
        devices.sort(Comparator.comparing(Mos::id));
        return new Net(name, List.copyOf(devices), Collections.unmodifiableMap(ports));
    }

    Cell create(Library lib, Path input) throws IOException { return create(lib,parse(input),false); }

    Cell create(Library lib, Net net, boolean leftPorts) {
        ports.putAll(net.ports);
        devices.addAll(net.devices);
        cell = requireNonNull(Cell.makeInstance(prefs, lib, net.name + "{sch}"));
        cell.setTechnology(tech);
        if (!leftPorts && isInverter()) inverter();
        else matrix();
        cell.lowLevelSetCreationDate(new Date(0));
        cell.lowLevelSetRevisionDate(new Date(0));
        return cell;
    }

    private boolean isInverter() {
        return devices.size() == 2 && devices.get(0).p != devices.get(1).p &&
                ports.keySet().equals(Set.of("A", "Y", "VDD", "GND")) &&
                devices.stream().allMatch(m -> m.gate.equals("A") && m.drain.equals("Y") &&
                        m.source.equals(m.p ? "VDD" : "GND"));
    }

    private NodeInst mos(Mos m, double x, double y, Orientation orient) {
        var function = m.p ? PrimitiveNode.Function.TRAPMOS : PrimitiveNode.Function.TRANMOS;
        var node = requireNonNull(NodeInst.makeInstance(tech.transistorNode, prefs, new Point2D.Double(x, y),
                4, 4, cell, orient, m.id, function));
        // Electric 9.08 Schematics.java:2492 recursively calls the double overload.
        node.setPrimitiveNodeSize((Object) (double) m.width, (Object) (double) m.length, prefs);
        return node;
    }

    PortInst pin(double x, double y) {
        return requireNonNull(NodeInst.makeInstance(tech.wirePinNode, prefs,
                new Point2D.Double(x, y), 0, 0, cell)).getOnlyPortInst();
    }

    PortInst port(String name, double x, double y) {
        var pin = pin(x, y);
        requireNonNull(Export.newInst(cell, pin, name, prefs, ports.get(name)));
        return pin;
    }

    ArcInst wire(PortInst a, PortInst b) {
        return requireNonNull(ArcInst.makeInstance(tech.wire_arc, prefs, a, b), "wire creation");
    }

    /** Conventional vertical pull-up/pull-down pair with explicit junctions. */
    private void inverter() {
        var gate = pin(-5, 0);
        var drain = pin(2, 0);
        wire(port("A", -12, 0), gate);
        wire(drain, port("Y", 9, 0));
        for (var m : devices) {
            double y = m.p ? 7 : -7;
            var node = mos(m, 0, y, m.p ? Orientation.YR : Orientation.R);
            var elbow = pin(-5, y);
            wire(node.findPortInst("g"), elbow);
            wire(elbow, gate);
            wire(node.findPortInst("s"), port(m.source, 2, 2 * y));
            wire(node.findPortInst("d"), drain);
        }
    }

    void connect(String net, PortInst terminal) {
        connections.computeIfAbsent(net, ignored -> new ArrayList<>()).add(terminal);
    }

    /** Parallel routing tracks. Crossings without a pin are never electrical junctions. */
    private void matrix() {
        int x = 0;
        for (var m : devices) {
            var n = mos(m, x, 7, Orientation.IDENT);
            var g = pin(x - 5, 8);
            wire(n.findPortInst("g"), g);
            connect(m.gate, g);
            connect(m.source, n.findPortInst("s"));
            connect(m.drain, n.findPortInst("d"));
            x += 14;
        }
        route(0);
    }

    void top(Cell parent, Map<String, PortCharacteristic> exports) {
        this.cell = parent;
        ports.putAll(exports);
    }

    void route(int firstY) {
        if (!connections.keySet().containsAll(ports.keySet()))
            throw new IllegalArgumentException("Unconnected export");
        int y = firstY;
        for (var entry : connections.entrySet()) {
            String net = entry.getKey();
            var terminals = entry.getValue();
            terminals.sort(Comparator.comparingDouble(p -> p.getCenter().getX()));
            boolean internal = !ports.containsKey(net);
            if (internal && terminals.size() < 2) throw new IllegalArgumentException("Dangling internal net");
            PortInst last = internal ? null : port(net, -12, y);
            for (var terminal : terminals) {
                var joint = pin(terminal.getCenter().getX(), y);
                var vertical = wire(terminal, joint);
                if (last == null) {
                    if (vertical.setName(net, prefs)) throw new IllegalStateException("Cannot name net");
                } else wire(last, joint);
                last = joint;
            }
            y -= 4;
        }
    }

    static String net(Netlist nl, PortInst terminal) {
        Network network = requireNonNull(nl.getNetwork(terminal), "Disconnected terminal");
        return id(network.getName());
    }

    private static int exact(double n) {
        if (n != Math.rint(n) || !Double.isFinite(n)) throw new IllegalArgumentException("Non-integral lambda");
        return dimension(Integer.toString((int)n));
    }

    static List<String> records(Cell c) {
        if (!c.isSchematic() || c.getTechnology() != Schematics.tech())
            throw new IllegalArgumentException("Expected a schematic");
        var nl = requireNonNull(c.getNetlist(), "Unavailable netlist");
        var rows = new ArrayList<String>();
        var portNets = new HashSet<Network>();
        for (var it = c.getExports(); it.hasNext();) {
            var e = it.next();
            var net = requireNonNull(nl.getNetwork(e, 0));
            if (!portNets.add(net) || !net.getName().equals(e.getName()))
                throw new IllegalArgumentException("Aliased port");
            rows.add(String.join("\t", "port", id(e.getName()), e.getCharacteristic().name()));
        }
        int devices = 0;
        for (var it = c.getNodes(); it.hasNext();) {
            var n = it.next();
            if (Generic.isCellCenter(n) || n.getProto() == Schematics.tech().wirePinNode) continue;
            if (n.isCellInstance() || n.getProto() != Schematics.tech().transistorNode)
                throw new IllegalArgumentException("Unsupported instance");
            String type = switch (n.getFunction()) {
                case TRANMOS -> "N";
                case TRAPMOS -> "P";
                default -> throw new IllegalArgumentException("Unsupported transistor");
            };
            var size = requireNonNull(n.getTransistorSize(VarContext.globalContext));
            rows.add(String.join("\t", "mos", id(n.getName()), type,
                    net(nl, n.findPortInst("g")), net(nl, n.findPortInst("s")), net(nl, n.findPortInst("d")),
                    Integer.toString(exact(size.getDoubleWidth())), Integer.toString(exact(size.getDoubleLength()))));
            devices++;
        }
        if (devices == 0) throw new IllegalArgumentException("No MOS devices");
        Collections.sort(rows);
        rows.add(0, "cell\t" + id(c.getName()));
        return rows;
    }

    static void extract(Cell c, Path path) throws IOException {
        var rows = records(c);
        Files.write(path,rows);
        statistics(c,c.getNetlist().getNumNetworks(),(int)rows.stream().filter(s -> s.startsWith("mos\t")).count());
    }

    static void statistics(Cell c, int nets, int devices) throws IOException {
        Files.writeString(Path.of("stats.tsv"), String.join("\t", "stats", "" + nets,
                "" + c.getNumNodes(), "" + c.getNumArcs(), "" + c.getNumPorts(), "" + devices) + "\n");
    }

    static void check(Cell c) throws IOException {
        var log = DRC.getDRCErrorLogger(false, "");
        Schematic.doCheck(log, c, null, new DRC.DRCPreferences(true));
        var lines = new ArrayList<String>();
        lines.add("schematic-drc\t" + log.getNumErrors() + "\t" + log.getNumWarnings());
        log.getLogs().forEachRemaining(item -> lines.add(item.getMessage().replaceAll("[\\r\\n\\t]", " ")));
        Files.write(Path.of("drc.tsv"), lines);
    }

    static void spice(Cell cell) throws IOException {
        var preferences = new Spice.SpicePreferences(true, false);
        preferences.writeSubcktTopCell = true;
        preferences.writeTopCellInstance = false;
        preferences.includeDateAndVersionInOutput = false;
        preferences.ignoreModelFiles = true;
        preferences.writeTransSizeInLambda = true;
        var result = preferences.doOutput(cell, VarContext.globalContext, "design.spi");
        if (result == null || result.getNumErrors() != 0 || !Files.isRegularFile(Path.of("design.spi")))
            throw new IOException("Electric SPICE export failed");
    }
}
