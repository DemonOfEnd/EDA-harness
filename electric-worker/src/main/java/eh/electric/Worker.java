package eh.electric;

import com.sun.electric.database.EditingPreferences;
import com.sun.electric.database.hierarchy.Library;
import com.sun.electric.database.text.Version;
import com.sun.electric.tool.StandAlone;
import com.sun.electric.tool.io.FileType;
import com.sun.electric.tool.io.input.LibraryFiles;
import com.sun.electric.tool.io.output.Output;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/** Single invocation, single database, fixed filenames inside the worker directory. */
public final class Worker {
    static final Path LIBRARY = Path.of("design.jelib");

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("One operation required");
        Locale.setDefault(Locale.ROOT);
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        StandAlone.initPrefs(Map.of());
        StandAlone.startElectric(new String[]{"artwork", "schematic", "mocmos"}, Map.of());
        try {
            var url = LIBRARY.toAbsolutePath().toUri().toURL();
            switch (args[0]) {
                case "version" -> { /* The version file is also the completion marker. */ }
                case "layout" -> new LayoutIO().create();
                case "layout-check" -> new LayoutIO().check();
                case "create", "hierarchy" -> {
                    var lib = Library.newInst("design", url);
                    if (args[0].equals("hierarchy")) HierarchyIO.create(lib,Path.of("plan.tsv"));
                    else new SchematicIO().create(lib, Path.of("circuit.tsv"));
                    if (Output.saveJelib(null, lib) || !Files.isRegularFile(LIBRARY))
                        throw new IOException("JELIB save failed");
                }
                case "read" -> {
                    JelibGuard.validate(LIBRARY);
                    var lib = LibraryFiles.readLibrary(EditingPreferences.getInstance(), url, "design", FileType.JELIB, true);
                    var cell = HierarchyIO.top(lib);
                    if (lib.getNumCells() == 1) SchematicIO.extract(cell, Path.of("extracted.tsv"));
                    else HierarchyIO.extract(lib,cell);
                    SchematicIO.check(cell);
                    SchematicIO.spice(cell);
                }
                default -> throw new IllegalArgumentException("Unknown operation");
            }
        } finally {
            StandAlone.closeElectric();
        }
        Files.writeString(Path.of("completed.tsv"), args[0] + "\t" + Version.getVersion() + "\n");
    }
}
