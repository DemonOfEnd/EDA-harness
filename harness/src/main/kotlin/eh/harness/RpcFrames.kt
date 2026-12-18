package eh.harness

import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Objects

/**
 * Frame guard for SDK STDIO. Reject duplicate keys before mapping to Map, and
 * malformed UTF-8 before InputStreamReader can silently replace its bytes.
 * All accepted protocol messages go to the SDK unchanged.
 */
internal class RpcFrames(input: InputStream, private val output: OutputStream,
                         private val window: RequestWindow = RequestWindow(32)) : InputStream() {
    private val source = BufferedInputStream(input)
    private val frame = ByteArray(MAX_FRAME + 2)
    private var cursor = 0
    private var end = 0

    companion object {
        const val MAX_FRAME = 1024 * 1024
        private val parser = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(48).maxTokenCount(65536L)
                .maxStringLength(MAX_FRAME).maxNameLength(4096).maxNumberLength(128).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()

        private fun scalarText(text: String): Boolean {
            var i = 0
            while (i < text.length) {
                val ch = text[i++]
                if (ch.isLowSurrogate()) return false
                if (ch.isHighSurrogate() && (i == text.length || !text[i++].isLowSurrogate())) return false
            }
            return true
        }

        private fun scalars(node: JsonNode): Boolean = when {
            node.isString -> scalarText(node.asString())
            node.isNumber -> node.asDouble().isFinite()
            node.isObject -> node.properties().all { scalarText(it.key) && scalars(it.value) }
            node.isArray -> node.all(::scalars)
            else -> true
        }
    }

    private fun reject(code: Int, message: String, id: JsonNode? = null): Boolean {
        // SDK 2.2 uses this same monitor around the JSON body, newline and flush.
        synchronized(output) {
            val line = """{"jsonrpc":"2.0","id":${id ?: "null"},"error":{"code":$code,"message":"$message"}}"""
            output.write((line + "\n").toByteArray())
            output.flush()
        }
        return false
    }

    private fun valid(bytes: Int): Boolean {
        val root = try {
            val text = frame.decodeToString(0,bytes,throwOnInvalidSequence=true)
            if ('\r' in text) return reject(-32700, "Parse error")
            parser.readTree(text)
        } catch (_: Exception) {
            return reject(-32700, "Parse error")
        }
        if (root == null || !root.isObject || !scalars(root)) return reject(-32600, "Invalid Request")
        val id = root.get("id")
        if (id != null && !(id.isString && id.asString().length <= 512 || id.isIntegralNumber && id.canConvertToLong()))
            return reject(-32600, "Invalid Request")
        if (root.get("jsonrpc")?.asString("") != "2.0" || root.get("jsonrpc")?.isString != true)
            return reject(-32600, "Invalid Request", id)
        val method = root.get("method")
        if (method == null) {
            if (id == null || root.has("result") == root.has("error") || root.has("params"))
                return reject(-32600, "Invalid Request", id)
        } else {
            if (!method.isString || method.asString().isBlank() || method.asString().length > 256 ||
                root.has("result") || root.has("error")) return reject(-32600, "Invalid Request", id)
            if (root.has("params") && !root.get("params").isObject) return reject(-32602, "Invalid params", id)
            if (id != null) {
                val key = if (id.isString) id.asString() else id.asLong()
                when (window.admit(key)) {
                    RequestWindow.Admission.OK -> Unit
                    RequestWindow.Admission.DUPLICATE -> return reject(-32600,"Duplicate request identifier")
                    RequestWindow.Admission.BUSY -> return reject(-32000,"Request window full",id)
                }
            }
        }
        return true
    }

    private fun fillFrame(): Boolean {
        while (true) {
            var count = 0
            var overflow = false
            while (true) {
                val next = source.read()
                if (next == -1) {
                    if (count != 0 || overflow) reject(-32700, "Incomplete JSON frame")
                    return false
                }
                if (next == 10) break
                if (count <= MAX_FRAME) frame[count++] = next.toByte() else overflow = true
            }
            if (count > 0 && frame[count-1] == 13.toByte()) --count
            if (overflow || count > MAX_FRAME) {
                reject(-32600, "Frame exceeds byte limit")
                continue
            }
            if (!valid(count)) continue
            frame[count] = 10
            cursor = 0
            end = count + 1
            return true
        }
    }

    override fun read(): Int {
        if (cursor == end && !fillFrame()) return -1
        return frame[cursor++].toInt() and 255
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        Objects.checkFromIndexSize(off, len, b.size)
        if (len == 0) return 0
        if (cursor == end && !fillFrame()) return -1
        val size = minOf(len, end - cursor)
        frame.copyInto(b, off, cursor, cursor + size)
        cursor += size
        return size
    }

    override fun close() = source.close()
}
