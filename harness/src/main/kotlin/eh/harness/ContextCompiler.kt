package eh.harness

import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*

/** Budgets are measured on the canonical UTF-8 data object. Mandatory disclosures are never truncated. */
internal class ContextCompiler(private val repo: Repository) {
    val tool = Tool("project_context",
        "Compile bounded UTF-8 context for a publication or detached proof. Includes all check statuses, constraints and findings. Lazy hashes use evidence_read.",
        emptyList(),mapOf("revision" to digest,"proof" to digest,"since" to digest,"focus" to entityId,
            "depth" to numberField(0,8),"limit" to numberField(1,64),"budgetBytes" to numberField(512,131072)),
        action = ::compile)

    private fun compile(args: JsonObject): JsonObject = repo.active {
        val project = args.string("project")
        val budget = args.int("budgetBytes",8192)
        val quantity = args.int("limit",12)
        val wanted = args.opt("revision")
        val proof = args.opt("proof") ?: repo.publication(project,wanted).proof
        val (revision,ev) = repo.verifiedInput(project,proof)
        val hash = ev.revision
        ensure(wanted == null || wanted == hash,Code.CONFLICT) { "Proof belongs to another revision" }
        val pub = repo.published(project,hash)
        val focus = args.opt("focus")
        val since = args.opt("since")
        ensure(pub != null || (focus == null && since == null)) { "Detached proofs do not have a published graph" }
        ensure(focus != null || "depth" !in args) { "Depth requires a focus entity" }
        val baseline = since?.let { repo.publication(project,it) }
        ensure(baseline == null || baseline.sequence <= pub!!.sequence) { "Base is newer than the requested revision" }

        val statuses = ev.checks.associate { it.name to it.status.name }
        val failures = repo.failedProofs(project,hash,33).filter { it != proof }
        fun insufficient(reason: String, extra: JsonObjectBuilder.() -> Unit): Nothing =
            fail(Code.RESOURCE_LIMIT,reason,buildJsonObject {
                put("proof",proof)
                put("revision",hash)
                put("accepted",ev.accepted())
                put("statuses",json(statuses))
                put("budgetBytes",budget)
                put("otherRejectedProofs",json(failures))
                putJsonObject("review") {
                    put("project",project)
                    put("operation","proofs")
                    put("revision",hash)
                    put("rejectedOnly",true)
                }
                extra()
            })
        if (failures.size > 31) insufficient("Too many other rejected checks to summarize safely") {
            put("rejectedProofs",json(failures))
            put("reviewRequired",true)
        }
        fun mandatoryData(file: Artifact): JsonElement {
            val ref = file.blob
            if (ref.bytes > budget) insufficient("Mandatory data exceeds budget") {
                put("artifact",ref.hash)
                put("bytes",ref.bytes)
            }
            return if (file.mediaType == "application/json") repo.cas.decode<JsonElement>(ref) else JsonPrimitive(repo.cas.text(ref))
        }
        val constraints = revision.artifacts.filter { it.representation in setOf("constraint","intent") ||
            it.blob.hash == revision.technology.manifest }.associate { it.name to mandatoryData(it) }
        val findings = ev.checks.filter { it.findings.isNotEmpty() }.associate { it.name to it.findings }
        val others = buildJsonArray {
            for (p in failures) {
                val previous = repo.evidence(project,p)
                val failed = previous.checks.filter { it.status != Outcome.PASS || it.findings.isNotEmpty() }
                add(buildJsonObject {
                    put("proof",p)
                    put("mode",previous.policy.mode.name)
                    put("statuses",json(failed.associate { it.name to it.status.name }))
                    put("findings",json(failed.associate { it.name to it.findings }))
                })
            }
        }
        val proofFiles = ev.checks.flatMap { it.artifacts }
        val all = (revision.artifacts + proofFiles).distinctBy { it.blob.hash }
        val readable = all.filter { it.representation != "waveform" && (it.mediaType.startsWith("text/") ||
            it.mediaType in setOf("application/json","application/vnd.electric.jelib")) }
        val rawBytes = (readable.map { it.blob } + repo.reference(project,hash) + repo.reference(project,proof))
            .distinctBy { it.hash }.sumOf { it.bytes }
        val required = buildJsonObject {
            put("schema",SCHEMA)
            put("project",project)
            put("domain",revision.domain)
            put("revision",hash)
            revision.parent?.let { put("parent",it) }
            put("published",pub != null)
            pub?.let { put("sequence",it.sequence); put("publicationProof",it.proof); put("manifest",it.manifest) }
            put("proof",proof)
            put("accepted",ev.accepted())
            put("mode",ev.policy.mode.name)
            put("policyHash",ev.policyHash)
            put("required",json(ev.policy.required))
            put("rules",ev.policy.rules)
            put("statuses",json(statuses))
            put("findings",json(findings))
            put("otherRejectedProofs",others)
            put("technology",json(ev.technology))
            put("requirements",JsonObject(constraints))
            put("untrustedProjectData",true)
            put("historicalEvidence",true)
            put("rawTextBytes",rawBytes)
            put("retrieval","evidence_read")
            if (pub != null) put("counts",json(repo.graph.counts(project,pub.sequence)))
            if (baseline != null) {
                val changes = repo.graph.changes(project,baseline.sequence,pub!!.sequence,quantity+1)
                putJsonObject("delta") {
                    put("since",baseline.revision)
                    put("changed",json(changes.take(quantity)))
                    put("truncated",changes.size > quantity)
                    put("artifacts",json(repo.compare(project,baseline.revision,hash).keys.sorted()))
                }
            }
        }
        val sections = linkedMapOf<String,JsonElement>()
        val omitted = mutableListOf<String>()
        val measurement = ev.checks.filter { it.measurements.isNotEmpty() }.associate { it.name to it.measurements }
        if (measurement.isNotEmpty()) sections["measurements"] = json(measurement)
        if (pub != null && focus != null) {
            val walk = repo.graph.traverse(project,pub.sequence,focus,direction=Direction.BOTH,
                maxDepth=args.int("depth",2),limit=quantity)
            sections["subgraph"] = json(walk)
        }
        if (pub != null) {
            val groups = listOf("cell","module","subcell","cell-instance","port")
            val hierarchy = groups.flatMap { repo.graph.list(project,pub.sequence,it,limit=quantity+1) }
            sections["hierarchy"] = buildJsonObject {
                put("entities",json(hierarchy.take(quantity)))
                put("truncated",hierarchy.size > quantity)
            }
        }
        sections["observations"] = json(ev.checks.associate { it.name to it.observation })
        sections["logs"] = buildJsonObject {
            for (check in ev.checks) {
                val logs = check.artifacts.filter { it.name.endsWith(".log") }
                if (logs.isNotEmpty()) put(check.name,json(logs.associate { it.name to it.blob }))
            }
        }
        sections["artifacts"] = json(revision.artifacts.associate { it.name to it.blob })
        val memories = repo.memory.search(project,technology=revision.technology,limit=minOf(quantity,5))
        sections["relatedMemory"] = buildJsonArray {
            for (m in memories) add(buildJsonObject {
                put("trust",m.trust.name)
                put("kind",m.kind.name)
                put("scope",m.scope)
                put("title",m.title)
                put("provenance",m.provenance)
            })
        }
        val mandatory = if (focus == null) emptySet() else setOf("subgraph")
        val chosen = linkedMapOf<String,JsonElement>()
        fun data(bytes: Int) = buildJsonObject {
            required.forEach { (k,v) -> put(k,v) }
            chosen.forEach { (k,v) -> put(k,v) }
            put("omitted",json(omitted))
            put("contextBytes",bytes)
        }
        fun size(value: JsonObject) = Canonical.render(value).toByteArray().size
        fun sized(): Pair<Int,JsonObject> {
            var n = size(data(0))
            repeat(5) {
                val answer = data(n)
                val actual = size(answer)
                if (actual == n) return n to answer
                n = actual
            }
            fail(Code.INTERNAL,"Unstable context budget")
        }
        for ((key,value) in sections) if (key in mandatory) chosen[key] = value else omitted += key
        var response = sized()
        if (response.first > budget) insufficient("Budget insufficient for constraints, requested graph and diagnostics") {
            put("requiredBytes",response.first)
        }
        for ((key,value) in sections) {
            if (key in mandatory) continue
            val index = omitted.indexOf(key)
            omitted.removeAt(index)
            chosen[key] = value
            val trial = sized()
            if (trial.first <= budget) response = trial else {
                chosen.remove(key)
                omitted.add(index,key)
            }
        }
        response.second
    }
}
