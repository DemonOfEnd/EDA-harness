package eh.kernel

import io.kotest.property.Arb
import io.kotest.property.arbitrary.*
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ContractsTest {
    @Test fun canonicalOrder(): Unit = runBlocking {
        checkAll(300, Arb.list(Arb.int(), 1..100)) { values ->
            val m = values.associate { "k$it" to JsonPrimitive(it) }
            val reversed = JsonObject(m.toList().reversed().toMap())
            assertEquals(Canonical.hash(JsonObject(m)), Canonical.hash(reversed))
            val txt = Canonical.render(reversed)
            assertEquals(txt, Canonical.render(Canonical.codec.parseToJsonElement(txt)))
        }
    }

    @Test fun exactDecimalSemantics() {
        assertEquals("[1,1,1,0,0.001]", Canonical.render(Canonical.codec.parseToJsonElement("[1,1e0,1.00,-0,1e-3]")))
        assertThrows(HarnessFailure::class.java) { Canonical.render(JsonPrimitive(Double.NaN)) }
        assertThrows(HarnessFailure::class.java) { Canonical.render(Canonical.codec.parseToJsonElement("1e9999")) }
        assertThrows(HarnessFailure::class.java) { Canonical.render(JsonPrimitive("\uD800")) }
    }

    @Test fun invalidObjects() {
        assertThrows(HarnessFailure::class.java) { Blob("../project", 0) }
        assertThrows(HarnessFailure::class.java) { Graph(listOf(Vertex("x", "cell", "x")), listOf(Edge("x", "contains", "y"))) }
        assertThrows(HarnessFailure::class.java) { Policy(Mode.SIGN_OFF, emptyList()) }
        assertThrows(HarnessFailure::class.java) { Check("drc", Outcome.PASS, "tool", "1", buildJsonObject {}) }
        val empty = Artifact("log", Blob(sha256(""), 0), "text/plain", "evidence")
        assertThrows(HarnessFailure::class.java) {
            Check("drc", Outcome.PASS, "tool", "1", buildJsonObject {}, artifacts=listOf(empty), observation="empty log")
        }
        assertThrows(HarnessFailure::class.java) { Transformation(listOf("a"), "b", "op", "1", Fidelity.PROJECTION, listOf("valid")) }
        assertThrows(HarnessFailure::class.java) { Quantity(Double.POSITIVE_INFINITY, "W") }
    }

    @Test fun canonicalPolicySurvivesScientificNotationButRejectsChangedTolerance() {
        val native = Artifact("source", Blob(sha256("in"), 2), "text/plain", "technology", true)
        val tech = Technology("demo", "1", native.blob.hash)
        val rev = Revision("p", null, "example", tech, listOf(native), emptyList())
        fun policy(delta: Double) = Policy(Mode.STANDARD,listOf("numeric"),buildJsonObject { put("tolerance",delta) })
        val original = policy(1e-8)
        val result = Check("numeric",Outcome.PASS,"reference","1",buildJsonObject {},
            artifacts=listOf(native),observation="checked")
        val evidence = Evidence(rev.hash(),mapOf(native.name to native.blob.hash),tech,original,original.hash(),listOf(result))
        val decoded = Canonical.parse<Evidence>(Canonical.text(evidence))
        decoded.validate(rev,original)
        assertThrows(HarnessFailure::class.java) { decoded.validate(rev,policy(Math.nextUp(1e-8))) }
    }

    @Test fun evidenceBindsPolicyAndContent() {
        val native = Artifact("source", Blob(sha256("in"), 2), "text/plain", "technology", true)
        val tech = Technology("demo", "1", native.blob.hash)
        val rev = Revision("p", null, "example", tech, listOf(native), emptyList())
        val policy = Policy(Mode.STANDARD, listOf("test"))
        for (status in Outcome.entries) {
            val check = Check("test", status, "engine", "1", buildJsonObject {},
                if (status == Outcome.PASS) emptyList() else listOf(Diagnostic("failure","No proof",Severity.ERROR)),
                listOf(native), observation = "2 inputs compared")
            val proof = Evidence(rev.hash(), mapOf("source" to native.blob.hash), tech, policy, policy.hash(), listOf(check))
            assertEquals(status == Outcome.PASS, proof.accepted())
            proof.validate(rev, policy)
            assertThrows(HarnessFailure::class.java) { proof.validate(rev.copy(project = "q"), policy) }
            assertThrows(HarnessFailure::class.java) { proof.validate(rev, policy.copy(mode = Mode.SIGN_OFF)) }
            assertThrows(HarnessFailure::class.java) { proof.copy(checks = emptyList()) }
            assertEquals(proof, Canonical.parse<Evidence>(Canonical.text(proof)))
        }
    }
}
