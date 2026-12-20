package eh.vlsi

import eh.kernel.Canonical
import eh.kernel.Outcome
import kotlinx.serialization.json.*

/** A single combinational SAT query has either a proof or a one-sample binary WaveJSON model. */
internal data class SatEvidence(val status: Outcome, val observation: String) {
    companion object {
        private const val PROVED = "SAT proof finished - no model found: SUCCESS!"
        private const val REFUTED = "SAT proof finished - model found: FAIL!"
        private const val EXPECTED_ERROR = "ERROR: Called with -verify and proof did fail!"
        private val inconclusive = SatEvidence(Outcome.ERROR, "Inconsistent SAT result or missing proof evidence")

        fun read(exit: Int, log: String, wave: String?, width: Int): SatEvidence {
            val lines = log.lineSequence().map { it.trim() }.toList()
            val conclusion = lines.singleOrNull { it.startsWith("SAT proof finished") } ?: return inconclusive
            val errors = lines.filter { it.startsWith("ERROR:") }
            if (exit == 0 && conclusion == PROVED && errors.isEmpty() && wave == null)
                return SatEvidence(Outcome.PASS, "SAT proved exclusive rail drive and the specified output function")
            if (exit != 1 || conclusion != REFUTED || errors != listOf(EXPECTED_ERROR) || wave == null)
                return inconclusive
            val bits = decode(wave, width) ?: return inconclusive
            val drive = bits.getValue("drive_fault")
            val logic = bits.getValue("logic_fault")
            if (bits["mismatch"] != "1" || (drive != "1" && logic != "1")) return inconclusive
            return SatEvidence(Outcome.FAIL, "SAT counterexample i=${bits.getValue("i")} drive_fault=$drive logic_fault=$logic")
        }

        private fun decode(wave: String, width: Int): Map<String,String>? {
            val doc = try { Canonical.codec.parseToJsonElement(wave) as? JsonObject }
                catch (_: IllegalArgumentException) { null } ?: return null
            val signals = doc["signal"] as? JsonArray ?: return null
            val expected = mapOf("i" to width, "drive_fault" to 1, "logic_fault" to 1, "mismatch" to 1)
            if (signals.size != expected.size) return null
            val result = mutableMapOf<String,String>()
            fun string(value: JsonElement?) = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            for (row in signals) {
                val signal = row as? JsonObject ?: return null
                val name = string(signal["name"]) ?: return null
                val n = expected[name] ?: return null
                val sample = when (val marker = string(signal["wave"])) {
                    "04", "14" -> if (n == 1 && "data" !in signal) marker.take(1) else return null
                    "=4" -> {
                        val values = signal["data"] as? JsonArray ?: return null
                        if (values.size != 2 || string(values[1]) != "") return null
                        string(values[0]) ?: return null
                    }
                    else -> return null
                }
                if (sample.length != n || sample.any { it !in "01" } || result.put(name, sample) != null) return null
            }
            return result
        }
    }
}
