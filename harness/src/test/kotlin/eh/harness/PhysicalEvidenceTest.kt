package eh.harness

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Small hand-routed example of the same EH-Tutorial/1 chain, independent of OpenROAD placement. */
class PhysicalEvidenceTest {
    private val def = """
        VERSION 5.8 ;
        DESIGN chain ;
        UNITS DISTANCE MICRONS 1000 ;
        DIEAREA ( 0 0 ) ( 40000 40000 ) ;
        COMPONENTS 4 ;
        - x0 EHINV + PLACED ( 4000 4000 ) N ;
        - x1 EHINV + PLACED ( 6000 4000 ) N ;
        - x2 EHINV + PLACED ( 8000 4000 ) N ;
        - x3 EHINV + PLACED ( 10000 4000 ) N ;
        END COMPONENTS
        PINS 2 ;
        - A + NET A + DIRECTION INPUT + USE SIGNAL + PORT + LAYER metal2 ( -70 -70 ) ( 70 70 ) + PLACED ( 4400 70 ) N ;
        - Y + NET Y + DIRECTION OUTPUT + USE SIGNAL + PORT + LAYER metal2 ( -70 -70 ) ( 70 70 ) + PLACED ( 11600 70 ) N ;
        END PINS
        NETS 5 ;
        - A ( PIN A ) ( x0 A ) + USE SIGNAL + ROUTED metal2 ( 4400 70 0 ) ( * 6000 )
          NEW metal1 ( 4400 6000 ) V12 ;
        - Y ( PIN Y ) ( x3 Y ) + USE SIGNAL + ROUTED metal2 ( 11600 70 0 ) ( * 6000 )
          NEW metal1 ( 11600 6000 ) V12 ;
        - stage0 ( x0 Y ) ( x1 A ) + USE SIGNAL + ROUTED metal1 ( 5600 6000 ) ( 6400 * ) ;
        - stage1 ( x1 Y ) ( x2 A ) + USE SIGNAL + ROUTED metal1 ( 7600 6000 ) ( 8400 * ) ;
        - stage2 ( x2 Y ) ( x3 A ) + USE SIGNAL + ROUTED metal1 ( 9600 6000 ) ( 10400 * ) ;
        END NETS
        END DESIGN
    """.trimIndent()
    private val guide = listOf("A","Y","stage0","stage1","stage2").joinToString("\n") {
        "$it\n(\n0 0 40000 40000 metal1\n0 0 40000 40000 metal2\n)"
    }

    @Test fun physicalMetalMustReachEveryNamedTerminalAndNoOtherNet() {
        assertTrue(TutorialLayout.valid(def,guide))
        for ((from,to) in listOf(
            "( 6400 * )" to "( 6000 * )", // A missing connection with the correct terminal list.
            "( 6400 * )" to "( 7800 * )", // Contacts the output of x1 as well.
            "( 6400 * )" to "( 6400 * ) NEW metal1 ( 9000 12000 ) ( 9900 * )",
            "( 6400 * )" to "( 6400 6100 )",
            "( 6400 * )" to "( 6400 * ) unparsed",
            "metal1 ( 5600" to "metal2 ( 5600",
            "NEW metal1 ( 4400 6000 ) V12" to "",
            "V12" to "V23",
            "x2 EHINV" to "x1 EHINV",
            "8000 4000" to "6000 4000",
            "4000 4000 ) N" to "4000 4000 ) FN",
            "x1 A" to "x0 A",
            "PIN A" to "PIN Y",
            "4400 70 ) N" to "5000 70 ) N",
            "MICRONS 1000" to "MICRONS 2000",
            "END NETS" to "",
            "END DESIGN" to "END DESIGN\nNETS 0 ;"
        )) {
            assertNotEquals(def,def.replace(from,to))
            assertFalse(TutorialLayout.valid(def.replace(from,to),guide),from)
        }
        for (invalid in listOf("", "routed", guide.replace("stage1","stage0"),guide.replace("metal2","metal4"),
                guide.replace("40000 40000","1000 500"),guide.replace("0 0 40000","50000 0 40000"))) {
            assertFalse(TutorialLayout.valid(def,invalid))
        }
    }

    private val sta = """
        Startpoint: A (input port clocked by reference)
        Endpoint: Y (output port clocked by reference)
        Path Group: reference
        Path Type: max
        Delay Time Description
        0.000000 0.000000 clock reference (rise edge)
        0.000000 0.000000 clock network delay (ideal)
        0.100000 0.100000 ^ input external delay
        0.000000 0.100000 ^ A (in)
        0.072000 0.172000 v x0/Y (EHINV)
        0.070000 0.242000 ^ x1/Y (EHINV)
        0.072000 0.314000 v x2/Y (EHINV)
        0.070000 0.384000 ^ x3/Y (EHINV)
        0.000000 0.384000 ^ Y (out)
        0.384000 data arrival time
        1.000000 1.000000 clock reference (rise edge)
        0.000000 1.000000 clock network delay (ideal)
        0.000000 1.000000 clock reconvergence pessimism
        -0.100000 0.900000 output external delay
        0.900000 data required time
        0.900000 data required time
        -0.384000 data arrival time
        0.516000 slack (MET)
        worst slack max 0.516000
        EH_STA_COMPLETE
    """.trimIndent()

    @Test fun timingRequiresTheWholePathAndConsistentArithmetic() {
        val path = assertNotNullPath(sta,false)
        assertTrue(path.meetsBudget)
        assertEquals(.516,path.slack)
        val route = sta.replace("EH_STA_COMPLETE","EH_ROUTE_COMPLETE")
        assertTrue(assertNotNullPath(route,true).meetsBudget)
        assertNull(TutorialTiming.read(route,false))
        for ((from,to) in listOf(
            "x2/Y" to "x3/Y", "v x0/Y" to "^ x0/Y", "0.314000" to "0.310000",
            "0.072000" to "0.079000", "0.900000" to "0.910000", "0.516000" to "0.520000",
            "0.384000" to "0.344000", "0.516000" to "NaN", "MET" to "VIOLATED",
            "EH_STA_COMPLETE" to "EH_STA_COMPLETE\nERROR: failed", "Path Type: max" to "Path Type: min",
            "EH_STA_COMPLETE" to "EH_STA_COMPLETE\nEH_STA_COMPLETE",
            "worst slack max" to "worst slack max 0.516000\nworst slack max"
        )) assertNull(TutorialTiming.read(sta.replace(from,to),false),from)
        val slow = sta.replace("0.070000 0.384000","0.080000 0.394000")
            .replace("0.384000","0.394000").replace("0.516000","0.506000")
        assertFalse(assertNotNullPath(slow,false).meetsBudget)
    }

    private fun assertNotNullPath(log: String, routed: Boolean): TutorialTiming.Path {
        val value = TutorialTiming.read(log,routed)
        assertNotNull(value)
        return value!!
    }
}
