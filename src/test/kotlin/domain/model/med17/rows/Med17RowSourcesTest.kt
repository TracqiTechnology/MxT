package domain.model.med17.rows

import data.contract.LogHeaderConfig
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.model.simulator.plant.PlantLogLoader
import data.model.EcuPlatform
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Where a row's values come from besides the parser: the file's curves and the Simulate reader's samples. */
class Med17RowSourcesTest {

    @TempDir
    lateinit var dir: File

    private val ds1Variants = listOf("404A", "404E", "404G", "404H", "404J", "404L")

    private fun curves(xdf: File, bin: File): Map<BlendKind, BlendCurve> {
        val definitions = xdf.inputStream().use { XdfParser.parseToList(it) }.second
        return Ds1BlendCurves.from(bin.inputStream().use { BinParser.parseToList(it, definitions) })
    }

    private fun bin(definition: File): File =
        definition.parentFile.listFiles().orEmpty().single { it.name.endsWith(".bin") }

    @Test
    @RequiresPrivateTestData
    fun `every DS1 definition gives its file's three curves`() {
        for (variant in ds1Variants) {
            val definition = PrivateTestData.file("example/med17/$variant/${variant}_normal.xdf")
            val curves = curves(definition, bin(definition))

            assertEquals(BlendKind.entries.toSet(), curves.keys, variant)
            curves.forEach { (kind, curve) ->
                assertTrue(curve.ethanolPct.first() < curve.ethanolPct.last(), "$variant $kind breakpoints")
                assertTrue(curve.blendPct.all { it in 0.0..100.0 }, "$variant $kind blends in percent")
            }
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `the curves of a flex-fuel file give the blends logs recorded on that kind of file`() {
        val definition = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val curves = curves(definition, PrivateTestData.file("example/med17/404E/ots/ots-stage-2-980cc.bin"))
        val logs = listOf("2023-05-19_21.08.33", "2023-05-19_21.31.12", "2024-05-19_00.38.06")

        for (log in logs) {
            val lines = PrivateTestData.resource("logs/${log}_log.csv").readLines(Charsets.ISO_8859_1)
                .filter { it.isNotBlank() }
            val names = lines[1].split(',')
            fun column(signal: String) = names.indexOfFirst { "($signal)" in it }
            val signals = mapOf(
                BlendKind.FUEL to "blendfuel",
                BlendKind.IGNITION to "blendignition",
                BlendKind.LOAD to "blendload"
            )
            var compared = 0
            var ethanol: Double? = null
            for (line in lines.drop(2)) {
                val cells = line.split(',')
                fun cell(signal: String) = cells.getOrNull(column(signal))?.trim()?.toDoubleOrNull()
                ethanol = cell("ethanolpercent") ?: ethanol
                val content = ethanol ?: continue
                signals.forEach { (kind, signal) ->
                    val logged = cell(signal) ?: return@forEach
                    assertEquals(logged, curves.getValue(kind).blendAt(content), 0.1, "$log $kind at $content %")
                    compared++
                }
            }
            assertTrue(compared > 100, "$log compared only $compared values")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `a definition without the curve tables gives none`() {
        val definition = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val definitions = definition.inputStream().use { XdfParser.parseToList(it) }.second
        val others = definitions.filterNot { it.tableName.startsWith("Ethanol % to ") }
        val maps = bin(definition).inputStream().use { BinParser.parseToList(it, others) }

        assertTrue(maps.isNotEmpty())
        assertTrue(Ds1BlendCurves.from(maps).isEmpty())
    }

    @Test
    fun `the Simulate reader carries the row channels and the Logger's percent trims`() {
        val columns = listOf(
            "nmot_w" to "3000", "rl_w" to "90", "stft_pct" to "3.0", "ltft_pct" to "-4.0", "mapswitch" to "2",
            "ethanolpercent" to "31", "blendfuel" to "41", "blendignition" to "42", "blendload" to "43",
            "fwnwe" to "0.25", "fwnwa" to "0.5", "flb_w" to "0.75", "Ign_bVlvLExNxtIAs" to "64"
        )
        val file = File(dir, "log.csv").apply {
            writeText(
                "DS1 firmware:test,MED17\n" +
                    "Time(s)," + columns.joinToString(",") { "Some text(${it.first}) (-)" } + "\n" +
                    (0..2).joinToString("\n") { row -> "${row * 0.01}," + columns.joinToString(",") { it.second } }
            )
        }

        val sample = PlantLogLoader.loadFiles(listOf(file), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT).last()

        assertEquals(1.03, sample.stftFactor, 1e-9)
        assertEquals(0.96, sample.ltftFactor, 1e-9)
        assertEquals(
            Med17LogRow(2.0, 31.0, 41.0, 42.0, 43.0, 0.25, 0.5, 0.75, 64.0),
            Med17LogRow.of(sample)
        )
    }
}
