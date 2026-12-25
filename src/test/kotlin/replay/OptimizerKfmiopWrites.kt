package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #170, what the Optimizer's KFMIOP and KFMIRL leave on the 551M BIN's disk and on its Details tab. The expected
 * words are [OptimizerKfmiopLiterals] (src/test/resources/optimizer/derive_kfmiop_rows.py: it reads the CSV rows, the
 * XDF text and the BIN bytes): a row the logs scale and whose largest word times the factor is at most 65535 is
 * written as its words times the factor with the fraction dropped, every other row keeps the BIN's words.
 */
object OptimizerKfmiopWrites {

    /** KFMIRL z of the 551M XDF (16 rpm x 12 torque, u16, 0.023438 * X). */
    val ME7_KFMIRL = OptimizerW9.Table("kfmirl", 0x14BEE, 16, 12, 0.023438)

    fun region(table: OptimizerW9.Table): IntRange = table.z until table.z + table.rows * table.cols * 2

    /** The file bytes of [definition]'s z block (a definition's addresses are file offsets). */
    fun region(definition: data.parser.xdf.TableDefinition): IntRange {
        val z = definition.zAxis
        val cells = (definition.xAxis?.indexCount ?: 1) * (definition.yAxis?.indexCount ?: 1)
        return z.address until z.address + cells * z.sizeBits / 8
    }

    /** KFMIOP's and KFMIRL's z blocks of the open car, as its definitions place them (MED17: no hand address of KFMIRL). */
    fun torqueRegions(): List<IntRange> {
        val fixture = ReplayHarness.currentFixture()
        return listOfNotNull(
            fixture.findMap(domain.port.CalibrationMapSlot.KFMIOP)?.first,
            fixture.findMap(domain.port.CalibrationMapSlot.KFMIRL)?.first
        ).map { region(it) }
    }

    /** The oracle's rows: some fit and are scaled, some are scaled and do not fit, the rest are not scaled. */
    val scaledAndFit get() = OptimizerKfmiopLiterals.kfmiop.filter { it.scaled && it.fits }
    val scaledNotFit get() = OptimizerKfmiopLiterals.kfmiop.filter { it.scaled && !it.fits }

    /** The 551M KFMIOP z on [image] holds the oracle's written words, row by row. */
    fun assertMe7KfmiopWords(what: String, image: ByteArray) {
        val table = OptimizerW9.ME7_KFMIOP
        val wrong = OptimizerKfmiopLiterals.kfmiop.withIndex().flatMap { (r, row) ->
            row.written.indices.mapNotNull { c ->
                val at = table.z + (r * table.cols + c) * 2
                val word = OptimizerW9.u16(image, at)
                if (word == row.written[c]) null else "KFMIOP ${row.rpm.toInt()} rpm col $c at 0x${at.toString(16)} holds $word, expected ${row.written[c]}"
            }
        }
        assertTrue(wrong.isEmpty(), "$what:\n${wrong.take(12).joinToString("\n")}")
    }

    /**
     * The 551M KFMIRL z on [after]: a row whose bracketing KFMIOP rows are not scaled keeps the BIN's [before]
     * values within 0.05 % load and a word's rounding, and the 7000 rpm row above KFMIOP's last rpm is exactly the BIN's.
     */
    fun assertMe7KfmirlWords(what: String, before: ByteArray, after: ByteArray) {
        val table = ME7_KFMIRL
        val wrong = OptimizerKfmiopLiterals.kfmirl.withIndex().filter { !it.value.bracketScaled }.flatMap { (r, row) ->
            (0 until table.cols).mapNotNull { c ->
                val at = table.z + (r * table.cols + c) * 2
                val kept = OptimizerW9.u16(before, at)
                val word = OptimizerW9.u16(after, at)
                val tolerance = if (row.bracket.isEmpty()) 0.0 else 0.05 + table.factor
                if (abs((word - kept) * table.factor) <= tolerance) null
                else "KFMIRL ${row.rpm.toInt()} rpm col $c holds $word, the BIN had $kept"
            }
        }
        assertTrue(wrong.isEmpty(), "$what:\n${wrong.take(12).joinToString("\n")}")
    }

    /** The rpm of every KFMIOP row the Details tab says it left unchanged. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.rowsNamedUnchanged(): List<Pair<Double, String>> {
        openView("Details")
        return Regex("KFMIOP row ([0-9.]+) rpm left unchanged[^\\n]*").findAll(screenText())
            .map { it.groupValues[1].toDouble() to it.value }.toList()
    }

    /** The Details tab names exactly the oracle's scaled rows that do not fit, with the maximum 100.006. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertNamedRowsAreTheOnesThatDoNotFit() {
        val named = rowsNamedUnchanged()
        assertEquals(
            scaledNotFit.map { it.rpm }, named.map { it.first },
            "KFMIOP rows the Details tab says it left unchanged"
        )
        for ((rpm, line) in named) {
            assertTrue("100.006" in line, "$rpm rpm: the maximum encodable value is named: $line")
        }
    }
}
