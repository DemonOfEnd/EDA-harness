package eh.vlsi

import eh.electric.GdsGuard
import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.IOException

@Serializable
data class LayoutIR(
    val top: String, val nativeHash: String, val gdsHash: String, val geometryHash: String,
    val rectangles: Int, val layers: Map<Int,Int>, val boundingBoxNm: List<Int>,
    val placement: String = "mocmos-columns-v1", val schema: Int = SCHEMA
) {
    init {
        signal(top)
        listOf(nativeHash,gdsHash,geometryHash).forEach(::validHash)
        ensure(schema == SCHEMA && rectangles in 1..32768 && layers.values.all { it > 0 } && layers.values.sum() == rectangles &&
            boundingBoxNm.size == 4 && boundingBoxNm[2] > boundingBoxNm[0] && boundingBoxNm[3] > boundingBoxNm[1]) {
            "Invalid layout summary"
        }
    }

    fun footprintUm2() = (boundingBoxNm[2] - boundingBoxNm[0]).toDouble() * (boundingBoxNm[3] - boundingBoxNm[1]) / 1e6
}

internal class Physical(private val repo: Repository, private val electric: Electric, private val token: Cancellation) {
    private val cas = repo.cas

    private fun summary(top: String, native: Artifact, gds: Artifact): LayoutIR {
        val shapes = try { GdsGuard.parse(cas.bytes(gds.blob,4 * 1024 * 1024)) }
        catch (e: IOException) { fail(Code.INVALID_INPUT,"Unsupported GDSII. ${e.message?.take(160)}") }
        val geometry = shapes.joinToString("\n") { "${it.layer()} ${it.x0()} ${it.y0()} ${it.x1()} ${it.y1()}" }
        val bounds = listOf(shapes.minOf { it.x0() },shapes.minOf { it.y0() },shapes.maxOf { it.x1() },shapes.maxOf { it.y1() })
        return LayoutIR(top, native.blob.hash,gds.blob.hash,sha256(geometry),shapes.size,shapes.groupingBy { it.layer() }.eachCount(),bounds)
    }

    fun build(actual: Circuit, files: MutableList<Artifact>, transforms: MutableList<Transformation>, imported: ByteArray?) {
        ensure(actual.devices.size <= 128 && actual.devices.all { it.width in 3..10 && it.length == 2 }, Code.UNSUPPORTED) {
            "This layout generator supports at most 128 devices, W=3..10 and L=2 lambda"
        }
        val inputs = files.filter { it.name == "extracted.tsv" }
        val port = FilesPort(cas,token,inputs)
        electric.execute("layout",buildJsonObject {},port)
        val native = port.file("layout.jelib")
        val gds = if (imported == null) port.file("layout.gds")
            else Artifact("layout.gds",cas.put(imported),"application/vnd.gdsii","layout",true)
        val ir = summary(actual.name,native,gds)
        files += listOf(native,gds,Artifact("layout.json",cas.json(ir),"application/json","layout"))
        transforms += Transformation(listOf("extracted.tsv","technology.json"),native.name,"mocmos-columns","1",
            Fidelity.SYNTHESIS,listOf("MoCMOS 200 nm lambda", "L=2, W=3..10"),listOf("schematic geometry is replaced by physical placement"))
        if (imported == null) transforms += Transformation(listOf(native.name),gds.name,"electric-gds","9.08",
            Fidelity.PROJECTION,listOf("single physical cell"),listOf("logical connectivity", "export labels", "device identity"))
        transforms += Transformation(listOf(native.name,gds.name),"layout.json","rectangle-index","1",
            Fidelity.PROJECTION,listOf("flat GDSII with known layers"),listOf("per-polygon coordinates retained in GDSII"))
    }

    fun verify(candidate: Revision, top: String): List<Check> {
        val inputs = listOf("design.jelib","layout.jelib","layout.gds").map(candidate::artifact)
        val ir = summary(top,inputs[1],inputs[2])
        ensure(Canonical.hash(ir) == candidate.artifact("layout.json").blob.hash, Code.INTEGRITY) { "Layout metadata differs" }
        val out = FilesPort(cas,token,inputs)
        electric.execute("layout-check",buildJsonObject {},out)
        fun fields(name: String, tag: String, size: Int) = out.text(name).lineSequence().first().split('\t').also {
            ensure(it.size == size && it.first() == tag, Code.ENGINE_ERROR) { "Missing $tag report" }
        }
        fun check(name: String, passed: Boolean, summary: String, artifacts: List<String>, metrics: Map<String,Quantity> = emptyMap()) =
            Check(name, if (passed) Outcome.PASS else Outcome.FAIL, "electric","9.08", buildJsonObject {
                put("jar",ELECTRIC_SHA)
                put("technology","mocmos")
                put("lambdaNm",200)
                put("ncc","flat top, exports, topology and exact W/L, three-terminal MOS")
                put("gds","single-structure rectangle multiset in 1 nm DBU, no labels")
            }, if (passed) emptyList() else listOf(Diagnostic("LAYOUT_MISMATCH",summary,Severity.ERROR)),
                (artifacts + "electric-layout-check.log").map(out::file),metrics,summary)
        val drc = fields("layout-drc.tsv","layout-drc",3)
        val ncc = fields("ncc.tsv","ncc",5)
        val gds = fields("gds.tsv","gds",6)
        ensure((drc.drop(1)+gds.subList(1,4)).all { (it.toIntOrNull() ?: -1) >= 0 } &&
            (ncc.drop(1)+gds.drop(4)).all { it in setOf("true","false") }, Code.ENGINE_ERROR) { "Malformed physical reports" }
        return listOf(
            check("layout-drc",drc.drop(1).all { it == "0" },"Layout DRC errors=${drc[1]}, warnings=${drc[2]}",
                listOf("layout-drc.tsv"),mapOf("gdsBoundingBox" to Quantity(ir.footprintUm2(),"um^2"))),
            check("ncc",ncc.drop(1).all { it == "true" },"Exports match=${ncc[2]}, topology=${ncc[3]}, sizes=${ncc[4]}",listOf("ncc.tsv")),
            check("gds-roundtrip",gds.drop(4).all { it == "true" } && gds.subList(1,4).all { it.toInt() == ir.rectangles },
                "${ir.rectangles} rectangles. Native match=${gds[4]}, reimport match=${gds[5]}",
                listOf("gds.tsv","native.gds","roundtrip.gds"))
        )
    }

    companion object {
        val required = listOf("layout-drc","ncc","gds-roundtrip")
    }
}
