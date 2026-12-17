package eh.thermal

import eh.kernel.*
import java.math.BigDecimal
import java.math.MathContext
import kotlin.math.abs

/** Independently assembled absolute-temperature equations, DECIMAL128 Gaussian elimination with pivoting. */
internal object ThermalReference {
    private val math = MathContext.DECIMAL128
    private fun decimal(value: Double) = BigDecimal.valueOf(value)

    fun solve(network: Network, stressed: Boolean, check: () -> Unit): Map<String,Double> {
        val names = network.nodes.map { it.id }
        val n = names.size
        val scale = if (stressed) BigDecimal("1.10") else BigDecimal.ONE
        val ambient = decimal(network.ambientK) + if (stressed) BigDecimal("5") else BigDecimal.ZERO
        fun conductance(resistance: Double) = BigDecimal.ONE.divide(decimal(resistance)*scale,math)
        val rows = network.nodes.mapIndexed { i,node ->
            val row = Array(n+1) { BigDecimal.ZERO }
            row[n] = decimal(node.powerW)*scale
            node.sinkKPerW?.let {
                val g = conductance(it)
                row[i] += g
                row[n] += g*ambient
            }
            for (link in network.links) {
                val peer = when (node.id) {
                    link.a -> link.b
                    link.b -> link.a
                    else -> continue
                }
                val g = conductance(link.resistanceKPerW)
                row[names.indexOf(peer)] -= g
                row[i] += g
            }
            row
        }.toMutableList()
        for (col in 0 until n) {
            check()
            val pivot = (col until n).maxBy { rows[it][col].abs() }
            java.util.Collections.swap(rows,col,pivot)
            val top = rows[col]
            ensure(top[col].signum() != 0,Code.ENGINE_ERROR) { "Singular reference problem" }
            for (r in col+1 until n) {
                val row = rows[r]
                if (row[col].signum() == 0) continue
                val factor = row[col].divide(top[col],math)
                for (j in col..n) row[j] = row[j].subtract(factor.multiply(top[j],math),math)
            }
        }
        val result = Array(n) { BigDecimal.ZERO }
        for (i in n-1 downTo 0) {
            var rhs = rows[i][n]
            for (k in i+1 until n) rhs = rhs.subtract(rows[i][k].multiply(result[k],math),math)
            result[i] = rhs.divide(rows[i][i],math)
        }
        return names.zip(result.map { it.toDouble() }).toMap()
    }

    /** Local and global power residuals, assembled directly from temperature drops. */
    fun balance(input: Network, result: Solution): Map<String,Double> {
        val t = result.temperatureK
        val power = input.nodes.associate { it.id to it.powerW }.toMutableMap()
        var ambient = 0.0
        for (node in input.nodes) {
            val flow = node.sinkKPerW?.let { (t.getValue(node.id)-input.ambientK)/it } ?: 0.0
            power[node.id] = node.powerW - flow
            ambient += flow
        }
        for (link in input.links) {
            val flow = (t.getValue(link.a)-t.getValue(link.b))/link.resistanceKPerW
            power[link.a] = power.getValue(link.a)-flow
            power[link.b] = power.getValue(link.b)+flow
        }
        val generated = input.nodes.sumOf { it.powerW }
        return mapOf("maxResidualW" to power.values.maxOf { abs(it) },
            "netResidualW" to abs(generated-ambient),"inputW" to generated,"rejectedToAmbientW" to ambient)
    }
}
