package eh.electric;

import com.sun.electric.Main;
import com.sun.electric.database.EditingPreferences;
import com.sun.electric.database.hierarchy.Cell;
import com.sun.electric.database.hierarchy.EDatabase;
import com.sun.electric.database.hierarchy.Export;
import com.sun.electric.database.hierarchy.Library;
import com.sun.electric.database.topology.ArcInst;
import com.sun.electric.database.topology.NodeInst;
import com.sun.electric.database.topology.PortInst;
import com.sun.electric.database.variable.VarContext;
import com.sun.electric.technology.Technology;
import com.sun.electric.tool.Job;
import com.sun.electric.tool.drc.DRC;
import com.sun.electric.tool.drc.Quick;
import com.sun.electric.tool.io.FileType;
import com.sun.electric.tool.io.input.LibraryFiles;
import com.sun.electric.tool.io.output.GDS;
import com.sun.electric.tool.io.output.Output;
import com.sun.electric.tool.ncc.Ncc;
import com.sun.electric.tool.ncc.NccOptions;

import java.awt.geom.Point2D;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static java.util.Objects.requireNonNull;

/** One transistor per column. Metal-1 drops connect to orthogonal Metal-2 channels. All dimensions in lambda. */
final class LayoutIO {
    private static final Path LIB = Path.of("layout.jelib");
    private static final Path GDS_FILE = Path.of("layout.gds");
    private final Technology tech = requireNonNull(Technology.findTechnology("mocmos"));
    private final EditingPreferences prefs = EditingPreferences.getInstance();
    private final Map<String, Track> routing = new TreeMap<>();
    private Cell cell;

    private record Track(int y, SortedMap<Integer, PortInst> vias) {}

    private NodeInst node(String type, int x, int y, int dx, int dy) {
        var prototype = requireNonNull(tech.findNodeProto(type));
        return requireNonNull(NodeInst.makeInstance(prototype, prefs, new Point2D.Double(x,y),
                prototype.getDefWidth(prefs) + dx, prototype.getDefHeight(prefs) + dy, cell));
    }

    private PortInst pin(String type, int x, int y) {
        return node(type,x,y,0,0).getOnlyPortInst();
    }

    private void arc(String type, PortInst from, PortInst to) {
        requireNonNull(ArcInst.makeInstance(tech.findArcProto(type),prefs,from,to));
    }

    private void connect(String net, int x, PortInst terminal) {
        Track track = routing.computeIfAbsent(net, name -> new Track(-10 * (routing.size()+1), new TreeMap<>()));
        if (terminal.getCenter().getX() != x) {
            var bend = pin("Metal-1-Pin", x, (int) terminal.getCenter().getY());
            arc("Metal-1",terminal,bend);
            terminal = bend;
        }
        var via = pin("Metal-1-Metal-2-Con",x,track.y);
        arc("Metal-1",terminal,via);
        if (track.vias.put(x,via) != null) throw new IllegalStateException("Metal drop overlap");
    }

    private void column(SchematicIO.Mos m, int x) {
        if (m.length() != 2 || m.width() < 3 || m.width() > 10)
            throw new IllegalArgumentException("MoCMOS column requires L=2 and W=3..10");
        String polarity = m.p() ? "P" : "N";
        String well = m.p() ? "N" : "P";
        node(well + "-Well-Node",x-5,26,26,26);
        var mos = node(polarity+"-Transistor",x,24,m.width()-3,0);
        var gate = pin("Metal-1-Polysilicon-1-Con",x-16,24);
        arc("Polysilicon-1",gate,mos.findPortInst("poly-left"));
        var active = "Metal-1-" + polarity + "-Active-Con";
        int extra = Math.max(0,m.width()-5);
        var source = node(active,x,30,extra,0).getOnlyPortInst();
        var drain = node(active,x,18,extra,0).getOnlyPortInst();
        arc(polarity+"-Active",mos.findPortInst("diff-top"),source);
        arc(polarity+"-Active",mos.findPortInst("diff-bottom"),drain);
        var tap = node("Metal-1-"+well+"-Well-Con",x-13,34,2,2).getOnlyPortInst();
        connect(m.gate(),x-16,gate);
        connect(m.source(),x+15,source);
        connect(m.drain(),x,drain);
        connect(m.p() ? "VDD" : "GND",x-30,tap);
    }

    private static void writeGds(Cell cell, Path path) throws IOException {
        var options = new GDS.GDSPreferences(true,cell);
        options.writeExportPins = false;
        var result = options.doOutput(cell, VarContext.globalContext,path.toString());
        if (result == null || result.getNumErrors() != 0 || result.getNumWarnings() != 0 || !Files.isRegularFile(path))
            throw new IOException("GDSII output did not complete cleanly");
    }

    void create() throws IOException {
        var net = SchematicIO.parse(Path.of("extracted.tsv"));
        if (net.devices().size() > 128 || tech.getScale() != 200.0) throw new IOException("Unsupported MoCMOS scale or size");
        var lib = Library.newInst("layout",LIB.toAbsolutePath().toUri().toURL());
        cell = requireNonNull(Cell.makeInstance(prefs,lib,net.name()+"{lay}"));
        cell.setTechnology(tech);
        int column = 0;
        for (var m : net.devices()) column(m,64*column++);
        for (var entry : routing.entrySet()) {
            PortInst previous = null;
            for (var via : entry.getValue().vias.values()) {
                if (previous != null) arc("Metal-2",previous,via);
                previous = via;
            }
            var io = net.ports().get(entry.getKey());
            if (io != null) requireNonNull(Export.newInst(cell,previous,entry.getKey(),prefs,io));
        }
        if (cell.getNumPorts() != net.ports().size()) throw new IOException("Missing layout exports");
        cell.lowLevelSetCreationDate(new Date(0));
        cell.lowLevelSetRevisionDate(new Date(0));
        if (Output.saveJelib(null,lib)) throw new IOException("Layout write failed");
        JelibGuard.layout(LIB);
        writeGds(cell,GDS_FILE);
        GdsGuard.parse(Files.readAllBytes(GDS_FILE));
    }

    private Cell open(Path path, String name) throws IOException {
        var lib = LibraryFiles.readLibrary(prefs,path.toAbsolutePath().toUri().toURL(),name,FileType.JELIB,true);
        if (name.equals("design")) return HierarchyIO.top(lib);
        if (lib == null || lib.getNumCells() != 1) throw new IOException("Expected one " + name + " cell");
        return lib.getCells().next();
    }

    private static void drc(Cell layout) throws IOException {
        // The batch interface throws from getCurrentCell when Quick creates its final timestamp job.
        // Provide the real current cell and let Electric store timestamps synchronously in memory.
        var previous = Job.getUserInterface();
        Job.setUserInterface(new Main.UserInterfaceDummy() {
            @Override public EDatabase getDatabase() { return previous.getDatabase(); }
            @Override public Cell getCurrentCell() { return layout; }
            @Override public Cell needCurrentCell() { return layout; }
        });
        try {
            var options = new DRC.DRCPreferences(true);
            options.storeDatesInMemory = true;
            if (DRC.getRules(layout.getTechnology()) == null) throw new IOException("Missing layout rules");
            var log = Quick.checkDesignRules(options,layout,null,null);
            var lines = new ArrayList<String>();
            lines.add("layout-drc\t" + log.getNumErrors() + "\t" + log.getNumWarnings());
            log.getLogs().forEachRemaining(item -> lines.add(item.getMessage().replaceAll("[\\r\\n\\t]", " ")));
            Files.write(Path.of("layout-drc.tsv"),lines);
        } finally {
            Job.setUserInterface(previous);
        }
    }

    private static void ncc(Cell schematic, Cell layout) throws IOException {
        var options = new NccOptions();
        options.checkSizes = true;
        options.operation = NccOptions.FLAT_TOP_CELL;
        options.absoluteSizeTolerance = 0;
        options.relativeSizeTolerance = 0;
        var comparison = Ncc.compare(schematic,null,layout,null,options);
        if (!comparison.iterator().hasNext()) throw new IOException("No NCC result");
        var root = comparison.getResultFromRootCells();
        if (root.userAbort()) throw new IOException("NCC aborted");
        Files.writeString(Path.of("ncc.tsv"),"ncc\t" + comparison.match() + "\t" + root.exportMatch() + "\t" +
                root.topologyMatch() + "\t" + root.sizeMatch() + "\n");
    }

    void check() throws IOException {
        JelibGuard.validate(Worker.LIBRARY);
        JelibGuard.layout(LIB);
        var expected = GdsGuard.parse(Files.readAllBytes(GDS_FILE));
        cell = open(LIB,"layout");
        if (cell.getTechnology() != tech || tech.getScale() != 200.0 || cell.getNumNodes() < 2)
            throw new IOException("Unexpected physical technology");
        drc(cell);
        ncc(open(Worker.LIBRARY,"design"),cell);

        // Independent export of the reopened native layout and a second export after GDS import.
        Path regenerated = Path.of("native.gds");
        writeGds(cell,regenerated);
        var nativeShapes = GdsGuard.parse(Files.readAllBytes(regenerated));
        var input = new com.sun.electric.tool.io.input.GDS.GDSPreferences(true);
        input.mergeBoxes = false;
        input.simplifyCells = false;
        var url = GDS_FILE.toAbsolutePath().toUri().toURL();
        var lib = input.doInput(url, Library.newInst("roundtrip",url),tech,prefs,new HashMap<>(),new HashMap<>(),null);
        if (lib == null || lib.getNumCells() != 1) throw new IOException("GDSII cell not recovered");
        var recovered = lib.getCells().next();
        var file = Path.of("roundtrip.gds");
        writeGds(recovered,file);
        var output = GdsGuard.parse(Files.readAllBytes(file));
        Files.writeString(Path.of("gds.tsv"),"gds\t" + expected.size() + "\t" + nativeShapes.size() + "\t" +
                output.size() + "\t" + expected.equals(nativeShapes) + "\t" + expected.equals(output) + "\n");
    }
}
