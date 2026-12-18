package eh.harness

import io.modelcontextprotocol.json.McpJsonMapper
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider
import io.modelcontextprotocol.spec.McpSchema
import io.modelcontextprotocol.spec.McpServerSession
import io.modelcontextprotocol.spec.McpServerTransport
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import reactor.core.scheduler.Schedulers
import reactor.util.retry.Retry
import java.io.InputStream
import java.io.OutputStream

/** Bound the number of unacknowledged calls before the SDK's unicast buffers. */
internal class RequestWindow(private val capacity: Int) {
    enum class Admission { OK, DUPLICATE, BUSY }
    private val pending = hashSetOf<String>()
    init { require(capacity > 0) }

    private fun key(id: Any): String = if (id is String) "s:$id" else "n:$id"

    @Synchronized fun admit(id: Any): Admission {
        val key = key(id)
        if (key in pending) return Admission.DUPLICATE
        if (pending.size >= capacity) return Admission.BUSY
        pending.add(key)
        return Admission.OK
    }

    @Synchronized fun complete(id: Any?) {
        if (id != null) pending.remove(key(id))
    }
}

/**
 * Keep the SDK codec, server session, transport and wire writer. Give its Reactor
 * sink one producer, including responses completed by different boundedElastic workers.
 */
internal class StdioDispatch(mapper: McpJsonMapper, input: InputStream, output: OutputStream,
                             private val disconnected: () -> Unit) :
    StdioServerTransportProvider(mapper, input, output, RpcFrames.MAX_FRAME) {

    private val sender = Schedulers.newSingle("eh-stdio-producer",true)

    override fun setSessionFactory(factory: McpServerSession.Factory) {
        super.setSessionFactory { channel ->
            factory.create(object : McpServerTransport by channel {
                override fun sendMessage(message: McpSchema.JSONRPCMessage): Mono<Void> =
                    Mono.defer { channel.sendMessage(message) }
                        .retryWhen(Retry.max(2).filter(::wasNotEnqueued))
                        .subscribeOn(sender)
                        .doOnError { disconnected() }
            })
        }
    }

    fun stopProducer() = sender.dispose()

    companion object {
        /** A failed emission is safe to retry only when the sink rejected the item before enqueue. */
        internal fun wasNotEnqueued(error: Throwable): Boolean {
            val cause = (error as? Sinks.EmissionException) ?: (error.cause as? Sinks.EmissionException)
            return cause?.reason == Sinks.EmitResult.FAIL_NON_SERIALIZED
        }
    }
}
