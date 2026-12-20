package eh.vlsi

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SwitchTraceTest {
    private val log = listOf("EH_ROW 0 1", "EH_ROW 1 0", "EH_DONE")
    private val trace = listOf(
        "\$timescale", "  1s", "\$end",
        "\$scope module tb \$end", "\$var wire 1 ! o [0:0] \$end", "\$var reg 1 ? i [0:0] \$end",
        "\$scope module dut \$end", "\$var wire 1 ! o [0:0] \$end", "\$upscope \$end", "\$upscope \$end",
        "\$enddefinitions \$end", "#0", "\$dumpvars", "1!", "0?", "\$end", "#10", "0!", "1?", "#20"
    ).joinToString("\n")

    @Test fun preservesEngineeringFailuresAndRejectsInconsistentReports() {
        assertEquals(emptyList<String>(), Digital.checkTrace(Gate.INV, log, trace))
        for (error in "xz0") {
            val rows = listOf("EH_ROW 0 $error", "EH_ROW 1 0", "EH_DONE")
            val wave = trace.replace("1!", "$error!")
            assertEquals(1, Digital.checkTrace(Gate.INV, rows, wave)!!.size)
            assertNull(Digital.checkTrace(Gate.INV, log, wave))
            assertNull(Digital.checkTrace(Gate.INV, rows, trace))
        }
        for (bad in listOf("", "trace", trace.substringBefore("#20"), trace + "\n#30",
            trace.replace("#10", "#11"), trace.replace("#10", "#0"), trace.replace("#0", "#1"),
            trace.replace("0?", "1?"), trace.replace("0?", "x?"), trace.replace("0!", ""),
            trace.replace("0!", "b10 !"), trace.replace("0!", "qh!"), trace.replace("0!", "q!"),
            trace.replace("reg 1 ?", "reg 2 ?"), trace.replace("reg 1 ?", "reg 1 !"),
            trace.replace("reg 1 ?", "reg 1 !").replace("1?", "1!"),
            trace.replace("module tb", "module nested"), trace.replace("enddefinitions", "other"),
            trace.replace("\$enddefinitions \$end", "\$enddefinitions \$end\n\$enddefinitions \$end"),
            trace.replace(" o [0:0]", " spare [0:0]"), trace + "\n1!", trace + "\n#-1")) {
            assertNull(Digital.checkTrace(Gate.INV, log, bad), bad)
        }
        for (bad in listOf(log.dropLast(1), log + "EH_DONE", log.reversed(), listOf("EH_FOO") + log)) {
            assertNull(Digital.checkTrace(Gate.INV, bad, trace))
        }
    }

    @Test fun vectorAliasesShortWordsAndUnchangedSignals() {
        val vectors = listOf("EH_ROW 00 00", "EH_ROW 01 10", "EH_ROW 10 10", "EH_ROW 11 01", "EH_DONE")
        val multi = trace.substringBefore("#0").replace(" 1 ", " 2 ").replace("[0:0]", "[1:0]") +
            "#0\nb0 !\nb0 ?\n#10\nb1 ?\nb10 !\n#20\nb10 ?\n#30\nb11 ?\nb1 !\n#40\n"
        assertEquals(emptyList<String>(), Digital.checkTrace(Gate.HALF_ADDER, vectors, multi))
        assertNull(Digital.checkTrace(Gate.HALF_ADDER, vectors, multi.replace("b10 ?", "b1 ?")))
        val floating = vectors.toMutableList().apply { set(0,"EH_ROW 00 zz") }
        val mismatch = Digital.checkTrace(Gate.HALF_ADDER, floating, multi.replace("b0 !","bz !"))
        assertEquals(1, mismatch!!.size)
    }
}
