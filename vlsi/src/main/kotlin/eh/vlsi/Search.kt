package eh.vlsi

import eh.kernel.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.math.ln

@Serializable
enum class Objective { BALANCED, DELAY, POWER, AREA }

@Serializable
data class Bounds(val maxDelayPs: Int? = null, val maxPowerUw: Int? = null, val maxGateArea: Int? = null) {
    init { ensure(listOfNotNull(maxDelayPs, maxPowerUw, maxGateArea).all { it > 0 }) { "Limits must be positive" } }
    fun violations(p: Ppa): List<String> = buildList {
        if (maxDelayPs != null && p.delayPs > maxDelayPs) add("maxDelayPs")
        if (maxPowerUw != null && p.powerUw > maxPowerUw) add("maxPowerUw")
        if (maxGateArea != null && p.gateAreaLambda2 > maxGateArea) add("maxGateArea")
    }
}

@Serializable
data class Ppa(val delayPs: Double, val powerUw: Double, val gateAreaLambda2: Double) {
    init {
        ensure(listOf(delayPs, powerUw, gateAreaLambda2).all { it > 0 && it.isFinite() }) { "PPA needs finite positive measurements" }
    }
    fun dominates(other: Ppa): Boolean = this != other && delayPs <= other.delayPs && powerUw <= other.powerUw &&
        gateAreaLambda2 <= other.gateAreaLambda2

    fun score(reference: Ppa, objective: Objective): Double {
        val delay = delayPs / reference.delayPs
        val power = powerUw / reference.powerUw
        val area = gateAreaLambda2 / reference.gateAreaLambda2
        return when (objective) {
            Objective.DELAY -> delay
            Objective.POWER -> power
            Objective.AREA -> area
            Objective.BALANCED -> (ln(delay) + ln(power) + ln(area)) / 3.0
        }
    }

    /** Positive numbers mean improvement. The denominator is always the measured, pinned baseline. */
    fun improvement(reference: Ppa) = mapOf(
        "delay" to 100 * (1 - delayPs / reference.delayPs),
        "power" to 100 * (1 - powerUw / reference.powerUw),
        "gateArea" to 100 * (1 - gateAreaLambda2 / reference.gateAreaLambda2)
    )

    companion object {
        fun from(ev: Evidence, candidate: Revision): Ppa? {
            ev.validate(candidate, VlsiPolicies.forRevision(candidate, Mode.RESEARCH))
            if (!ev.accepted()) return null
            fun measure(check: String, key: String, unit: String): Double {
                val value = ev.checks.single { it.name == check }.measurements[key]
                ensure(value?.unit == unit, Code.INTEGRITY) { "Missing or incompatible $check.$key" }
                return value!!.value
            }
            return Ppa(measure("pvt","delay","ps"), measure("pvt","averagePower","uW"), measure("area","gateArea","lambda^2"))
        }
    }
}

@Serializable
data class SweepPoint(val nWidth: Int, val pWidth: Int, val topology: Topology? = null) {
    fun apply(base: Intent) = base.copy(nWidth = nWidth, pWidth = pWidth, topology = topology ?: base.topology)
}

@Serializable
data class ExperimentIR(
    val baseline: String, val budget: Int, val seed: Int, val objective: Objective,
    val bounds: Bounds, val patience: Int, val alternatives: Boolean, val sweep: List<SweepPoint> = emptyList(),
    val algorithm: String = "width-search-1", val schema: Int = SCHEMA
) {
    init {
        validHash(baseline)
        ensure(schema == SCHEMA && algorithm == "width-search-1" && budget in 2..64 && seed >= 0 &&
            patience in 1..64 && sweep.size < budget && sweep.distinct().size == sweep.size) { "Invalid experiment plan" }
    }
}

@Serializable
data class MeasuredDesign(val intent: Intent, val revision: String, val proof: String, val metrics: Ppa?) {
    init { validHash(revision); validHash(proof) }
}

@Serializable
data class Trial(
    val measurement: MeasuredDesign,
    val excludedBy: List<String>,
    val improvementPercent: Map<String, Double>,
    val score: Double?
) {
    fun eligible() = excludedBy.isEmpty() && measurement.metrics != null && score != null
}

@Serializable
data class SearchReport(
    val plan: ExperimentIR, val environment: Map<String, String>, val trials: List<Trial>, val pareto: List<Int>,
    val selected: Int?, val sensitivity: Map<String, Map<String, Double>>, val stop: String,
    val objectiveInputs: String = "max observed PVT delay (ps), max mean PVT supply power (uW), gate area (lambda^2)"
)

/** All state is reconstructible by iterating the same sequence against verified content-addressed samples. */
class Search(private val base: Intent, private val plan: ExperimentIR, private val legacyFlat: Boolean = false) {
    private val tested = linkedMapOf<Intent, Trial>()
    private val invalidGeometry = mutableSetOf<Intent>()
    fun skipGeometry(intent: Intent) {
        ensure(intent == next() && intent != base) { "Unexpected physical variant" }
        invalidGeometry += intent
    }
    private val fixed = if (plan.sweep.isEmpty()) initial() else plan.sweep.map { it.apply(base) }
    private var stagnant = 0

    init {
        ensure(!legacyFlat || !base.hierarchical,Code.INTEGRITY) { "Legacy measurements must be flat" }
        ensure(fixed.distinct().size == fixed.size && base !in fixed) { "Sweep duplicates the reference or another point" }
    }

    private fun neighbors(spec: Intent): List<Intent> {
        val stepN = maxOf(1, spec.nWidth / 4)
        val stepP = maxOf(1, spec.pWidth / 4)
        return buildList {
            for (sign in listOf(-1,1)) {
                if (spec.nWidth + sign * stepN in 1..10000) add(spec.copy(nWidth = spec.nWidth + sign * stepN))
                if (spec.pWidth + sign * stepP in 1..10000) add(spec.copy(pWidth = spec.pWidth + sign * stepP))
            }
        }.sortedBy {
            val identity = if (!legacyFlat) Canonical.hash(it)
                else Canonical.hash(JsonObject(Canonical.codec.encodeToJsonElement(it).jsonObject - "hierarchical"))
            sha256("${plan.seed}/$identity")
        }
    }

    private fun initial(): List<Intent> {
        val alternatives = if (plan.alternatives && base.gate in setOf(Gate.XOR2, Gate.XNOR2, Gate.HALF_ADDER, Gate.FULL_ADDER))
            Topology.entries.filter { it != base.topology }.map { base.copy(topology = it) } else emptyList()
        return alternatives + neighbors(base)
    }

    private fun best(): Trial? = tested.values.filter { it.eligible() }.minByOrNull { it.score!! }

    fun stop(): String? = when {
        tested.size >= plan.budget -> "budget"
        plan.sweep.isNotEmpty() && tested.size == fixed.size + 1 -> "sweep-complete"
        plan.sweep.isEmpty() && stagnant >= plan.patience && best() != null -> "early-stop"
        else -> null
    }

    fun next(): Intent? {
        if (tested.isEmpty()) return base
        if (stop() != null) return null
        fixed.firstOrNull { it !in tested && it !in invalidGeometry }?.let { return it }
        if (plan.sweep.isNotEmpty()) return null
        val ranked = tested.values.sortedWith(compareBy<Trial> { it.excludedBy.size }.thenBy { it.score ?: Double.MAX_VALUE })
        for (t in ranked) {
            if (t.measurement.metrics == null) continue
            val center = t.measurement.intent
            // Common-mode changes preserve the p:n ratio approximately and often balance both delay arcs.
            for (sign in listOf(-1,1)) {
                val n = center.nWidth + sign
                val p = kotlin.math.round(n.toDouble() * center.pWidth / center.nWidth).toInt()
                if (n in 1..10000 && p in 1..10000) {
                    val point = center.copy(nWidth = n, pWidth = p)
                    if (point !in tested && point !in invalidGeometry) return point
                }
            }
            neighbors(center).firstOrNull { it !in tested && it !in invalidGeometry }?.let { return it }
        }
        return null
    }

    fun accept(measurement: MeasuredDesign) {
        ensure(measurement.intent == next(), Code.INTEGRITY) { "Experiment order changed" }
        val metrics = measurement.metrics
        if (tested.isEmpty()) ensure(measurement.revision == plan.baseline && metrics != null, Code.VERIFICATION_FAILED) {
            "Baseline must be independently verified"
        }
        val baseline = tested[base]?.measurement?.metrics ?: metrics!!
        val old = best()?.score
        val trial = Trial(measurement, metrics?.let(plan.bounds::violations) ?: listOf("verification"),
            metrics?.improvement(baseline).orEmpty(), metrics?.score(baseline, plan.objective))
        tested[measurement.intent] = trial
        stagnant = if (old == null || best()!!.score!! < old - 1e-10) 0 else stagnant + 1
    }

    fun report(environment: Map<String, String>): SearchReport {
        val trials = tested.values.toList()
        ensure(trials.isNotEmpty()) { "No measurements" }
        val feasible = trials.indices.filter { trials[it].eligible() }
        val frontier = feasible.filter { i ->
            feasible.none { j -> trials[j].measurement.metrics!!.dominates(trials[i].measurement.metrics!!) }
        }
        val selected = frontier.minByOrNull { trials[it].score!! }
        val sensitivity = sortedMapOf<String, Map<String, Double>>()
        val reference = trials.first().measurement.metrics!!
        for ((spec, t) in tested) {
            if (spec.topology != base.topology || t.measurement.metrics == null) continue
            val dn = spec.nWidth - base.nWidth
            val dp = spec.pWidth - base.pWidth
            if ((dn == 0) == (dp == 0)) continue
            val label = if (dn == 0) "pWidth" else "nWidth"
            val step = dn + dp
            val v = t.measurement.metrics
            sensitivity["$label/$step"] = mapOf("delayPsPerLambda" to (v.delayPs - reference.delayPs)/step,
                "powerUwPerLambda" to (v.powerUw - reference.powerUw)/step,
                "gateAreaLambda2PerLambda" to (v.gateAreaLambda2 - reference.gateAreaLambda2)/step)
        }
        return SearchReport(plan, environment, trials, frontier, selected, sensitivity, stop() ?: "neighborhood-exhausted")
    }
}
