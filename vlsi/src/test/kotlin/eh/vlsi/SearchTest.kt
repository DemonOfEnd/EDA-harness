package eh.vlsi

import eh.kernel.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SearchTest {
    private val base = Intent("cell", Gate.INV)
    private fun plan(budget: Int = 6, patience: Int = 6) =
        ExperimentIR(sha256("base"),budget,17,Objective.DELAY,Bounds(maxPowerUw=20),patience,true)

    private fun trial(spec: Intent, values: Ppa?) =
        MeasuredDesign(spec, if (spec == base) sha256("base") else Canonical.hash(spec), sha256("proof"), values)

    @Test fun constraintsAndFrontier() {
        val search = Search(base, plan())
        val sequence = listOf(Ppa(10.0,12.0,10.0), null, Ppa(1.0,21.0,2.0), Ppa(5.0,18.0,8.0),
            Ppa(7.0,10.0,7.0), Ppa(8.0,14.0,14.0))
        for (metrics in sequence) search.accept(trial(search.next()!!,metrics))
        val r = search.report(emptyMap())
        assertEquals(listOf(3,4), r.pareto)
        assertEquals(3, r.selected)
        assertEquals(50.0,r.trials[3].improvementPercent["delay"])
        assertEquals(listOf("verification"),r.trials[1].excludedBy)
        assertEquals(listOf("maxPowerUw"),r.trials[2].excludedBy)
        assertTrue(r.sensitivity.isNotEmpty())
        assertEquals("budget",r.stop)
        assertNull(search.next())
    }

    @Test fun repeatabilityEarlyStopAndExplicitSweep() {
        val a = Search(base,plan(patience=2))
        val b = Search(base,plan(patience=2))
        repeat(3) {
            assertEquals(a.next(),b.next())
            val m = trial(a.next()!!,Ppa(5.0,10.0,6.0))
            a.accept(m)
            b.accept(m)
        }
        assertNull(a.next())
        assertEquals("early-stop", a.stop())
        assertThrows(HarnessFailure::class.java) { Search(base,plan().copy(sweep=listOf(SweepPoint(3,6)))) }
        val s = Search(base,plan().copy(sweep=listOf(SweepPoint(1,2),SweepPoint(3,4))))
        s.accept(trial(base,Ppa(4.0,22.0,2.0)))
        assertEquals(1,s.next()!!.nWidth)
        s.accept(trial(s.next()!!,null))
        s.accept(trial(s.next()!!,Ppa(1.0,23.0,4.0)))
        assertNull(s.report(emptyMap()).selected)
        assertTrue(s.report(emptyMap()).pareto.isEmpty())
        assertEquals("sweep-complete",s.stop())
    }
}
