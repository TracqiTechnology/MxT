package ui.screens.pressuresensors

import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.model.med17.PressureSensorInterface
import domain.model.med17.highestSensorReadingMbar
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
        // Every one of the eight the page writes is there, each with its own storage, none a limit.
        val written = resolution.definitions
        assertTrue(resolution.missing.isEmpty() || variant !in setOf("404E", "404H"), "$variant misses constants")
        assertTrue(written.size == 8 - resolution.missing.size, "$variant does not offer the page's constants")
        val addresses = written.map { it.zAxis.address }
        assertEquals(addresses.size, addresses.toSet().size)
        val overlap = pressureSensorStorageRefusal(written, (definitions + tables.map { it.first }).distinct())
        assertTrue(overlap == null, "$variant has a scalar storage conflict")
        for (definition in written) {
            val stored = raw.tables.single { it.name == definition.tableName.trim() && it.z.address == definition.zAxis.address }.z
            assertTrue(stored.address != null && stored.bits == 16 && stored.lowFirst && stored.rows == 1 && stored.cols == 1,
                "Unexpected scalar encoding in $variant")
        }
        assertNotNull(highestSensorReadingMbar(tables), "$variant has no readable pressure ceiling")
        assertTrue(resolution.writes(emptyMap())?.isEmpty() == true)
    }
}
