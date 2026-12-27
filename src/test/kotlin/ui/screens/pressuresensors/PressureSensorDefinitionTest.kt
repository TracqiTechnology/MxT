package ui.screens.pressuresensors

import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.model.med17.PressureSensorInterface
import domain.model.med17.highestSensorReadingMbar
import domain.model.med17.pressureSensorPresets
import domain.model.med17.pressureSensorStorageRefusal
import domain.model.med17.resolvePressureSensors
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import replay.BinSweepPairs
import replay.PublicLog
import replay.RawXdf
import support.PrivateTestData
import support.RequiresPrivateTestData

@RequiresPrivateTestData
class PressureSensorDefinitionTest {
    @Test
    fun verifiesStockDefinition404A() = verifiesStockDefinition("404A")

    @Test
    fun verifiesStockDefinition404E() = verifiesStockDefinition("404E")

    @Test
    fun verifiesStockDefinition404G() = verifiesStockDefinition("404G")

    @Test
    fun verifiesStockDefinition404H() = verifiesStockDefinition("404H")

    @Test
    fun verifiesStockDefinition404J() = verifiesStockDefinition("404J")

    @Test
    fun verifiesStockDefinition404L() = verifiesStockDefinition("404L")

    private fun verifiesStockDefinition(variant: String) = PublicLog.only(emptyList()) {
        val pair = BinSweepPairs.all.single { it.platform == "MED17" && it.label == "$variant stock" }
        val xdf = PrivateTestData.file(pair.xdfPath)
        val bin = PrivateTestData.file(pair.binPath)
        val raw = RawXdf(xdf)
        val definitions = xdf.inputStream().use { XdfParser.parseToList(it).second }
        val tables = BinParser.parseToList(bin.inputStream(), definitions)
        val analog = variant in setOf("404H", "404L")
        val resolution = resolvePressureSensors(tables, definitions)
        assertEquals(if (analog) PressureSensorInterface.Analog else PressureSensorInterface.Sent, resolution.interfaceType)
        assertNull(resolution.issue, resolution.issue?.let { message ->
            val units = definitions.filter {
                listOf("PSRMX", "PVDMX", "PThrVlvUs_", "PIntkVUs_").any { symbol ->
                    it.tableDescription.contains(symbol, ignoreCase = true) || it.tableName.contains(symbol, ignoreCase = true)
                }
            }.map { it.zAxis.unit }.distinct()
            "$variant pressure sensor resolution. $message. Recognized units: $units"
        })
        val presets = pressureSensorPresets(resolution, resolution)
        if (analog || variant == "404E") assertEquals(if (analog) listOf(3, 4, 5) else listOf(3, 4), presets.map { it.bar })
        else assertTrue(presets.map { it.bar } in listOf(listOf(4), listOf(3, 4)))
        if (analog) assertNull(resolution.matchedPreset(presets), "$variant stock unexpectedly matched a preset")
        if (variant == "404E") assertEquals(3, resolution.matchedPreset(presets)?.bar)
        assertNotNull(highestSensorReadingMbar(tables), "$variant has no readable pressure ceiling")
        val preset = presets.single { it.bar == if (analog) 5 else 4 }
        val writes = assertNotNull(resolution.writes(preset))
        assertEquals(if (analog) 6 else 10, writes.size)
        val addresses = writes.map { it.first.zAxis.address }
        assertEquals(addresses.size, addresses.toSet().size)
        val overlap = pressureSensorStorageRefusal(writes.map { it.first }, (definitions + tables.map { it.first }).distinct())
        assertTrue(overlap == null, "$variant has a scalar storage conflict")
        for ((definition, values) in writes) {
            val stored = raw.tables.single { it.name == definition.tableName.trim() && it.z.address == definition.zAxis.address }.z
            val metadata = "${definition.tableName} ${definition.tableDescription}"
            val expected = when {
                metadata.contains("numSentSnsrIdn_C", ignoreCase = true) -> 7L
                metadata.contains("fac", ignoreCase = true) -> if (analog) 50000L else 863L
                metadata.contains("PVDMX", ignoreCase = true) || metadata.contains("PSRMX", ignoreCase = true) ->
                    if (analog) 65280L else 52480L
                else -> if (analog) -8000L else -1322L
            }
            assertTrue(stored.address != null && stored.bits == 16 && stored.lowFirst && stored.rows == 1 && stored.cols == 1,
                "Unexpected scalar encoding in $variant")
            assertTrue(kotlin.math.abs(stored.value(expected.toDouble()) - values.zAxis.single().single()) < 1e-7,
                "$variant does not encode a sheet value to its expected raw count")
        }
    }
}
