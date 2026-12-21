package eh.harness

import eh.kernel.*
import eh.storage.*
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ContextCompilerTest {
    @TempDir lateinit var root: Path

    @Test fun oversizedRequirementsAndTooManyFailuresNeverHideUncertainty() {
        val policies = PolicySource { _, mode -> Policy(mode,listOf("check")) }
        Repository(root,32L*1024*1024,policies).use { repo ->
            repo.open("lab")
            val tool = ContextCompiler(repo).tool
            val tech = Artifact("model",repo.cas.put("x".repeat(513)),"text/plain","technology",true)
            val revision = Revision("lab",null,"unit",Technology("test","1",tech.blob.hash),listOf(tech),emptyList())
            fun record(i: Int) = repo.evaluate(revision,Mode.STANDARD) { rev,policy ->
                val status = if (i == 0) Outcome.TIMEOUT else Outcome.FAIL
                val check = Check("check",status,"unit","1",buildJsonObject { put("i",i) },
                    listOf(Diagnostic("LIMIT","Run $i",Severity.ERROR)))
                Evidence(rev.hash(),mapOf(tech.name to tech.blob.hash),rev.technology,policy,policy.hash(),listOf(check))
            }.hash()
            val proof = record(0)
            fun context(bytes: Int) = tool.call(buildJsonObject {
                put("project","lab")
                put("proof",proof)
                put("budgetBytes",bytes)
            },true).jsonObject
            fun failure(bytes: Int): JsonObject {
                val error = assertThrows(HarnessFailure::class.java) { context(bytes) }
                assertEquals(Code.RESOURCE_LIMIT,error.code)
                val details = error.details!!
                assertEquals(JsonPrimitive(false),details["accepted"])
                assertEquals(JsonPrimitive("TIMEOUT"),details.getValue("statuses").jsonObject["check"])
                assertEquals(JsonPrimitive(proof),details["proof"])
                assertEquals(JsonPrimitive(bytes),details["budgetBytes"])
                assertEquals(buildJsonObject {
                    put("project","lab")
                    put("operation","proofs")
                    put("revision",revision.hash())
                    put("rejectedOnly",true)
                },details["review"])
                return details
            }
            val small = failure(512)
            assertEquals(JsonPrimitive(tech.blob.hash),small["artifact"])
            assertEquals(JsonPrimitive(513),small["bytes"])
            val rejected = (1..31).map(::record).toMutableSet()
            val summary = context(131072).getValue("otherRejectedProofs").jsonArray
            assertEquals(rejected,summary.map { it.jsonObject.getValue("proof").jsonPrimitive.content }.toSet())
            rejected += record(32)
            val crowded = failure(131072)
            assertEquals(JsonPrimitive(true),crowded["reviewRequired"])
            assertEquals(rejected,crowded.getValue("otherRejectedProofs").jsonArray.map { it.jsonPrimitive.content }.toSet())
            rejected += record(33)
            val page = repo.proofPage("lab",revision.hash(),null,true,100)
            assertEquals(rejected+proof,page.entries.map { it.proof }.toSet())
            assertEquals(JsonPrimitive(true),failure(131072)["reviewRequired"])
        }
    }
}
