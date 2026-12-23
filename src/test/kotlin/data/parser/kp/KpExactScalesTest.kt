package data.parser.kp

import data.parser.csv.WinOlsCsvDefinitionAdapter
import data.parser.csv.WinOlsCsvParser
import data.parser.xdf.AxisDefinition
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * WinOLS keeps six decimals of a factor, so the 2019 KP and its CSV export read KFURL 9 % high and KFPBRK 1.6 % high.
 * The expected factors are the ones written out in the XDF of the same BIN (`8D0907551M-20190711.xdf`, the
 * `<MATH equation>` of the table at the same address), which agree with Bosch's DAMOS: KFURL 0.00000457763671875
 * (0.3/65536), KFPBRK 0.000030517578125 (1/32768), KFFLDEO 0.0000152587890625 (1/65536). The XDF itself has 0.000061
 * for FHODSL and KFVPDKSD's pressure axis; the DAMOS's 1/16384 is 0.00006103515625.
 */
class KpExactScalesTest {
    private val kp = File("example/me7/kp/8D0907551M-20190711.kp")
    private val csv = File("example/me7/kp/8D0907551M-20190711.csv")

    private val exact = mapOf(
        "KFURL" to 0.00000457763671875, "KFPBRK" to 0.000030517578125, "KFPBRKNW" to 0.000030517578125,
        "FKKVS" to 0.000030517578125, "KFTARX" to 0.000030517578125, "KFTARXZK" to 0.000030517578125,
        "FRLFSDP" to 0.000030517578125, "FBKVP" to 0.000030517578125, "KFFLLDE" to 0.000030517578125,
        "KFFSLDE" to 0.000030517578125, "KFFWLLDE" to 0.000030517578125, "KFFLDEO" to 0.0000152587890625,
        "FHODSL" to 0.00006103515625, "FHODTEA" to 0.00006103515625, "FPVMXN2" to 0.00006103515625,
    )

    /** Factors that are not cut short, or that nobody can tell the exact value of: they stay as the files have them. */
    private val asWritten = mapOf("KUMSRL" to 0.0000078125, "KISRM" to 0.00003, "KRKTE" to 0.000111, "KFMIOP" to 0.001526, "KFLDRL" to 0.005)

    /** What a raw count of 32768 reads as, by the axis's own equation, worked out here: "f * X + o" or "f * X". */
    private fun factor(axis: AxisDefinition): Double = axis.equation.substringBefore('*').trim().toDouble()

    @Test
    fun `the KP's cut-off factors are Bosch's again`() {
        val defs = KpHintParser.parseFileDefinitions(kp).associateBy { it.name }
        for ((name, factor) in exact) {
            val def = assertNotNull(defs[name], "$name is offered")
            assertEquals(factor, def.scale, factor * 1e-9, "$name: factor")
            assertEquals(factor, factor(assertNotNull(def.tableDefinition, name).zAxis), factor * 1e-9, "$name: equation")
        }
        for (name in listOf("KFVPDKSD", "KFVPDKSE", "KFWDKSMX")) {
            val x = assertNotNull(defs[name]?.tableDefinition?.xAxis, "$name has an x axis")
            assertEquals(0.00006103515625, factor(x), 1e-14, "$name: x axis")
        }
        for ((name, factor) in asWritten) assertEquals(factor, assertNotNull(defs[name], "$name is offered").scale, factor * 1e-9, "$name: unchanged")
    }

    @Test
    fun `so are those of the CSV export`() {
        val rows = WinOlsCsvParser.parseFile(csv)
        val tables = rows.map { it.rawId.substringBefore(" (") to WinOlsCsvDefinitionAdapter.toTableDefinition(it) }
        for ((name, factor) in exact) {
            val (_, table) = assertNotNull(tables.firstOrNull { it.first == name }, "$name is in the export")
            assertEquals(factor, factor(table.zAxis), factor * 1e-9, "$name: equation")
        }
        for ((name, factor) in asWritten) assertNotNull(tables.firstOrNull { it.first == name }, "$name is in the export").let { (_, table) ->
            assertEquals(factor, factor(table.zAxis), factor * 1e-9, "$name: unchanged")
        }
    }
}
