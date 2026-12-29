package architecture

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A number that stands in for something the BIN does not give has to be a named default, so the coverage list can
 * show it. This reads the sources where the simulated ECU looks its maps up and refuses a bare number there.
 */
class SimulatorDefaultsGuardTest {

    private val bareDefault = Regex("""(\?:|\bdefault\s*=)\s*-?\d""")
    /** A share of another value standing in for one, as `q1 * 0.5` does. */
    private val bareShare = Regex("""\*\s*0\.\d|\b0\.\d+\s*\*""")

    private fun linesOf(path: String, from: String? = null, to: String? = null): List<String> {
        val text = File(path).readText().replace("\r\n", "\n")
        val start = from?.let { text.indexOf(it) } ?: 0
        val end = to?.let { text.indexOf(it, start + 1) } ?: text.length
        assertTrue(start >= 0 && end > start, "$path no longer holds the part between '$from' and '$to'")
        return text.substring(start, end).lines().map { it.substringBefore("//") }
    }

    private val controllers by lazy {
        mapOf(
            "Me7StyleSimulatorAdapter" to linesOf(
                "core/src/main/kotlin/ecu/shared/Me7StyleSimulatorAdapter.kt",
                from = "override fun computeClosedLoopPidStep", to = "companion object"
            ),
            "Med9Module" to linesOf("ecu-med9/src/main/kotlin/ecu/med9/Med9Module.kt"),
            "Med17 boost controller" to linesOf(
                "ecu-med17/src/main/kotlin/ecu/med17/Med17SimulatorAdapter.kt",
                from = "fun computeClosedLoopPidStep", to = "override fun"
            ),
            "simulator boost threshold" to linesOf(
                "core/src/main/kotlin/domain/model/simulator/plant/ClosedLoopEngineSimulator.kt",
                from = "val defaultThreshold =", to = "val maxWgdcPct"
            ),
            "simulator I-term limit" to linesOf(
                "core/src/main/kotlin/domain/model/simulator/plant/ClosedLoopEngineSimulator.kt",
                from = "// The I-term may go", to = "// ── Metrics & Takeaways"
            )
        )
    }

    private fun matching(pattern: Regex, scanned: Map<String, List<String>>) =
        scanned.flatMap { (name, lines) -> lines.filter { pattern.containsMatchIn(it) }.map { "$name: ${it.trim()}" } }

    @Test
    fun `no unnamed default where the simulated ECU reads its inputs`() {
        val adapter = "Me7StyleSimulatorAdapter file" to linesOf("core/src/main/kotlin/ecu/shared/Me7StyleSimulatorAdapter.kt")
        assertEquals(emptyList(), matching(bareDefault, controllers + adapter))
    }

    @Test
    fun `no unnamed share of a gain or limit in a boost controller`() {
        assertEquals(emptyList(), matching(bareShare, controllers))
    }
}
