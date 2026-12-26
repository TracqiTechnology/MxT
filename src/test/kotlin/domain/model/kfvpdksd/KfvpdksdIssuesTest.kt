package domain.model.kfvpdksd

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Domain tests for KFVPDKSD issues #292 (refusing PSPVDKUG >= 1.0), #293 (manual PSPVDKUG input
 * when absent from definitions), and #294 (refusing achieved pressure ratio above the ratio axis
 * maximum storable value before the Write button).
 */
class KfvpdksdIssuesTest {

    private fun pspvdkugPair(counts: Int): Pair<TableDefinition, Map3d> {
        val zAxis = AxisDefinition(
            id = "z",
            type = 0,
            address = 0x1BE42,
            indexCount = 1,
            sizeBits = 16,
            rowCount = 1,
            columnCount = 1,
            unit = "",
            equation = "0.000030517578125 * X",
            varId = "X",
            axisValues = emptyList(),
        )
        val def = TableDefinition(
            tableName = "PSPVDKUG",
            tableDescription = "Lower pressure ratio threshold",
            xAxis = null,
            yAxis = null,
            zAxis = zAxis,
        )
        val map = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(counts * Kfvpdksd.RATIO_PER_COUNT)))
        return def to map
    }

    @Test
    fun `readPspvdkug accepts 32767 and refuses 32768 and above (#292)`() {
        val belowOne = Kfvpdksd.readPspvdkug(listOf(pspvdkugPair(32767)))
        val found = assertIs<Kfvpdksd.Companion.Pspvdkug.Found>(belowOne)
        assertEquals(32767, found.counts)
        assertEquals(32766, Kfvpdksd.throttledCounts(found))

        val exactOne = Kfvpdksd.readPspvdkug(listOf(pspvdkugPair(Kfvpdksd.OPEN_COUNTS)))
        val exactErr = assertIs<Kfvpdksd.Companion.Pspvdkug.Unreadable>(exactOne)
        assertTrue("1.0" in exactErr.reason, "Expected refusal to mention 1.0: ${exactErr.reason}")

        val aboveOne = Kfvpdksd.readPspvdkug(listOf(pspvdkugPair(34406))) // ~1.05
        val aboveErr = assertIs<Kfvpdksd.Companion.Pspvdkug.Unreadable>(aboveOne)
        assertTrue("1.0" in aboveErr.reason, "Expected refusal to mention 1.0: ${aboveErr.reason}")
    }

    @Test
    fun `parseManualPspvdkug handles blank fallback, valid decimal and comma ratios, and invalid bounds (#293)`() {
        assertIs<Kfvpdksd.Companion.Pspvdkug.Missing>(Kfvpdksd.parseManualPspvdkug(""))
        assertIs<Kfvpdksd.Companion.Pspvdkug.Missing>(Kfvpdksd.parseManualPspvdkug("   "))
        assertEquals(Kfvpdksd.FR_THROTTLED_COUNTS, Kfvpdksd.throttledCounts(Kfvpdksd.parseManualPspvdkug("")))

        // 0.95 / (2/65536) = 31129.6 -> rounds to 31130 -> throttledCounts = 31129 (matches 551M stock 0x1BE42)
        val dot95 = assertIs<Kfvpdksd.Companion.Pspvdkug.Found>(Kfvpdksd.parseManualPspvdkug("0.95"))
        assertEquals(31130, dot95.counts)
        assertEquals(31129, Kfvpdksd.throttledCounts(dot95))

        // Comma decimal locale: 0.90 / (2/65536) = 29491.2 -> 29491 -> throttledCounts = 29490
        val comma90 = assertIs<Kfvpdksd.Companion.Pspvdkug.Found>(Kfvpdksd.parseManualPspvdkug("0,90"))
        assertEquals(29491, comma90.counts)
        assertEquals(29490, Kfvpdksd.throttledCounts(comma90))

        for (bad in listOf("1.0", "1.05", "0", "0.0", "-0.5", "abc", "NaN")) {
            assertIs<Kfvpdksd.Companion.Pspvdkug.Unreadable>(
                Kfvpdksd.parseManualPspvdkug(bad),
                "Expected '$bad' to be rejected as Unreadable"
            )
        }
    }

    @Test
    fun `ratioAxisProblem refuses achieved ratio above maxStorableRatio before the Write button (#294)`() {
        val ratioAxis = arrayOf(1.05, 1.15, 1.25, 1.35, 1.45, 1.55)
        val maxStorable = 65535 * 0.000061 // 3.997635 (16-bit unsigned on 551M KFVPDKSD xAxis)

        assertNull(
            Kfvpdksd.ratioAxisProblem(
                achievedRatio = arrayOf(0.0, 1.45, 2.45),
                ratioAxis = ratioAxis,
                maxStorableRatio = maxStorable,
                tableName = "KFVPDKSD",
            )
        )

        val refusal = Kfvpdksd.ratioAxisProblem(
            achievedRatio = arrayOf(0.0, 2.10, 4.05),
            ratioAxis = ratioAxis,
            maxStorableRatio = maxStorable,
            tableName = "KFVPDKSD",
        )
        assertNotNull(refusal, "Achieved ratio 4.05 > 3.997635 must be refused before Write")
        assertTrue("4.05" in refusal, "Refusal must state highest ratio: $refusal")
        assertTrue("3.9976" in refusal, "Refusal must state max storable ratio: $refusal")
        assertTrue("KFVPDKSD" in refusal, "Refusal must name the table: $refusal")
    }
}
