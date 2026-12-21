package eh.harness

import eh.kernel.Outcome
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RtlTraceTest {
    private val zeros = "0".repeat(64)
    private val one = "1".padStart(64,'0')
    private val expected = listOf(zeros,one)
    private val log = "EH_SAMPLE 0 $zeros\nEH_SAMPLE 1 $one\nEH_COMPLETE 2\n"
    private val stimulus = listOf("1 " + "0".repeat(32),"0 " + "a".padStart(32,'0'))
    private val wave = "\$timescale\n\t1ps\n\$end\n\$scope module tb \$end\n" +
        "\$var wire 256 ! observed [255:0] \$end\n\$var reg 128 ? stimulus [127:0] \$end\n" +
        "\$var reg 1 : clk \$end\n\$var reg 1 # reset \$end\n\$upscope \$end\n\$enddefinitions \$end\n" +
        "#0\n0:\n1#\nb0 ?\nb0 !\n#5000\n1:\n#10000\n0:\n0#\nb1010 ?\nb1 !\n#15000\n1:\n#20000\n0:\n"

    @Test fun clockResetAndStimulusAreEvidenceToo() {
        for (invalid in listOf(
                wave.replace("#5000","#4000"),
                wave.replace("#5000\n1:","#5000\n0:"),
                wave.replace("#20000\n0:","#20000"),
                wave.replace("1#","0#"),
                wave.replace("1#","x#"),
                wave.replace("b1010 ?","b1011 ?"),
                wave.replace("b1010 ?","bx ?"),
                wave.replace("b1010 ?","b0 ?\nb1010 ?"),
                wave.replace("#5000\n1:","#5000\n1:\nb0 ?"),
                wave.replace("stimulus [127:0]","stimulus [63:0]"),
                wave.replace("1 : clk","1 # clk"),
                wave.replace("module tb","module other"),
                wave.replace("b0 !","b0 %"),
                wave.replace("b0 !","b01 !\nb0 !"),
                wave.replace("#0\n0:","#0\n0:\n#0\n0:"),
                wave.replace("#20000\n0:","#20000\n0:\nb10 !")
        )) assertEquals(Outcome.ERROR,RtlTrace.verify(stimulus,expected,log,invalid).status)
    }

    @Test fun samplesRequireCompleteEvidence() {
        assertEquals(Outcome.PASS,RtlTrace.verify(stimulus,expected,log,wave).status)
        for (invalid in listOf("",log+log,log.substringBefore("EH_COMPLETE"),log.replace("SAMPLE 0","SAMPLE 1"),
                log.replace("COMPLETE 2","COMPLETE 1"),log.replace("SAMPLE 1","SAMPLE 2"),log.replace(one,"1"))) {
            assertEquals(Outcome.ERROR,RtlTrace.verify(stimulus,expected,invalid,wave).status)
        }
        for (invalid in listOf("",wave.replace("1ps","10ps"),wave.replace("observed","other"),
                wave.replace("#20000","#14000"),wave.replace("b1 !","b0 !"),wave.replace("#10000","#17000"))) {
            assertEquals(Outcome.ERROR,RtlTrace.verify(stimulus,expected,log,invalid).status)
        }
        assertEquals(Outcome.FAIL,RtlTrace.verify(stimulus,listOf(one,one),log,wave).status)
        assertEquals(Outcome.FAIL,RtlTrace.verify(stimulus,expected,log.replace(one,"x".repeat(64)),wave.replace("b1 !","bx !")).status)
    }

    @Test fun malformedRunsCannotMasqueradeAsCounterexamples() {
        val sample = "0".repeat(62)+"XZ"
        val unknown = wave.replace("b1 !","b00x1100z !")
        val mixed = log.replace(one,sample)
        assertEquals(Outcome.FAIL,RtlTrace.verify(stimulus,expected,mixed,unknown).status)
        for (bad in listOf(unknown.substringBefore("#20000"),unknown.replace("100z","1000"))) {
            assertEquals(Outcome.ERROR,RtlTrace.verify(stimulus,expected,mixed,bad).status)
        }
        assertEquals(Outcome.ERROR,RtlTrace.verify(stimulus,expected,mixed.replace("XZ","xz"),unknown).status)
        assertEquals(Outcome.ERROR,RtlTrace.verify(stimulus.drop(1),expected,log,wave).status)
        assertEquals(Outcome.ERROR,RtlTrace.verify(stimulus.reversed(),expected,log,wave).status)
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
