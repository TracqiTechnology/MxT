package domain.model.med17.rows

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import data.parser.med17log.Med17LogParser
import data.parser.med17log.Med17LogParser.LogType
import domain.model.simulator.plant.PlantLogLoader
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * From the text of a DS1 log to what each row ran on: a blank cell was not sampled, so the channel keeps its value;
 * a cell that is not a finite number is unknown until the next sample; a tick the reader drops still counts.
 */
class Med17SparseRowTest {

    @TempDir
    lateinit var dir: File

    private val types = listOf(LogType.FUEL_TRIM, LogType.PFI_SPLIT, LogType.OPTIMIZER)

    // What a tick needs to be kept by every reader; blanking the last three drops it from all of them.
    private val kept = listOf(
        "nmot_w" to "3000", "rl_w" to "90", "wdkba" to "99", "ldtvm_w" to "40", "pu_w" to "1000",
        "pvdg1_w" to "2000", "rlsol_w" to "95", "frm_w" to "1.01", "InjSys_facPrtnPfiTar" to "0.3", "pvds_w" to "2100"
    )
    private val droppedWhenBlank = setOf("frm_w", "InjSys_facPrtnPfiTar", "pvds_w")

    // Ethanol content 0 % is all gasoline and 50 % is all ethanol, so 25 % reads as half of each.
    private val curve = BlendCurve(listOf(0.0, 50.0), listOf(0.0, 100.0))

    private fun ds1(
        name: String,
        channels: Map<String, List<String>>,
        dropped: Set<Int> = emptySet()
    ): File = File(dir, name).apply {
        val ticks = channels.values.first().size
        writeText(
            buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine("Time(s)," + (kept.map { it.first } + channels.keys).joinToString(",") { "Text($it) (-)" })
                repeat(ticks) { tick ->
                    val required = kept.map { (signal, value) ->
                        if (tick in dropped && signal in droppedWhenBlank) "" else value
                    }
                    appendLine("${tick * 0.01}," + (required + channels.values.map { it[tick] }).joinToString(","))
                }
            }
        )
    }

    private fun rows(type: LogType, vararg files: File): List<Med17LogRow> =
        Med17LogRow.rows(Med17LogParser().parseLogFiles(type, files.toList()) { _, _ -> })

    private fun ethanolShare(row: Med17LogRow) = Med17RowWeights.fuelWeights(BlendKind.FUEL, row, curve).ethanol

    private fun assertShares(expected: List<Double>, rows: List<Med17LogRow>, message: String) {
        assertEquals(expected.size, rows.size, message)
        expected.zip(rows).forEach { (share, row) -> assertEquals(share, ethanolShare(row), 1e-9, "$message: $rows") }
    }

    @Test
    fun `a map switch or ethanol cell that is not a number is unknown and costs no row`() {
        val file = ds1(
            "log.csv",
            mapOf(
                "mapswitch" to listOf("NaN", "2", "n/a"),
                "ethanolpercent" to listOf("25", "Infinity", "25"),
                "blendfuel" to listOf("25", "80", "")
            )
        )

        for (type in types) {
            val rows = rows(type, file)
            assertEquals(listOf(null, 2, null), rows.map(Med17RowWeights::mapSwitch), "$type")
            assertEquals(listOf(25.0, Double.NaN, 25.0), rows.map { it.ethanolPct }, "$type")
            assertShares(listOf(0.25, 0.8, 0.8), rows, "$type")
        }
    }

    @Test
    fun `an unreadable blend gives way to the curve where a blank one keeps the last blend`() {
        val file = ds1(
            "log.csv",
            mapOf(
                "ethanolpercent" to listOf("25", "", "", "", ""),
                "blendfuel" to listOf("25", "", "NaN", "", "80")
            )
        )

        for (type in types) {
            assertShares(listOf(0.25, 0.25, 0.5, 0.5, 0.8), rows(type, file), "$type")
        }
    }

    // Signal to its two good samples, and how the row reports the channel.
    private val rowChannels: List<Triple<String, Pair<Double, Double>, (Med17LogRow) -> Double>> = listOf(
        Triple("mapswitch", 1.0 to 2.0, Med17LogRow::mapSwitch),
        Triple("ethanolpercent", 31.0 to 61.0, Med17LogRow::ethanolPct),
        Triple("blendfuel", 41.0 to 71.0, Med17LogRow::fuelBlendPct),
        Triple("blendignition", 42.0 to 72.0, Med17LogRow::ignitionBlendPct),
        Triple("blendload", 43.0 to 73.0, Med17LogRow::loadBlendPct),
        Triple("fwnwe", 0.25 to 0.125, Med17LogRow::intakeCamFactor),
        Triple("fwnwa", 0.5 to 0.375, Med17LogRow::exhaustCamFactor),
        Triple("flb_w", 0.75 to 0.625, Med17LogRow::flapFactor),
        Triple("Ign_bVlvLExNxtIAs", 64.0 to 0.0, Med17LogRow::valveLiftState)
    )

    /** Each channel's first sample, a blank tick, an unreadable tick, a blank one and its second sample. */
    private fun everyChannel(): Map<String, List<String>> = rowChannels.associate { (signal, samples, _) ->
        signal to listOf("${samples.first}", "", "n/a", "", "${samples.second}")
    }

    private fun assertEveryChannel(rows: List<Med17LogRow>, message: String) {
        for ((signal, samples, value) in rowChannels) {
            val (first, second) = samples
            assertEquals(listOf(first, first, Double.NaN, Double.NaN, second), rows.map(value), "$message $signal")
        }
    }

    @Test
    fun `every row channel holds over a blank cell and ends at an unreadable one`() {
        val file = ds1("log.csv", everyChannel())

        for (type in types) {
            assertEveryChannel(rows(type, file), "$type")
        }
    }

    @Test
    fun `Simulate's reader ends a row channel's hold at an unreadable cell too`() {
        val samples = PlantLogLoader.loadFiles(listOf(ds1("log.csv", everyChannel())), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)

        assertEveryChannel(samples.map(Med17LogRow::of), "Simulate")
    }

    @Test
    fun `a switch and blend sampled on a dropped tick reach the next kept row`() {
        val file = ds1(
            "log.csv",
            mapOf("mapswitch" to listOf("1", "2", ""), "blendfuel" to listOf("20", "80", "")),
            dropped = setOf(1)
        )

        for (type in types) {
            val rows = rows(type, file)
            assertEquals(listOf(1, 2), rows.map(Med17RowWeights::mapSwitch), "$type")
            assertShares(listOf(0.2, 0.8), rows, "$type")
        }
    }

    @Test
    fun `an unreadable blend on a dropped tick ends the hold for the next kept row`() {
        val file = ds1(
            "log.csv",
            mapOf("ethanolpercent" to listOf("25", "", ""), "blendfuel" to listOf("20", "n/a", "")),
            dropped = setOf(1)
        )

        for (type in types) {
            assertShares(listOf(0.2, 0.5), rows(type, file), "$type")
        }
    }

    @Test
    fun `nothing is carried from one file into the next`() {
        val first = ds1(
            "a.csv",
            mapOf("mapswitch" to listOf("1", "3"), "blendfuel" to listOf("20", "80")),
            dropped = setOf(1)
        )
        val second = ds1("b.csv", mapOf("mapswitch" to listOf("", "4"), "blendfuel" to listOf("", "60")))

        for (type in types) {
            val rows = rows(type, first, second)
            assertEquals(listOf(1, null, 4), rows.map(Med17RowWeights::mapSwitch), "$type")
            // With neither blend nor ethanol content known, the row counts in full for both tables.
            assertShares(listOf(0.2, 1.0, 0.6), rows, "$type")
        }
    }
}
