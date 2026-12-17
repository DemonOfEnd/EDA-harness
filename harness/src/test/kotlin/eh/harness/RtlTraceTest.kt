package eh.harness

import eh.kernel.Outcome
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RtlTraceTest {
    private val zeros = "0".repeat(64)
    private val one = "1".padStart(64,'0')
    private val expected = listOf(zeros,one)
    private val log = "EH_SAMPLE 0 $zeros\nEH_SAMPLE 1 $one\nEH_COMPLETE 2\n"
    private val wave = "\$timescale\n\t1ps\n\$end\n\$var wire 256 ! observed [255:0] \$end\n" +
        "\$enddefinitions \$end\n#0\nb0 !\n#10000\nb1 !\n#20000\n"

    @Test fun samplesRequireCompleteEvidence() {
        assertEquals(Outcome.PASS,RtlTrace.verify(expected,log,wave).status)
        for (invalid in listOf("",log+log,log.substringBefore("EH_COMPLETE"),log.replace("SAMPLE 0","SAMPLE 1"),
                log.replace("COMPLETE 2","COMPLETE 1"),log.replace("SAMPLE 1","SAMPLE 2"),log.replace(one,"1"))) {
            assertEquals(Outcome.ERROR,RtlTrace.verify(expected,invalid,wave).status)
        }
        for (invalid in listOf("",wave.replace("1ps","10ps"),wave.replace("observed","other"),
                wave.replace("#20000","#14000"),wave.replace("b1 !","b0 !"),wave.replace("#10000","#17000"))) {
            assertEquals(Outcome.ERROR,RtlTrace.verify(expected,log,invalid).status)
        }
        assertEquals(Outcome.FAIL,RtlTrace.verify(listOf(one,one),log,wave).status)
        assertEquals(Outcome.FAIL,RtlTrace.verify(expected,log.replace(one,"x".repeat(64)),wave.replace("b1 !","bx !")).status)
    }

    @Test fun restrictGeneratedNetlistAndStatistics() {
        val valid = "/* generated */\nmodule top(a,b); assign b = a; endmodule"
        assertTrue(RtlBenchmark.validNetlist(valid))
        for (token in listOf("$"+"display", "`include", "initial", "module", "task", "\"foo\"")) {
            assertFalse(RtlBenchmark.validNetlist(valid.replace("assign",token)))
        }
        val stats = """{"modules":{"\\top":{"num_ports":4,"num_port_bits":386,"num_processes":0,"num_memories":0,"num_cells":8,"num_cells_by_type":{"a":3,"b":5}}}}"""
        assertEquals(8,RtlBenchmark.statistics(stats))
        assertNull(RtlBenchmark.statistics(stats.replace(":8",":7")))
        assertNull(RtlBenchmark.statistics(stats.replace(":0",":1")))
        assertNull(RtlBenchmark.statistics("{}"))
    }
}
