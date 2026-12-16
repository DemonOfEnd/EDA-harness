package eh.electric;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;

class WorkerTest {
    @TempDir Path temp;

    private void run(String operation) throws Exception {
        Path root = Path.of(System.getProperty("harness.root"));
        Path jar = root.resolve("vendor/electric/electric-9.08.1.jar");
        String classpath = Path.of(Worker.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + java.io.File.pathSeparator + jar;
        Path log = temp.resolve(operation + ".log");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.awt.headless=true", "-Duser.home=" + temp, "-Xmx384m", "-cp", classpath,
                "eh.electric.Worker", operation);
        builder.environment().clear();
        var process = builder.directory(temp.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> {
                try { return Files.readString(log); } catch (IOException e) { return e.toString(); }
            });
        } finally { process.destroyForcibly(); }
        assertEquals(operation + "\t9.08\n", Files.readString(temp.resolve("completed.tsv")));
    }

    @Test void nativeRoundTrip() throws Exception {
        String circuit = """
                cell\tinv
                mos\tMN0\tN\tA\tGND\tY\t3\t2
                mos\tMP0\tP\tA\tVDD\tY\t6\t2
                port\tA\tIN
                port\tGND\tGND
                port\tVDD\tPWR
                port\tY\tOUT
                """;
        Files.writeString(temp.resolve("circuit.tsv"), circuit);
        run("create");
        var original = Files.readString(temp.resolve("design.jelib"));
        assertTrue(original.contains("NTransistor|MP0|"));
        Files.delete(temp.resolve("circuit.tsv"));
        run("read");
        assertEquals(circuit, Files.readString(temp.resolve("extracted.tsv")).replace("\r\n", "\n"));
        assertEquals("schematic-drc\t0\t0", Files.readString(temp.resolve("drc.tsv")).strip());
        String devices = Files.readAllLines(temp.resolve("design.spi")).stream()
                .filter(s -> s.startsWith("M")).collect(Collectors.joining("\n"));
        assertEquals("MMN0 Y A gnd gnd N L=2 W=3\nMMP0 Y A vdd vdd P L=2 W=6", devices);
        Files.writeString(temp.resolve("circuit.tsv"), circuit);
        run("create");
        assertEquals(original, Files.readString(temp.resolve("design.jelib")));
    }

    @Test void rejectsExternalReferencesAndExecutableAttributesBeforeLoad() throws Exception {
        Path path = temp.resolve("design.jelib");
        for (String line : new String[]{"Lexternal|/tmp/other.jelib", "NTransistor|unsafe|ATTR_width()Jexpression",
                "Iother:cell;1{sch}|foo", "Tschematic|unknown()Ssetting", "X\nX"}) {
            Files.writeString(path, "Hdesign|9.08\nVschematic|sch\nCinv;1{sch}||schematic|0|0|\n" + line + "\nX\n");
            assertThrows(IOException.class, () -> JelibGuard.validate(path));
        }
    }
}
