package eh.bench;

import eh.kernel.Canonical;
import eh.kernel.Edge;
import eh.kernel.Vertex;
import kotlinx.serialization.json.JsonObject;
import org.openjdk.jmh.annotations.*;

import java.util.Map;
import java.util.concurrent.TimeUnit;

@State(Scope.Thread)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@BenchmarkMode(Mode.AverageTime)
public class KernelBenchmark {
    private final Edge edge = new Edge("net/A", "signal", "device/MN0");
    private final Vertex vertex = new Vertex("device/MN0", "instance", "nMOS", new JsonObject(Map.of()));
    private final JsonObject data = (JsonObject) Canonical.INSTANCE.getCodec().parseToJsonElement(
            "{\"technology\":\"educational-mocmos\",\"inputs\":[0,1,2,3],\"gates\":11,\"load\":10.0}");

    @Benchmark public String canonicalJson() { return Canonical.INSTANCE.render(data,0); }
    @Benchmark public String edgeEncoding() {
        return Canonical.INSTANCE.getCodec().encodeToString(Edge.Companion.serializer(), edge);
    }
    @Benchmark public String vertexHash() {
        return eh.kernel.CanonicalKt.sha256(Canonical.INSTANCE.render(
                Canonical.INSTANCE.getCodec().encodeToJsonElement(Vertex.Companion.serializer(),vertex),0));
    }
}
