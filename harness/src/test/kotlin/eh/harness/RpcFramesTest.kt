package eh.harness

import eh.kernel.Canonical
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class RpcFramesTest {
    private val request = """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"project_state","arguments":{"project":"unit"}}}"""
    private val event = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""

    private fun exercise(input: ByteArray, correct: String, errors: List<Int>) {
        val output = ByteArrayOutputStream()
        val accepted = RpcFrames(ByteArrayInputStream(input),output).use { it.readBytes().decodeToString() }
        assertEquals(correct,accepted)
        val replies = output.toString(Charsets.UTF_8).lines().filter(String::isNotBlank).map {
            val obj = Canonical.codec.parseToJsonElement(it).jsonObject
            assertEquals("2.0",obj["jsonrpc"]?.jsonPrimitive?.content)
            assertFalse(obj.containsKey("result"))
            obj.getValue("error").jsonObject.getValue("code").jsonPrimitive.int
        }
        assertEquals(errors,replies)
    }

    @Test fun ambiguousRequestsNeverReachTheSdk() {
        val malformed = listOf(
            request.replace("\"unit\"", "\"unit\",\"pr\\u006fject\":\"second\""),
            request.replace("\"id\":7","\"id\":7,\"id\":8"),
            request.replace("\"unit\"","\"line\rbreak\""),
            "$request $request", "[".repeat(55)+"0"+"]".repeat(55), "{" )
        val invalid = listOf(request.replace("\"unit\"","\"\\ud800\""), request.replace("\"2.0\"", "2.0"),
            request.replace("\"id\":7","\"id\":0.5"), "[]", "{}", request.replace("\"unit\"","1e5000"))
        val input = (malformed+invalid+event+request).joinToString("\n",postfix="\n")
        exercise(input.toByteArray(),"$event\n$request\n",List(malformed.size){-32700}+List(invalid.size){-32600})
    }

    @Test fun byteBudgetAndUtf8Recovery() {
        val badUtf8 = byteArrayOf(123,34,0xc0.toByte(),0x83.toByte(),34,125,10)
        val long = "я".repeat(RpcFrames.MAX_FRAME/2+1) + "\n"
        val valid = request.replace("unit","микро😀")
        exercise(badUtf8+(long+valid+"\r\n"+request).toByteArray(), "$valid\n",listOf(-32700,-32600,-32700))
        val exact = request.padEnd(RpcFrames.MAX_FRAME, ' ')
        exercise((exact+"\r\n").toByteArray(),exact+"\n", emptyList())
    }

    @Test fun oneByteReaderPreservesFramesAndJsonEscapes() {
        val input = request.replace("unit","\\\\n\\r\\n\\u000a")+"\n"+event+"\n"
        val output = ByteArrayOutputStream()
        RpcFrames(input.byteInputStream(),output).use { stream ->
            val buf = ByteArrayOutputStream()
            while (true) {
                val n = stream.read()
                if (n == -1) break
                buf.write(n)
            }
            assertEquals(input,buf.toString(Charsets.UTF_8))
            assertEquals(0,stream.read(ByteArray(1),0,0))
        }
        assertEquals(0,output.size())
    }
}
