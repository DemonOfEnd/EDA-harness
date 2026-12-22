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

    private fun geometryHash(shapes: List<GdsGuard.Rect>) =
        sha256(shapes.joinToString("\n") { "${it.layer()} ${it.x0()} ${it.y0()} ${it.x1()} ${it.y1()}" })

    private fun summary(top: String, native: Artifact, gds: Artifact): LayoutIR {
        val shapes = try { GdsGuard.parse(cas.bytes(gds.blob,4 * 1024 * 1024)) }
        catch (e: IOException) { fail(Code.INVALID_INPUT,"Unsupported GDSII. ${e.message?.take(160)}") }
        val bounds = listOf(shapes.minOf { it.x0() },shapes.minOf { it.y0() },shapes.maxOf { it.x1() },shapes.maxOf { it.y1() })
        return LayoutIR(top, native.blob.hash,gds.blob.hash,geometryHash(shapes),shapes.size,shapes.groupingBy { it.layer() }.eachCount(),bounds)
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
        return checkReports(ir, out)
    }

    internal fun checkReports(ir: LayoutIR, out: FilesPort): List<Check> {
        fun geometry(name: String): Pair<Int, Boolean> {
            val shapes = try { GdsGuard.parse(out.read(name, 4 * 1024 * 1024)) }
            catch (e: IOException) { fail(Code.ENGINE_ERROR, "Malformed Electric output $name") }
            return shapes.size to (shapes.size == ir.rectangles && geometryHash(shapes) == ir.geometryHash)
        }
        val log = out.text("electric-layout-check.log").lines()
        val drcLines = out.text("layout-drc.tsv").removeSuffix("\n").lines()
        val drc = drcLines.first().split('\t')
        ensure(drc.size == 3 && drc.first() == "layout-drc" &&
            drc.drop(1).all { it.matches(Regex("0|[1-9][0-9]{0,8}")) } &&
            drcLines.drop(1).none { it.isBlank() || '\t' in it }, Code.ENGINE_ERROR) { "Malformed layout DRC report" }
        val clean = drc.drop(1).all { it == "0" }
        ensure(log.count { it == "Checking cell 'layout:${ir.top}{lay}'" } == 1 &&
            (!clean || (drcLines.size == 1 && log.count { it == "\tNo errors/warnings found" } == 1)),
            Code.ENGINE_ERROR) { "Layout DRC and Electric log disagree" }

        val ncc = out.text("ncc.tsv").removeSuffix("\n").split('\t')
        ensure(ncc.size == 5 && ncc.first() == "ncc" && ncc.drop(1).all { it == "true" || it == "false" },
            Code.ENGINE_ERROR) { "Malformed NCC report" }
        val matched = ncc.drop(1).all { it == "true" }
        val summaries = log.filter { it.startsWith("Summary for all cells:") }
        val success = "Summary for all cells: exports match, topologies match, sizes match"
        ensure(log.count { it == "Flat NCC top cells: cell 'design:${ir.top}{sch}'  cell 'layout:${ir.top}{lay}'" } == 1 &&
            summaries.size == 1 && matched == (summaries.single() == success),
            Code.ENGINE_ERROR) { "NCC verdict and Electric log disagree" }

        val (nativeCount, nativeMatch) = geometry("native.gds")
        val (importCount, importMatch) = geometry("roundtrip.gds")
        val expected = "gds\t${ir.rectangles}\t$nativeCount\t$importCount\t$nativeMatch\t$importMatch\n"
        ensure(out.text("gds.tsv") == expected && log.count { it == "native.gds written" } == 1 &&
            log.count { it == "roundtrip.gds written" } == 1, Code.ENGINE_ERROR) {
            "GDSII report differs from independently reread geometry"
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
        return listOf(
            check("layout-drc",clean,"Layout DRC errors=${drc[1]}, warnings=${drc[2]}",
                listOf("layout-drc.tsv"),mapOf("gdsBoundingBox" to Quantity(ir.footprintUm2(),"um^2"))),
            check("ncc",matched,"Exports match=${ncc[2]}, topology=${ncc[3]}, sizes=${ncc[4]}",listOf("ncc.tsv")),
            check("gds-roundtrip",nativeMatch && importMatch,
                "${ir.rectangles} rectangles. Native match=$nativeMatch, reimport match=$importMatch",
                listOf("gds.tsv","native.gds","roundtrip.gds"))
        )
    }

    companion object {
        val required = listOf("layout-drc","ncc","gds-roundtrip")
    }
}
