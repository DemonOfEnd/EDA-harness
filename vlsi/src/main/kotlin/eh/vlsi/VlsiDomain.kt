package eh.vlsi

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*
import java.nio.file.Path

object VlsiPolicies : PolicySource {
    override fun forRevision(revision: Revision, mode: Mode): Policy {
        val base = applicable(revision.domain,mode,revision.artifacts.any { it.representation == "layout" })
        return if (revision.artifacts.any { it.representation == "hierarchy" })
            base.copy(required=(base.required+"hierarchy").sorted()) else base
    }

    fun applicable(domain: String, mode: Mode, physical: Boolean): Policy {
        val standard = forDomain(domain,mode)
        return if (!physical) standard else standard.copy(required = (standard.required + Physical.required).distinct().sorted())
    }

    override fun forDomain(domain: String, mode: Mode): Policy {
        ensure(domain == "vlsi", Code.UNSUPPORTED) { "Unknown domain" }
        val checks = mutableSetOf("structure", "erc", "reopen", "schematic-drc", "truth")
        if (mode != Mode.QUICK) checks += listOf("simulation", "equivalence")
        if (mode == Mode.RESEARCH || mode == Mode.SIGN_OFF) checks += listOf("area", "transient", "pvt")
        if (mode == Mode.SIGN_OFF) checks += Physical.required + listOf("timing", "properties", "partition-equivalence")
        return Policy(mode, checks.sorted(), buildJsonObject {
            put("contract", "eh-cmos-1")
            put("allowUnknownLogic", false)
            put("requireNativeRead", true)
            put("manufacturingCertification", false)
        })
    }
}

class VlsiDomain(
    private val repo: Repository,
    private val runner: ProcessRunner,
    jar: Path,
    private val token: Cancellation
) : Verifier {
    private val cas = repo.cas
    val electric = Electric(jar, repo.workspace, runner, token)
    private val digital = Digital(repo, runner, token)
    private val analog = Analog(repo, runner, token)
    private val formal = Formal(repo, runner, token)
    private val physical = Physical(repo, electric, token)
    private val timing = Timing(repo,runner,token)

    private inline fun <reified T> data(name: String, value: T, ir: String, native: Boolean = false) =
        Artifact(name, cas.json(value), "application/json", ir, native)

    fun intent(rev: Revision): Intent = cas.decode(rev.artifact("intent.json").blob)
    fun circuit(rev: Revision): Circuit = Circuit.parse(cas.text(rev.artifact("extracted.tsv").blob))

    fun hierarchy(rev: Revision): Hierarchy? = rev.artifacts.singleOrNull { it.name == "hierarchy.tsv" }?.let {
        Hierarchy.parse(cas.text(it.blob))
    }

    private fun read(jelib: Artifact): FilesPort {
        val port = FilesPort(cas, token, listOf(jelib))
        electric.execute("read", buildJsonObject {}, port)
        return port
    }

    fun create(project: String, base: String?, intent: Intent, requested: Circuit = intent.build(),
               layout: Boolean = false, incrementalFrom: Revision? = null): Revision {
        token.check()
        ensure(requested.name == intent.name && requested.ports == intent.gate.interfacePorts()) { "Incorrect interface" }
        val plan = if (intent.hierarchical) {
            val preserved = incrementalFrom?.takeIf { this.intent(it).topology == intent.topology }?.let(::hierarchy)
            val h = (preserved ?: Hierarchy.from(intent)).withDimensions(requested)
            Artifact("plan.tsv",cas.put(h.tsv()),"text/tab-separated-values","hierarchy",true)
        } else null
        val input = Artifact("circuit.tsv", cas.put(requested.tsv()), "text/tab-separated-values", "circuit", plan == null)
        val port = FilesPort(cas, token, listOf(plan ?: input),setOf("design.jelib"))
        electric.execute(if (plan == null) "create" else "hierarchy", buildJsonObject {}, port)
        val native = port.file("design.jelib")
        return compose(project,base,intent,input,native,read(native),false,layout,null,incrementalFrom,plan)
    }

    fun importNative(project: String, base: String?, gate: CellFunction, bytes: ByteArray, layout: Boolean = false, gds: ByteArray? = null): Revision {
        val native = Artifact("design.jelib", cas.put(bytes), "application/vnd.electric.jelib", "schematic", true)
        val extracted = read(native)
        val actual = Circuit.parse(extracted.text("extracted.tsv"))
        val n = actual.devices.firstOrNull { it.type == Polarity.N } ?: fail(Code.INVALID_INPUT, "Missing nMOS")
        val p = actual.devices.firstOrNull { it.type == Polarity.P } ?: fail(Code.INVALID_INPUT, "Missing pMOS")
        val spec = Intent(actual.name,gate,n.width,p.width,n.length,
            hierarchical=extracted.written.any { it.name == "hierarchy.tsv" })
        val projection = Artifact("circuit.tsv", cas.put(actual.tsv()), "text/tab-separated-values", "circuit")
        return compose(project, base, spec, projection, native, extracted, true, layout || gds != null, gds, null)
    }

    private fun compose(project: String, base: String?, spec: Intent, source: Artifact, native: Artifact,
                        read: FilesPort, imported: Boolean, layout: Boolean, gds: ByteArray?, incrementalFrom: Revision?, plan: Artifact? = null): Revision {
        val actual = Circuit.parse(read.text("extracted.tsv"))
        val gate = spec.gate
        val table = Conduction.evaluate(actual, gate)
        val tech = TechnologyIR()
        val techFile = data("technology.json", tech, "technology", true)
        val techRef = Technology(tech.name, tech.version, techFile.blob.hash)
        val structure = read.written.singleOrNull { it.name == "hierarchy.tsv" }
        val hierarchy = structure?.let { Hierarchy.parse(cas.text(it.blob)) }
        ensure((hierarchy != null) == spec.hierarchical && (hierarchy == null || hierarchy.flatten() == actual),
            Code.INTEGRITY) { "Hierarchy and independent expansion disagree" }
        val strategy = if (actual == spec.build()) spec.topology.name else "EXPLICIT"
        val rtl = RtlIR.from(gate)
        val files = mutableListOf(
            source, native, read.file("extracted.tsv"), read.file("design.spi"), techFile,
            data("intent.json", spec, "intent", true),
            data("architecture.json", ArchitectureIR(spec.name, gate, gate.interfacePorts(), strategy, gate.truth()), "architecture"),
            data("constraints.json", ConstraintsIR(gate.outputs, gate.truth()), "constraint"),
            data("logic.json", table, "logic"),
            data("rtl.json",rtl,"rtl"),
            Artifact("reference.v",cas.put(rtl.verilog()),"text/x-verilog","rtl"),
            Artifact("switches.v", cas.put(Verilog.switches(actual, gate)), "text/x-verilog", "switch-model")
        )
        fun projection(input: List<String>, output: String, operation: String, loss: String) = Transformation(
            input, output, operation, "1", Fidelity.PROJECTION, listOf("scalar CMOS", "validated identifiers"), listOf(loss))
        val transforms = mutableListOf<Transformation>()
        if (gate is FunctionTable && !imported && strategy != "EXPLICIT") {
            val mapping = TableSynthesis.map(gate,spec.topology)
            files += data("mapping.json",mapping,"logic")
            transforms += Transformation(listOf("intent.json"),"mapping.json","cofactor-mapping","1",
                Fidelity.SYNTHESIS,listOf("total two-state function"),listOf("discarded alternative orders"))
            transforms += Transformation(listOf("mapping.json","intent.json",techFile.name),plan?.name ?: source.name,
                "complementary-cmos","1",Fidelity.SYNTHESIS,listOf("mapped inverter and two-input gates"),
                listOf("logical gates lowered to transistor channels"))
        }
        if (plan != null) {
            files += plan
            transforms += projection(listOf(plan.name),source.name,"elaborate","module boundaries and instance bindings")
        }
        if (imported) transforms += projection(listOf(native.name),source.name,"native-import","cell boundaries, schematic geometry")
        else transforms += Transformation(listOf(plan?.name ?: source.name),native.name,"electric-placement","9.08",
            Fidelity.SYNTHESIS,listOf("integral lambda"),listOf("graphical positions synthesized by the adapter"))
        if (structure != null) {
            files += structure
            transforms += projection(listOf(native.name),structure.name,"electric-hierarchy","drawing coordinates")
        }
        transforms += projection(listOf(native.name), "extracted.tsv", "electric-read", "cell boundaries, graphics and wire coordinates")
        transforms += projection(listOf(native.name, techFile.name), "design.spi", "electric-spice", "visual data and symbol geometry")
        transforms += projection(listOf("intent.json", "extracted.tsv"), "architecture.json", "architecture", "individual devices")
        transforms += projection(listOf("intent.json"), "constraints.json", "requirements", "sizing and topology")
        transforms += projection(listOf("architecture.json","constraints.json"), "rtl.json","case-lowering",
            "cell topology, supply rails and sizing")
        transforms += projection(listOf("rtl.json"),"reference.v","emit-verilog","scalar names mapped to ordered i and o buses")
        transforms += projection(listOf("extracted.tsv", "constraints.json"), "logic.json", "conduction", "timing and analog behavior")
        transforms += projection(listOf("extracted.tsv"), "switches.v", "switch-model", "dimensions and parasitics")
        if (layout) physical.build(actual,files,transforms,gds)
        val nextGraph = CircuitGraph.build(actual,spec,techRef,files,transforms,hierarchy)
        val change = incrementalFrom?.let { prior ->
            ensure(prior.project == project && prior.hash() == base && prior.domain == "vlsi",Code.CONFLICT) { "Graph parent changed" }
            val old = CircuitGraph.build(circuit(prior),intent(prior),prior.technology,prior.artifacts.filterNot { it.name == "graph.ehg" },prior.transforms,this.hierarchy(prior))
            val priorGraph = prior.artifact("graph.ehg")
            // Full snapshots from older schema versions must be refreshed before using a sparse difference.
            val compatible = prior.transforms.singleOrNull { it.output == priorGraph.name }?.version == "2"
            if (!compatible || (priorGraph.mediaType != PATCH_MEDIA && old.snapshotHash() != priorGraph.blob.hash)) null
            else GraphEdit.between(priorGraph.blob,old,nextGraph)
        }
        val graph = if (change == null) cas.graph(nextGraph) else cas.graphEdit(change)
        transforms += projection(files.map { it.name }.sorted(), graph.name,
            if (change == null) "semantic-index" else "semantic-index-delta","artifact byte content").copy(version="2")
        files += graph
        return Revision(project, base, "vlsi", techRef, files.sortedBy { it.name }, transforms)
    }

    override fun verify(candidate: Revision, policy: Policy): Evidence {
        token.check()
        val spec = intent(candidate)
        val gate = spec.gate
        val checks = mutableListOf<Check>()
        val native = candidate.artifact("design.jelib")
        fun evidence(): Evidence {
            val limits = runner.governor.limits
            val execution = buildJsonObject {
                put("processMillis", limits.processTimeoutMillis)
                put("taskSeconds", limits.taskSeconds)
                put("processes", limits.processes)
                put("cpus", limits.cpus)
                put("memoryMiB", limits.memoryMiB)
                put("diskMiB", limits.diskMiB)
                put("outputBytes", limits.outputBytes)
            }
            val recorded = checks.sortedBy { it.name }.map { check ->
                check.copy(configuration = JsonObject(check.configuration + ("execution" to execution)))
            }
            return Evidence(candidate.hash(), candidate.artifacts.associate { it.name to it.blob.hash }, candidate.technology,
                policy, policy.hash(), recorded)
        }
        val extracted = FilesPort(cas, token, listOf(native))
        try {
            electric.execute("read", buildJsonObject {}, extracted)
        } catch (e: HarnessFailure) {
            val version = if (e.code == Code.UNSUPPORTED) "unavailable" else "9.08"
            checks += incident("reopen", "electric", e, version).copy(
                configuration = buildJsonObject { put("expectedJar", ELECTRIC_SHA); put("operation","read") },
                artifacts = extracted.written.filter { it.name.endsWith(".log") })
            for (name in policy.required - "reopen") {
                checks += Check(name, Outcome.NOT_RUN, "harness", "1", buildJsonObject { put("blockedBy", "reopen") },
                    listOf(Diagnostic("NATIVE_INPUT","Independent native read did not complete",Severity.ERROR)))
            }
            return evidence()
        }
        val actual = Circuit.parse(extracted.text("extracted.tsv"))
        val reference = Circuit.parse(cas.text(candidate.artifact("circuit.tsv").blob))
        val table = Conduction.evaluate(actual, gate)
        val rules = Conduction.erc(actual, table)
        val stats = extracted.text("stats.tsv").trim().split('\t')
        fun local(name: String, ok: Boolean, summary: String, proof: Artifact, extra: List<Artifact> = emptyList(),
                  engine: String = "eh-cmos", version: String = "1", measurements: Map<String, Quantity> = emptyMap()) {
            checks += Check(name, if (ok) Outcome.PASS else Outcome.FAIL, engine, version,
                buildJsonObject { put("cell", spec.name); put("gate", gate.contractId); if (engine == "electric") put("jar", ELECTRIC_SHA) },
                if (ok) emptyList() else listOf(Diagnostic("VIOLATION", summary.take(4096), Severity.ERROR)), listOf(proof) + extra,
                measurements, summary.take(4096))
        }
        val hierarchy = hierarchy(candidate)
        val reopenedStructure = extracted.written.singleOrNull { it.name == "hierarchy.tsv" }
        if ("hierarchy" in policy.required) {
            val plan = candidate.artifacts.singleOrNull { it.name == "plan.tsv" }
            val valid = spec.hierarchical && hierarchy != null && reopenedStructure != null &&
                candidate.artifact("hierarchy.tsv").blob == reopenedStructure.blob &&
                (plan == null || plan.blob == reopenedStructure.blob) && hierarchy.flatten() == actual
            local("hierarchy",valid,if (valid) "Verified ${hierarchy!!.uses.size} instances, ${hierarchy.leaves.size} definitions and all local bindings"
                else "Reopened hierarchy, source plan or flattened connectivity differs",
                reopenedStructure ?: extracted.file("stats.tsv"),engine="electric",version="9.08")
        }
        val rtl = RtlIR.from(gate)
        val behavioral = candidate.artifacts.filter { it.name == "rtl.json" || it.name == "reference.v" }
        // Earlier immutable cells had only a switch model. New cells must preserve both RTL artifacts.
        val rtlValid = if (behavioral.isEmpty()) candidate.artifact("switches.v").representation == "rtl"
            else behavioral.size == 2 && candidate.artifact("rtl.json").blob.hash == Canonical.hash(rtl) &&
                candidate.artifact("reference.v").blob.hash == sha256(rtl.verilog())
        val strategy = if (actual == spec.build()) spec.topology.name else "EXPLICIT"
        val expectedArchitecture = ArchitectureIR(spec.name,gate,gate.interfacePorts(),strategy,gate.truth())
        val tech = TechnologyIR()
        val mapping = candidate.artifacts.singleOrNull { it.name == "mapping.json" }
        val synthesizedTable = gate is FunctionTable && strategy != "EXPLICIT" &&
            candidate.transforms.any { it.operation == "electric-placement" }
        val mappingValid = if (synthesizedTable)
            mapping != null && mapping.blob.hash == Canonical.hash(TableSynthesis.map(gate,spec.topology))
        else mapping == null
        val structure = mappingValid && rtlValid && candidate.artifact("architecture.json").blob.hash == Canonical.hash(expectedArchitecture) &&
            candidate.artifact("constraints.json").blob.hash == Canonical.hash(ConstraintsIR(gate.outputs,gate.truth())) &&
            candidate.technology == Technology(tech.name,tech.version,Canonical.hash(tech)) &&
            candidate.artifact("technology.json").blob.hash == candidate.technology.manifest &&
            (spec.hierarchical == (reopenedStructure != null)) &&
            (spec.hierarchical == ("hierarchy" in policy.required)) && stats.size == 6 && stats[0] == "stats" && stats[1].toIntOrNull() == actual.nets().size &&
            stats[4].toIntOrNull() == actual.ports.size && stats[5].toIntOrNull() == actual.devices.size &&
            actual.name == spec.name && actual.ports == gate.interfacePorts() &&
            candidate.artifact("switches.v").blob.hash == sha256(Verilog.switches(actual, gate)) &&
            candidate.artifact("logic.json").blob.hash == Canonical.hash(table)
        local("structure", structure, if (structure) "${actual.devices.size} MOS, ${actual.nets().size} nets, ${actual.ports.size} exports"
            else "Inconsistent device, port, net, technology or representation", extracted.file("stats.tsv"),behavioral + listOfNotNull(mapping))
        val matches = actual == reference && extracted.file("extracted.tsv").blob == candidate.artifact("extracted.tsv").blob &&
            extracted.file("design.spi").blob == candidate.artifact("design.spi").blob
        local("reopen", matches, if (matches) "Independent JVM recovered identical MOS terminals, dimensions and SPICE"
            else "Native and derived files disagree", extracted.file("extracted.tsv"), listOf(extracted.file("electric-read.log")), "electric", "9.08")
        val drc = extracted.text("drc.tsv").lines().first().split('\t')
        ensure(drc.size == 3 && drc[0] == "schematic-drc" && drc.drop(1).all { it.toIntOrNull() != null },
            Code.ENGINE_ERROR) { "Missing schematic DRC counters" }
        local("schematic-drc", drc[1] == "0" && drc[2] == "0", "Schematic DRC errors=${drc[1]}, warnings=${drc[2]}",
            extracted.file("drc.tsv"), engine = "electric", version = "9.08")
        local("erc", rules.isEmpty(), if (rules.isEmpty()) "No static rail conflicts, floating gates or dangling internal nets"
            else rules.take(12).joinToString(", "), data("erc.json", rules, "evidence"))
        val correct = table.matches(gate)
        local("truth", correct, if (correct) "All ${table.rows.size} input combinations match the independent oracle"
            else "Truth table mismatch or undriven output", data("truth.json", table, "evidence"))
        val area = actual.devices.sumOf { it.width.toLong() * it.length }.toDouble()
        local("area", area > 0, "Sum of MOS gate areas. Excludes routing and cell whitespace",
            extracted.file("extracted.tsv"), measurements = mapOf("gateArea" to Quantity(area, "lambda^2")))
        if (policy.required.any { it in Physical.required }) {
            checks += if (candidate.artifacts.none { it.name == "layout.jelib" }) {
                Physical.required.map { Check(it,Outcome.NOT_RUN,"electric","9.08",buildJsonObject {},
                    listOf(Diagnostic("NO_LAYOUT","Attach a verified layout before sign-off",Severity.ERROR))) }
            } else try {
                physical.verify(candidate,spec.name)
            } catch (e: HarnessFailure) { Physical.required.map { incident(it,"electric",e,"9.08") } }
        }
        val remaining = policy.required - checks.map { it.name }.toSet()
        for (name in remaining.sortedBy { it == "pvt" }) {
            token.check()
            val engine = when (name) {
                "simulation" -> "iverilog"
                "equivalence" -> "yosys"
                "transient", "pvt" -> "ngspice"
                "partition-equivalence" -> "eqy"
                "properties" -> "sby"
                "timing" -> "opensta"
                else -> "eh-cmos"
            }
            checks += try {
                when (name) {
                    "simulation" -> digital.simulate(actual, gate)
                    "equivalence" -> digital.formal(actual, gate)
                    "timing" -> timing.verify(actual,gate)
                    "properties", "partition-equivalence" -> formal.prove(actual, gate, name == "properties")
                    "transient", "pvt" -> {
                        ensure(candidate.technology.manifest == Canonical.hash(TechnologyIR()), Code.UNSUPPORTED) {
                            "No matching analog technology manifest"
                        }
                        analog.check(actual, gate, name == "pvt", checks.find { it.name == "transient" })
                    }
                    else -> fail(Code.UNSUPPORTED, "No configured verification path for $name")
                }
            } catch (e: HarnessFailure) { incident(name, engine, e) }
        }
        return evidence()
    }
}
