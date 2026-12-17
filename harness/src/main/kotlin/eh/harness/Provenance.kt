package eh.harness

import eh.kernel.*
import eh.storage.*
import eh.vlsi.*
import kotlinx.serialization.json.*

/** Versioned read projection. A revision cannot embed its own hash or a future evidence hash. */
internal class Provenance(private val repo: Repository) {
    private val vertices = linkedMapOf<String,Vertex>()
    private val edges = linkedSetOf<Edge>()

    private fun vertex(id: String, kind: String, label: String, data: JsonObject = buildJsonObject {}) = id.also {
        val value = Vertex(id,kind,label,data)
        val old = vertices.putIfAbsent(id,value)
        ensure(old == null || old == value,Code.INTEGRITY) { "Ambiguous provenance identity" }
    }
    private fun link(source: String, relation: String, target: String) {
        edges += Edge(source,relation,target)
    }
    private fun digestNode(kind: String, hash: String) = vertex("$kind/${validHash(hash)}",kind,hash)
    private fun revision(hash: String) = digestNode("revision",hash)
    private fun proof(hash: String) = digestNode("proof",hash)
    private fun artifact(blob: Blob) = vertex("blob/${blob.hash}","blob",blob.hash,buildJsonObject { put("bytes",blob.bytes) })

    private fun verification(project: String, proofId: String): String {
        val (rev,ev) = repo.verifiedInput(project,proofId)
        val input = revision(ev.revision)
        val proof = proof(proofId)
        val pub = repo.published(project,ev.revision)
        link(proof,"verifies",input)
        link(proof,"applies",vertex("policy/${ev.policyHash}","policy",ev.policy.mode.name,buildJsonObject {
            put("required",json(ev.policy.required))
        }))
        link(input,"uses",digestNode("technology",rev.technology.manifest))
        rev.parent?.let { link(input,"parent",revision(it)) }
        rev.restoredFrom?.let { link(input,"restoredFrom",revision(it)) }
        if (pub != null) {
            val record = digestNode("manifest",pub.manifest)
            link(record,"publishes",input)
            link(record,"supportedBy",proof(pub.proof))
        }
        val files = rev.artifacts.associate { file ->
            val id = vertex("file/${ev.revision}/${file.name}","representation",file.name,buildJsonObject {
                put("representation",file.representation)
                put("mediaType",file.mediaType)
                put("native",file.native)
            })
            link(input,"contains",id)
            link(id,"storedAs",artifact(file.blob))
            file.name to id
        }
        for (transform in rev.transforms) {
            val step = vertex("transform/${ev.revision}/${transform.output}","transformation",transform.operation,buildJsonObject {
                put("version",transform.version)
                put("fidelity",transform.fidelity.name)
                put("preconditions",json(transform.preconditions))
                put("omissions",json(transform.omissions))
            })
            link(files.getValue(transform.output),"derivedBy",step)
            transform.inputs.forEach { link(step,"consumes",files.getValue(it)) }
        }
        for (check in ev.checks) {
            val id = vertex("check/$proofId/${check.name}","check",check.name,buildJsonObject {
                put("status",check.status.name)
                put("required",check.name in ev.policy.required)
                put("engine",check.engine)
                put("version",check.version)
            })
            link(proof,"includes",id)
            for (file in check.artifacts) link(id,"supportedBy",artifact(file.blob))
        }
        return proof
    }

    private fun experiment(project: String, id: String): String {
        val report = ExperimentReview.read(repo,project,id)
        val root = digestNode("experiment",id)
        val baseline = report.plan.baseline
        link(root,"baseline",revision(baseline))
        for ((i,trial) in report.trials.withIndex()) {
            val sample = trial.measurement
            val node = vertex("trial/$id/$i","trial","Trial $i",buildJsonObject {
                put("pareto",i in report.pareto)
                put("selected",i == report.selected)
                put("excludedBy",json(trial.excludedBy))
                sample.metrics?.let { put("metrics",json(it)) }
            })
            link(root,"evaluates",node)
            link(node,"measures",revision(sample.revision))
            link(node,"supportedBy",proof(sample.proof))
            link(proof(sample.proof),"verifies",revision(sample.revision))
            if (i > 0) link(revision(sample.revision),"parent",revision(baseline))
        }
        return root
    }

    fun page(args: JsonObject): JsonObject = repo.active {
        val project = args.string("project")
        ensure(args.keys.all { it in setOf("project","operation","revision","proof","report","limit","offset") } &&
            listOf("revision","proof","report").count { it in args } <= 1) {
            "Select a published revision, a proof or an experiment report"
        }
        val root = args.opt("report")?.let { experiment(project,it) }
            ?: verification(project,args.opt("proof") ?: repo.publication(project,args.opt("revision")).proof)
        val offset = args.int("offset",0)
        ensure(offset <= edges.size) { "Provenance offset is beyond the end" }
        val page = edges.drop(offset).take(args.int("limit",30))
        val ids = page.flatMap { listOf(it.source,it.target) }.toSet() + root
        val graph = Graph(ids.map(vertices::getValue),page)
        buildJsonObject {
            put("schema",SCHEMA)
            put("root",root)
            put("vertices",json(graph.vertices))
            put("edges",json(graph.edges))
            put("totalEdges",edges.size)
            put("nextOffset",offset+page.size)
            put("truncated",offset+page.size < edges.size)
        }
    }
}
