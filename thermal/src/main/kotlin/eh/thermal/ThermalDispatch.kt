package eh.thermal

import eh.execution.*
import eh.kernel.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class WorkerReceipt(val ticket: String, val request: String, val input: String, val output: String,
                         val backend: String, val version: String) {
    init { listOf(ticket,request,input,output).forEach(::validHash); key(backend) }

    fun matches(network: Network, solution: Blob): Boolean {
        val work = WorkItem(ticket,backend,version,"solve",Canonical.text(network))
        return work.id() == request && work.digest == input && output == solution.hash &&
            backend == "thermal-steady" && version == "1"
    }
}

class ThermalDispatch(private val transport: JobTransport, private val ctx: TaskContext) {
    fun solve(input: Network, backend: Capabilities): Pair<Solution,WorkerReceipt> {
        var ticket = ctx.last?.get("ticket")?.jsonPrimitive?.content
            ?: Canonical.hash(listOf("eh-dispatch-1",ctx.id))
        fun job() = WorkItem(ticket,backend.id,backend.version,"solve",Canonical.text(input))
        val prior = ctx.last?.get("request")?.jsonPrimitive?.content
        if (prior != null) {
            ensure(job().id() == prior,Code.CONFLICT) { "Dispatch input changed across restart" }
            if (transport.cancelled(prior)) ticket = Canonical.hash(listOf("retry",ticket))
        }
        val work = job()
        val id = work.id()
        ctx.progress(10,buildJsonObject {
            put("stage","awaiting-worker")
            put("ticket",ticket)
            put("request",id)
        })
        try {
            ctx.check()
            ensure(transport.submit(work) == id,Code.INTEGRITY) { "Transport changed work identifier" }
            while (true) {
                ctx.check()
                val response = transport.result(id)
                if (response != null) {
                    val result = Canonical.parse<Solution>(response.content)
                    ensure(response.request == id && response.digest == Canonical.hash(result) &&
                        result.temperatureK.keys == input.nodes.map { it.id }.toSet(),Code.INTEGRITY) {
                        "Worker returned data for a different request"
                    }
                    val receipt = WorkerReceipt(ticket,id,work.digest,response.digest,backend.id,backend.version)
                    ctx.progress(60,buildJsonObject { put("stage","local-verification"); put("ticket",ticket); put("request",id) })
                    return result to receipt
                }
                Thread.sleep(100)
            }
        } catch (e: HarnessFailure) {
            if (e.code == Code.CANCELLED || e.code == Code.TIMEOUT) transport.cancel(id)
            throw e
        }
    }

    companion object {
        /** This worker exposes exactly one pure calculation. No revision, project, arbitrary code or graph crosses the exchange. */
        fun workOnce(transport: FileExchange, governor: Governor) = transport.serveOne(
            { it.backend == "thermal-steady" && it.version == "1" && it.operation == "solve" }
        ) { item,cancelled ->
            val budget = Cancellation(governor.limits.processSeconds,cancelled)
            governor.reserve(ThermalBackend().capabilities().resources,budget) {
                val network = Canonical.parse<Network>(item.input)
                ensure(network.ordered() == network && Canonical.text(network) == item.input,Code.INTEGRITY) {
                    "Noncanonical thermal network"
                }
                Canonical.text(SteadyState.solve(network,budget::check))
            }
        }
    }
}
