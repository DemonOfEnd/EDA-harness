package eh.vlsi

import eh.kernel.Outcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SatEvidenceTest {
    private val succeeded = "SAT proof finished - no model found: SUCCESS!\n"
    private val failed = "ERROR: Called with -verify and proof did fail!\nSAT proof finished - model found: FAIL!\n"
    private val witness = """{ "signal": [
        {"name":"mismatch","wave":"14"},
        {"name":"logic_fault","wave":"04"},
        {"name":"i","wave":"=4","data":["01",""]},
        {"name":"drive_fault","wave":"14"}
    ], "config":{"hscale":0.50} }"""

    @Test fun onlyUnambiguousProofCounts() {
        assertEquals(Outcome.PASS, SatEvidence.read(0, succeeded, null, 2).status)
        for (log in listOf("", "no model", succeeded + succeeded, succeeded + failed, succeeded + "ERROR: unexpected")) {
            assertEquals(Outcome.ERROR, SatEvidence.read(0, log, null, 2).status, log)
        }
        assertEquals(Outcome.ERROR, SatEvidence.read(1, succeeded, null, 2).status)
        assertEquals(Outcome.ERROR, SatEvidence.read(0, succeeded, witness, 2).status)
    }

    @Test fun onlyUnambiguousCounterexamplesCount() {
        val lost = SatEvidence.read(1, failed, witness, 2)
        assertEquals(Outcome.FAIL, lost.status)
        assertEquals("SAT counterexample i=01 drive_fault=1 logic_fault=0", lost.observation)
        val scalar = witness.replace(""""=4","data":["01",""]""", """"04"""")
        assertEquals(Outcome.FAIL, SatEvidence.read(1, failed, scalar, 1).status)
        val mismatch = witness.replace("04","14").replace("drive_fault\",\"wave\":\"14","drive_fault\",\"wave\":\"04")
        assertEquals(Outcome.FAIL, SatEvidence.read(1, failed, mismatch, 2).status)
        for (data in listOf(null, "", "{", "{}", scalar, witness.replace("01", "x1"), witness.replace("01", "001"),
            witness.replace("14", "04"), witness.replace("mismatch", "i"), witness.replace("drive_fault", "logic_fault"),
            witness.replace("drive_fault\",\"wave\":\"14", "drive_fault\",\"wave\":\"04"),
            witness.replace("mismatch\",\"wave\":\"14","mismatch\",\"wave\":\"04"))) {
            assertEquals(Outcome.ERROR, SatEvidence.read(1, failed, data, 2).status, data)
        }
        assertEquals(Outcome.ERROR, SatEvidence.read(0, failed, witness, 2).status)
        assertEquals(Outcome.ERROR, SatEvidence.read(1, failed + succeeded, witness, 2).status)
        assertEquals(Outcome.ERROR, SatEvidence.read(1, "proof did fail", witness, 2).status)
    }
}
