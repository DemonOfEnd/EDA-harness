package eh.harness

import eh.execution.*
import eh.kernel.*
import eh.storage.*
import eh.vlsi.*
import kotlinx.serialization.json.*
import java.util.Base64

private val designName = textField(48, "^[A-Za-z][A-Za-z0-9_]{0,47}$")
private val tablePin = textField(16, "^[A-Z][A-Z0-9_]{0,15}$")
private val tableSchema = objectField(mapOf(
    "inputs" to listField(tablePin,1,4), "outputs" to listField(tablePin,1,3),
    "rows" to listField(textField(3,"^[01]{1,3}$"),2,16), "schema" to numberField(1,1)
), setOf("inputs","outputs","rows"))
private val namedGate = enumField<Gate>()
private val functionField = Field(buildJsonObject {
    put("anyOf",JsonArray(listOf(namedGate.schema,tableSchema.schema)))
}) { namedGate.validate(it) || tableSchema.validate(it) }
private fun JsonObject.function() = Canonical.parse<CellFunction>(getValue("gate").toString())
private val dimension = numberField(1, 10000)
private val change = mapOf("idempotencyKey" to identifier, "base" to digest, "mode" to enumField<Mode>())
private val layoutField = mapOf("layout" to boolField())
private val optionalRevision = mapOf("revision" to digest)
private val parameters = mapOf("nWidth" to dimension, "pWidth" to dimension, "length" to dimension,
    "topology" to enumField<Topology>())
private val deviceEdit = objectField(mapOf("id" to designName, "width" to dimension, "length" to dimension,
    "gate" to designName, "source" to designName, "drain" to designName), setOf("id"))

fun proofSummary(ev: Evidence) = buildJsonObject {
    put("proof", ev.hash())
    put("revision", ev.revision)
    put("policy", ev.policyHash)
    put("accepted", ev.accepted())
    put("mode", ev.policy.mode.name)
    put("required", json(ev.policy.required))
    put("technology", json(ev.technology))
    putJsonObject("checks") {
        ev.checks.forEach { check ->
            putJsonObject(check.name) {
                put("status", check.status.name)
                put("engine", check.engine)
                put("version", check.version)
                if (check.measurements.isNotEmpty()) put("measurements", json(check.measurements))
                if (check.findings.isNotEmpty()) put("findings", json(check.findings))
            }
        }
    }
}

class Gateway(val repo: Repository, val runner: ProcessRunner, val options: Options) : AutoCloseable {
    @Volatile var clientCapabilities = buildJsonObject {}
    internal val requestCapacity = (Runtime.getRuntime().maxMemory() / (16L * MIB)).coerceIn(4L,64L).toInt()
    private val governor = runner.governor
    private val thermal = ThermalTools(this)
    private fun verifier(domainName: String, token: Cancellation): Verifier = when (domainName) {
        "thermal" -> thermal.domain(token)
        "vlsi" -> domain(token)
        else -> fail(Code.UNSUPPORTED,"Unsupported verification domain")
    }
    private fun domain(token: Cancellation) = VlsiDomain(repo, runner, options.electric, token)
    private fun budget() = Cancellation(governor.limits.taskSeconds)

    private fun mutate(name: String, a: JsonObject, token: Cancellation = budget(), beforePublish: () -> Unit = token::check,
                       task: TaskContext? = null): JsonElement {
        val project = a.string("project")
        val key = a.string("idempotencyKey")
        val base = a.opt("base")
        val mode = a.mode()
        ensure(mode >= options.minimumPublishMode,Code.POLICY) {
            "The operator requires at least ${options.minimumPublishMode} before publication"
        }
        val layout = a["layout"]?.jsonPrimitive?.boolean
        val hash = Canonical.hash(listOf(name, Canonical.render(a)))
        val pub = if (name == "revision_restore") {
            val kind = repo.revision(project,a.string("base")).domain
            repo.restore(project, a.string("base"), a.string("checkpoint"), key, mode, verifier(kind,token), beforePublish)
        } else if (name in setOf("thermal_create","thermal_patch")) {
            val engine = thermal.domain(token)
            repo.mutate(project,base,key,hash,mode,engine,beforePublish) { prior ->
                thermal.candidate(name,a,prior,engine,task)
            }
        } else {
            val vlsi = domain(token)
            repo.mutate(project,base,key,hash,mode,vlsi,beforePublish) { prior ->
                ensure(prior == null || prior.domain == "vlsi",Code.CONFLICT) { "Expected a VLSI project" }
                when (name) {
                    "design_create" -> {
                        val spec = Intent(a.string("name"), a.function(), a.int("nWidth",3), a.int("pWidth",6),
                            a.int("length",2), a.opt("topology")?.let(Topology::valueOf) ?: Topology.STATIC,
                            hierarchical=a["hierarchical"]?.jsonPrimitive?.boolean ?: false)
                        vlsi.create(project, base, spec, layout = layout == true)
                    }
                    "design_import" -> {
                        val bytes = repo.workspace.importBytes(a.string("file"), 4 * 1024 * 1024)
                        ensure(sha256(bytes) == a.string("sha256"), Code.INTEGRITY) { "Imported JELIB hash changed" }
                        ensure(("gdsFile" in a) == ("gdsSha256" in a) && (layout != false || "gdsFile" !in a)) {
                            "GDSII attachment requires a filename and SHA-256 with layout enabled"
                        }
                        val gds = a.opt("gdsFile")?.let { file ->
                            repo.workspace.importBytes(file,4 * 1024 * 1024).also {
                                ensure(sha256(it) == a.string("gdsSha256"),Code.INTEGRITY) { "Imported GDSII hash changed" }
                            }
                        }
                        vlsi.importNative(project, base, a.function(), bytes,layout == true,gds)
                    }
                    "design_patch" -> {
                        val input = prior ?: fail(Code.CONFLICT, "Need a base revision")
                        val old = vlsi.intent(input)
                        val spec = old.copy(nWidth = a.int("nWidth", old.nWidth), pWidth = a.int("pWidth", old.pWidth),
                            length = a.int("length", old.length), topology = a.opt("topology")?.let(Topology::valueOf) ?: old.topology)
                        val previous = vlsi.circuit(input)
                        val original = if (old.topology == spec.topology) previous else {
                            ensure(previous == old.build(), Code.POLICY) { "Cannot discard custom devices in a topology change" }
                            spec.build()
                        }
                        val edits = a["edits"]?.jsonArray?.map { it.jsonObject }.orEmpty()
                        val byId = edits.associateBy { it.string("id") }
                        ensure(byId.size == edits.size && byId.keys.all { id -> original.devices.any { it.id == id } }) {
                            "Duplicate or unknown instance"
                        }
                        val patched = original.copy(devices = original.devices.map { m ->
                            val e = byId[m.id] ?: buildJsonObject {}
                            val width = a.int(if (m.type == Polarity.N) "nWidth" else "pWidth", m.width)
                            m.copy(width = e.int("width", width), length = e.int("length", a.int("length", m.length)),
                                gate = e.opt("gate") ?: m.gate, source = e.opt("source") ?: m.source, drain = e.opt("drain") ?: m.drain)
                        })
                        val hadLayout = input.artifacts.any { it.name == "layout.jelib" }
                        ensure(layout != false || !hadLayout, Code.POLICY) { "Cannot silently drop an attached layout" }
                        ensure(patched != previous || (layout == true && !hadLayout)) { "Patch makes no change" }
                        vlsi.create(project, base, spec, patched,layout ?: hadLayout,incrementalFrom = input)
                    }
                    else -> fail(Code.INVALID_INPUT, "Unknown mutation")
                }
            }
        }
        return buildJsonObject {
            put("publication", json(pub))
            put("verification", proofSummary(repo.evidence(project, pub.proof)))
        }
    }

    private fun query(a: JsonObject): JsonElement {
        val p = a.string("project")
        val operation = a.string("operation")
        val limit = a.int("limit", 30)
        if (operation == "provenance") return Provenance(repo).page(a)
        val allowed = when (operation) {
            "history" -> setOf("limit","before")
            "proofs" -> setOf("revision","limit","before","rejectedOnly")
            "counts" -> setOf("revision")
            "changes" -> setOf("revision","since","limit")
            "list" -> setOf("revision","kind","after","limit")
            "cycle" -> setOf("revision","start","relation","limit")
            "impact","subgraph" -> setOf("revision","start","relation","depth","limit")
            "path" -> setOf("revision","start","destination","relation","depth","limit")
            else -> fail(Code.INVALID_INPUT,"Unknown graph operation")
        }
        ensure(a.keys.all { it == "project" || it == "operation" || it in allowed }) {
            "Unexpected fields for $operation. Allowed options are ${allowed.sorted()}"
        }
        if ("start" in allowed) a.string("start")
        if (operation == "path") a.string("destination")
        if (operation == "changes") a.string("since")
        if (operation == "history") {
            val before = a.opt("before")?.let { repo.publication(p,it).sequence } ?: Long.MAX_VALUE
            return json(repo.history(p,limit,before))
        }
        if (operation == "proofs") return json(repo.proofPage(p,a.opt("revision"),a.opt("before"),
            a["rejectedOnly"]?.jsonPrimitive?.boolean ?: false,limit))
        val seq = repo.publication(p, a.opt("revision")).sequence
        return when (operation) {
            "counts" -> json(repo.graph.counts(p, seq))
            "changes" -> {
                val since = repo.publication(p,a.string("since"))
                val ids = repo.graph.changes(p,since.sequence,seq,limit+1)
                buildJsonObject { put("entities",json(ids.take(limit))); put("truncated",ids.size>limit) }
            }
            "list" -> json(repo.graph.list(p, seq, a.opt("kind"), a.opt("after") ?: "", limit))
            "cycle" -> {
                val (witness, partial) = repo.graph.cycle(p, seq, a.string("start"), a.opt("relation"), limit * 20)
                buildJsonObject { put("cycle", json(witness)); put("truncated", partial) }
            }
            else -> {
                val direction = when (operation) {
                    "impact" -> Direction.IN
                    "path" -> Direction.OUT
                    else -> Direction.BOTH
                }
                val destination = if (operation == "path") a.string("destination") else null
                json(repo.graph.traverse(p, seq, a.string("start"), destination, direction,
                    a.opt("relation"), a.int("depth", 4), limit))
            }
        }
    }

    private fun inspect(a: JsonObject): JsonElement {
        val rev = repo.revision(a.string("project"), a.opt("revision"))
        if (rev.domain == "thermal") return thermal.inspect(rev,a,budget())
        val vlsi = domain(budget())
        val circuit = vlsi.circuit(rev)
        val offset = a.int("offset", 0)
        val limit = a.int("limit", 12)
        return buildJsonObject {
            put("revision", rev.hash())
            put("domain",rev.domain)
            put("intent", json(vlsi.intent(rev)))
            put("ports", json(circuit.ports))
            put("nets", circuit.nets().size)
            put("devices", circuit.devices.size)
            put("instances", json(circuit.devices.drop(offset).take(limit)))
            vlsi.hierarchy(rev)?.let { h ->
                put("subcells",json(h.leaves.associate { it.name to it.devices.size }))
                put("cellInstances",json(h.uses.drop(offset).take(limit)))
            }
            if (rev.artifacts.any { it.name == "layout.json" }) put("layout",json(repo.cas.decode<LayoutIR>(rev.artifact("layout.json").blob)))
            put("artifacts", json(rev.artifacts))
        }
    }

    private fun readEvidence(a: JsonObject): JsonElement {
        val project = a.string("project")
        val hash = a.string("hash")
        val ref = repo.reference(project, hash)
        if (a.opt("format") == "summary") {
            ensure("offset" !in a && "length" !in a) { "A proof summary does not accept a byte range" }
            return proofSummary(repo.evidence(project, hash))
        }
        val offset = a.int("offset", 0).toLong()
        val bytes = repo.cas.range(ref, offset, a.int("length", 4096))
        val base64 = a.opt("format") == "base64"
        val content = if (base64) Base64.getEncoder().encodeToString(bytes) else try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            fail(Code.INVALID_INPUT, "Byte range is not valid UTF-8. Use base64 or choose UTF-8 boundaries")
        }
        return buildJsonObject {
            put("hash", ref.hash)
            put("bytes", ref.bytes)
            put("offset", offset)
            put("nextOffset", offset + bytes.size)
            put("eof", offset + bytes.size == ref.bytes)
            put("untrusted", true)
            put("encoding", if (base64) "base64" else "utf-8")
            put("content", content)
        }
    }

    fun verify(a: JsonObject, simulate: Boolean, token: Cancellation = budget()): JsonElement {
        val p = a.string("project")
        val revision = repo.publication(p, a.opt("revision")).revision
        val kind = repo.revision(p,revision).domain
        if (simulate && "analysis" in a) ensure((kind == "thermal") == (a.string("analysis") == "STEADY_STATE"),
            Code.UNSUPPORTED) { "Analysis is incompatible with the project domain" }
        val mode = when {
            !simulate -> a.mode()
            a.opt("analysis") == "TRANSIENT" -> Mode.RESEARCH
            else -> Mode.STANDARD
        }
        return proofSummary(repo.check(p, revision, mode, verifier(kind,token)))
    }

    private fun capabilities(): JsonObject = buildJsonObject {
        put("schema", SCHEMA)
        put("hardware", json(Hardware.discover(repo.workspace.root)))
        put("limits", json(governor.limits))
        put("reserved", json(governor.reserved))
        put("maxInFlight", requestCapacity)
        put("strictOsIsolation", false)
        put("thermalWorkerEnabled",thermal.canDelegate)
        put("minimumPublishMode",options.minimumPublishMode.name)
        val electric = domain(budget()).electric.capabilities()
        put("electric", json(electric))
        put("backends",json((thermal.providers + electric).sortedBy { it.id }))
        put("gates", json(Gate.entries.map { it.name }))
        putJsonObject("functionTable") {
            put("schema", SCHEMA)
            put("maxInputs", 4)
            put("maxOutputs", 3)
            put("rowOrder", "ascending-binary-msb-first")
            put("outputOrder", "left-to-right")
            put("constantOutputs", false)
            put("unusedInputs", false)
        }
        put("samplingAdvertised", "sampling" in clientCapabilities)
        put("decisionProtocol", "explicit-resume")
        putJsonObject("executables") {
            for (name in listOf("iverilog", "vvp", "yosys", "sby", "eqy", "ngspice", "sta", "openroad"))
                put(name, runner.tools.find(name) != null)
        }
    }

    private val primary = listOf(
        ContextCompiler(repo).tool,
        Tool("engine_capabilities", "Discover engines, gates, client features and execution limits.", emptyList(), emptyMap(),
            projectScoped = false) { capabilities() },
        Tool("project_open", "Open or initialize a named project in the server workspace.", emptyList(), emptyMap(), true) {
            json(repo.open(it.string("project")))
        },
        Tool("project_state", "Read the current head and mandatory evidence.", emptyList(), emptyMap()) { a ->
            val h = repo.head(a.string("project"))
            buildJsonObject {
                put("head", json(h))
                h.revision?.let { hash ->
                    val pub = repo.publication(h.project, hash)
                    put("manifest", pub.manifest)
                    put("verification", proofSummary(repo.evidence(h.project, pub.proof)))
                }
            }
        },
        Tool("project_query", "Query the graph. Use start for impact (incoming), cycle and subgraph, start and destination for path, since for changes. Choose one revision, proof or report for provenance and page via offset. Page history with before=last revision. Page proofs for one revision with before=nextBefore and optional rejectedOnly.",
            listOf("operation"), optionalRevision + mapOf(
                "operation" to textField(options = listOf("history","proofs","list","counts","impact","path","cycle","subgraph","changes","provenance")),
                "before" to digest, "rejectedOnly" to boolField(),
                "proof" to digest, "report" to digest, "offset" to numberField(0,1000000),
                "since" to digest, "kind" to identifier, "after" to entityId, "start" to entityId, "destination" to entityId,
                "relation" to identifier, "depth" to numberField(0,64), "limit" to numberField(1,100)), action = ::query),
        Tool("design_inspect", "Read a bounded page of native circuit devices or thermal nodes with computed temperatures.", emptyList(),
            optionalRevision + mapOf("offset" to numberField(0,1000000), "limit" to numberField(1,100)), action = ::inspect),
        Tool("design_create", "Generate and verify a native CMOS cell. Use a named gate or {inputs, outputs, rows} with uppercase pins and one output word per ascending binary input, MSB first. Supply base when replacing a head.",
            listOf("name","gate","idempotencyKey"), change + layoutField + parameters + mapOf("name" to designName, "gate" to functionField,"hierarchical" to boolField()),
            true) { mutate("design_create", it) },
        Tool("design_patch", "Edit MOS dimensions in lambda, terminal nets or gate topology. Functional intent stays fixed.",
            listOf("base","idempotencyKey"), change + layoutField + parameters + mapOf("edits" to listField(deviceEdit,1,128)), true) {
            mutate("design_patch", it)
        },
        Tool("design_import", "Load a self-contained supported Electric JELIB from imports, pinned by SHA-256. Specify an independent named gate or complete truth table.",
            listOf("file","sha256","gate","idempotencyKey"), change + layoutField + mapOf("file" to identifier, "sha256" to digest, "gate" to functionField,
                "gdsFile" to identifier, "gdsSha256" to digest),
            true) { mutate("design_import", it) },
        Tool("design_export", "Copy a verified revision artifact to exports. Existing files are never replaced.",
            listOf("artifact","file"), optionalRevision + mapOf("file" to identifier, "artifact" to identifier), true) { a ->
            val p = a.string("project")
            val rev = repo.revision(p, a.opt("revision"))
            val artifact = rev.artifact(a.string("artifact"))
            val name = a.string("file")
            repo.workspace.export(name) { repo.cas.copy(artifact.blob, it) }
            repo.db.write { it.audit(p, "export", artifact.blob.hash) }
            buildJsonObject { put("file","exports/$name"); put("artifact",json(artifact)) }
        },
        Tool("design_compare", "Compare artifact hashes of two published revisions.", listOf("first","second"),
            mapOf("first" to digest,"second" to digest)) { a -> json(repo.compare(a.string("project"), a.string("first"), a.string("second"))) },
        Tool("verify", "Run the specified policy against an immutable revision. Check accepted and individual statuses.",
            emptyList(), optionalRevision + mapOf("mode" to enumField<Mode>()), true) { verify(it, false) },
        Tool("simulate", "Run digital or transient verification for CMOS, or STEADY_STATE for a thermal network.",
            emptyList(), optionalRevision + mapOf("analysis" to textField(options = listOf("DIGITAL","TRANSIENT","STEADY_STATE"))), true) { verify(it, true) },
        Tool("evidence_read", "Read a proof summary or a bounded byte range by project-scoped artifact hash.",
            listOf("hash"), mapOf("hash" to digest, "offset" to numberField(0, Int.MAX_VALUE),
                "length" to numberField(1,65536), "format" to textField(options = listOf("utf8","base64","summary"))), action = ::readEvidence),
        Tool("memory_query", "Search structured engineering records for the current technology. No automatic reuse.",
            emptyList(), mapOf("text" to textField(256), "kind" to enumField<MemoryKind>(), "scope" to entityId,
                "limit" to numberField(1,50))) { a ->
            val p = a.string("project")
            val tech = repo.head(p).revision?.let { repo.revision(p, it).technology }
            json(repo.memory.search(p, a.opt("text") ?: "", tech, a.opt("kind")?.let(MemoryKind::valueOf),
                a.opt("scope"), a.int("limit",10)))
        },
        Tool("revision_checkpoint", "Create an immutable, named reference to a published revision.",
            listOf("checkpoint","revision"), optionalRevision + mapOf("checkpoint" to identifier), true) { a ->
            json(repo.checkpoint(a.string("project"),a.string("checkpoint"),a.string("revision")))
        },
        Tool("revision_restore", "Re-verify a checkpoint and publish it as a new child of base.",
            listOf("checkpoint","base","idempotencyKey"), change + mapOf("checkpoint" to identifier), true) {
            mutate("revision_restore", it)
        }
    ) + thermal.tools { op, args -> mutate(op,args) }

    private val taskApi = if (options.minimal) null else TaskTools(this, primary) { ctx, op, args ->
        when (op) {
            "verify", "simulate" -> verify(args, op == "simulate", ctx.token).jsonObject
            else -> mutate(op, args, ctx.token, ctx::beforePublish,ctx).jsonObject
        }
    }
    val tools = if (taskApi == null) listOf(minimalAdapter(repo,runner,options)) else primary + taskApi.tools

    override fun close() {
        taskApi?.close()
        repo.db.flush()
    }
}
