package eh.electric;

import com.sun.electric.database.EditingPreferences;
import com.sun.electric.database.hierarchy.Cell;
import com.sun.electric.database.hierarchy.Library;
import com.sun.electric.database.network.Network;
import com.sun.electric.database.prototype.PortCharacteristic;
import com.sun.electric.database.topology.NodeInst;
import com.sun.electric.technology.technologies.Generic;
import com.sun.electric.technology.technologies.Schematics;
import com.sun.electric.util.math.Orientation;

import java.awt.geom.Point2D;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static eh.electric.SchematicIO.id;
import static java.util.Objects.requireNonNull;

/** One instance layer over named scalar MOS schematics. Extraction uses Electric's reopened ports and networks. */
final class HierarchyIO {
    record Instance(String name, String prototype, SortedMap<String,String> pins) {
        String resolve(String net) {
            return pins.containsKey(net) ? pins.get(net) : id(name + "_" + net);
        }
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("Invalid hierarchical schematic");
    }

    static Cell top(Library lib) throws IOException {
        require(lib != null && lib.getNumCells() > 0 && lib.getNumCells() <= 17);
        if (lib.getNumCells() == 1) return lib.getCells().next();
        var children = new HashSet<Cell>();
        var cells = new HashSet<Cell>();
        for (var all = lib.getCells(); all.hasNext();) {
            var c = all.next();
            cells.add(c);
            for (var nodes = c.getNodes(); nodes.hasNext();) {
                var node = nodes.next();
                if (node.isCellInstance()) children.add((Cell)node.getProto());
            }
        }
        require(cells.containsAll(children));
        cells.removeAll(children);
        require(cells.size() == 1);
        return cells.iterator().next();
    }

    static void create(Library library, Path plan) throws IOException {
        var lines = Files.readAllLines(plan);
        require(lines.size() >= 5 && lines.size() <= 8192);
        var first = lines.get(0).split("\t",-1);
        require(first.length == 2 && first[0].equals("root"));
        var name = id(first[1]);
        var ports = new TreeMap<String,PortCharacteristic>();
        var instances = new TreeMap<String,Instance>();
        var prototypes = new TreeMap<String,Cell>();
        for (int i=1; i<lines.size(); i++) {
            var row = lines.get(i).split("\t",-1);
            switch (row[0]) {
                case "export" -> {
                    require(row.length == 3 && ports.put(id(row[1]),PortCharacteristic.valueOf(row[2])) == null);
                }
                case "inst" -> {
                    require(row.length == 3 && instances.put(id(row[1]),
                            new Instance(row[1],id(row[2]),new TreeMap<>())) == null);
                }
                case "bind" -> {
                    require(row.length == 4 && instances.containsKey(row[1]));
                    require(instances.get(row[1]).pins.put(id(row[2]),id(row[3])) == null);
                }
                case "cell" -> {
                    int begin = i;
                    while (i<lines.size() && !lines.get(i).equals("end")) i++;
                    require(i < lines.size());
                    var net = SchematicIO.parse(lines.subList(begin,i));
                    require(!net.name().equalsIgnoreCase(name) && !prototypes.containsKey(net.name()));
                    prototypes.put(net.name(),new SchematicIO().create(library,net,true));
                }
                default -> throw new IOException("Unknown hierarchy instruction");
            }
        }
        require(instances.size() > 0 && instances.size() <= 64 && prototypes.size() <= 16);
        require(prototypes.keySet().equals(new HashSet<>(instances.values().stream().map(Instance::prototype).toList())));
        var ep = EditingPreferences.getInstance();
        var root = requireNonNull(Cell.makeInstance(ep,library,name+"{sch}"));
        root.setTechnology(Schematics.tech());
        var router = new SchematicIO();
        router.top(root,ports);
        int x = 160, trackY = -80;
        for (var inst : instances.values()) {
            var child = prototypes.get(inst.prototype);
            var node = requireNonNull(NodeInst.makeInstance(child,ep,new Point2D.Double(x,0),
                    child.getDefWidth(ep),child.getDefHeight(ep),root,Orientation.IDENT,inst.name));
            require(child.getNumPorts() == inst.pins.size());
            // Generated leaves have their exports on the left. Route each to a separate vertical channel.
            int offset = 8;
            trackY = Math.min(trackY,(int)Math.floor(node.getBounds().getMinY())-16);
            for (var assignment : inst.pins.entrySet()) {
                var pin = requireNonNull(node.findPortInst(assignment.getKey()));
                var p = pin.getCenter();
                var elbow = router.pin(p.getX()-offset,p.getY());
                router.wire(pin,elbow);
                router.connect(assignment.getValue(),elbow);
                offset += 4;
            }
            x += (int)Math.ceil(child.getDefWidth(ep))+160;
        }
        router.route(trackY);
        root.lowLevelSetCreationDate(new Date(0));
        root.lowLevelSetRevisionDate(new Date(0));
    }

    static void extract(Library library, Cell top) throws IOException {
        require(top.isSchematic() && top.getTechnology() == Schematics.tech());
        var nl = requireNonNull(top.getNetlist());
        var instances = new TreeMap<String,Instance>();
        var children = new TreeMap<String,Cell>();
        var topNets = new HashSet<Network>();
        var usedNets = new HashSet<Network>();
        var records = new ArrayList<String>();
        var flat = new ArrayList<String>();
        records.add("root\t"+id(top.getName()));
        var exports = new TreeMap<String,String>();
        for (var it=top.getExports(); it.hasNext();) {
            var port = it.next();
            var net = requireNonNull(nl.getNetwork(port,0));
            require(topNets.add(net) && net.getName().equals(port.getName()));
            exports.put(id(port.getName()),port.getCharacteristic().name());
        }
        exports.forEach((key,type) -> {
            records.add("export\t"+key+"\t"+type);
            flat.add("port\t"+key+"\t"+type);
        });
        for (var it=top.getNodes(); it.hasNext();) {
            var node = it.next();
            if (Generic.isCellCenter(node) || node.getProto() == Schematics.tech().wirePinNode) continue;
            require(node.isCellInstance());
            var child = (Cell)node.getProto();
            require(child.getLibrary() == library && child != top);
            String proto = id(child.getName());
            children.put(proto,child);
            var inst = new Instance(id(node.getName()),proto,new TreeMap<>());
            for (var ports=node.getPortInsts(); ports.hasNext();) {
                var pin = ports.next();
                var net = requireNonNull(nl.getNetwork(pin));
                usedNets.add(net);
                require(inst.pins.put(id(pin.getPortProto().getName()),id(net.getName())) == null);
            }
            require(inst.pins.size() == child.getNumPorts() && instances.put(inst.name,inst) == null);
        }
        require(usedNets.containsAll(topNets) && usedNets.size() == nl.getNumNetworks());
        require(!instances.isEmpty() && instances.size() <= 64 && children.size()+1 == library.getNumCells());
        var leafNets = new TreeMap<String,SchematicIO.Net>();
        for (var inst : instances.values()) {
            records.add("inst\t"+inst.name+"\t"+inst.prototype);
            inst.pins.forEach((pin,net) -> records.add("bind\t"+inst.name+"\t"+pin+"\t"+net));
        }
        for (var entry : children.entrySet()) {
            var rows = SchematicIO.records(entry.getValue());
            leafNets.put(entry.getKey(),SchematicIO.parse(rows));
            records.addAll(rows);
            records.add("end");
        }
        var expandedNets = new HashSet<String>();
        var devices = new HashSet<String>();
        for (var inst : instances.values()) {
            var leaf = leafNets.get(inst.prototype);
            require(inst.pins.keySet().equals(leaf.ports().keySet()));
            for (var m : leaf.devices()) {
                String device = id(inst.name+"_"+m.id());
                String g = inst.resolve(m.gate()), s = inst.resolve(m.source()), d = inst.resolve(m.drain());
                require(devices.add(device) && devices.size() <= 512);
                Collections.addAll(expandedNets,g,s,d);
                flat.add(String.join("\t","mos",device,m.p() ? "P" : "N",g,s,d,
                        ""+m.width(),""+m.length()));
            }
        }
        Collections.sort(flat);
        flat.add(0,"cell\t"+id(top.getName()));
        Files.writeString(Path.of("hierarchy.tsv"),String.join("\n",records)+"\n");
        Files.writeString(Path.of("extracted.tsv"),String.join("\n",flat)+"\n");
        SchematicIO.statistics(top,expandedNets.size(),devices.size());
    }
}
