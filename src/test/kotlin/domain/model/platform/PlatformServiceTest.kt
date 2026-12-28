package domain.model.platform

import data.model.EcuPlatform.ME7
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.model.platform.CalibrationPlatform.CANNOT_TELL
import domain.model.platform.CalibrationPlatform.FITS_BOTH
import domain.model.platform.CalibrationPlatform.ME7_5120
import domain.model.platform.CalibrationPlatform.STOCK
import java.io.File
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlatformServiceTest {
    private val stock = File("binaries/me7/8D0907551M-0002.bin")
    private val scaled = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
    private val service = CalibrationPlatformService

    private fun definitions(path: String) = File(path).inputStream().use { XdfParser.parseToList(it).second }

    @Test
    fun `a mismatched file keeps its own platform`() {
        val stockDefinitions = definitions("binaries/me7/8D0907551M-0002.xdf")
        val scaledDefinitions = definitions("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")
        assertEquals(STOCK, service.definition(ME7, stockDefinitions))
        assertEquals(ME7_5120, service.definition(ME7, scaledDefinitions))
        assertEquals(STOCK, service.binary(ME7, stock, scaledDefinitions))
        assertEquals(ME7_5120, service.binary(ME7, scaled, stockDefinitions))
        assertEquals("5120 definition · stock binary", PlatformPair(ME7_5120, STOCK).mismatchLabel)
        assertEquals("Stock definition · 5120 binary", PlatformPair(STOCK, ME7_5120).mismatchLabel)
    }

    @Test
    fun `dual XDF picks the binary's view in either definition order`() {
        val dual = definitions("example/me7/xdf/8D0907551M-20190711.xdf")
        for (definitions in listOf(dual, dual.reversed())) {
            assertEquals(FITS_BOTH, service.definition(ME7, definitions))
            for ((bin, platform) in listOf(stock to STOCK, scaled to ME7_5120)) {
                assertEquals(platform, service.binary(ME7, bin, definitions))
                assertNull(PlatformPair(FITS_BOTH, platform).mismatchLabel)
                val tables = bin.inputStream().use { BinParser.parseToList(it, definitions.filter(::pressureTable)) }
                val use5120 = platform == ME7_5120
                val kfurl = service.preferredMe7View("KFURL", tables, use5120)!!
                val kfprg = service.preferredMe7View("KFPRG", tables, use5120)!!
                val bytes = bin.readBytes()
                fun word(address: Int) = (bytes[address].toInt() and 255) + 256 * (bytes[address + 1].toInt() and 255)
                // The XDF parser restores the exact binary factors for rounded WinOLS equations.
                assertEquals(word(0x1BDCA) * (if (use5120) 0.000002288818359375 else 0.00000457763671875), kfurl.second.zAxis[0][0], 1e-10)
                assertEquals(word(0x1BD2E) * (if (use5120) 0.078126 else 0.0390625), kfprg.second.zAxis[0][0], 1e-10)
            }
        }
    }

    @RequiresPrivateTestData
    @Test
    fun `S4 2017 dual views follow the BIN including the stock MAP conversion`() {
        val dual = PrivateTestData.file("example/me7/s4/8D0907551M-20170411.xdf")
            .inputStream().use { XdfParser.parseToList(it).second }
        val converted = PrivateTestData.file("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")
        val scaledOnly = definitions("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
        assertEquals(ME7_5120, service.definition(ME7, scaledOnly))
        for (tables in listOf(dual, dual.reversed())) {
            assertEquals(FITS_BOTH, service.definition(ME7, tables))
            assertEquals(STOCK, service.binary(ME7, stock, tables))
            assertEquals(ME7_5120, service.binary(ME7, converted, tables))
        }
    }

    @Test
    fun `a standalone RPM axis cannot contradict the binary pressure scale`(@TempDir directory: File) {
        val kfurl = definitions("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")
            .single { it.tableName == "KFURL" }
        val axisAddress = scaled.length().toInt()
        val bin = File(directory, "5120-with-rpm-axis.bin").apply {
            // 2000, 4000 and 6800 rpm at 0.25 rpm/count, stored little endian.
            writeBytes(scaled.readBytes() + byteArrayOf(0x40, 0x1F, 0x80.toByte(), 0x3E, 0x40, 0x6A))
        }
        val rpmAxis = TableDefinition(
            tableName = "KFURL x nmot_w",
            tableDescription = "",
            xAxis = null,
            yAxis = null,
            zAxis = kfurl.zAxis.copy(
                address = axisAddress, indexCount = 3, rowCount = 1, columnCount = 3,
                unit = "rpm", equation = "0.25 * X", majorStrideBits = 0, minorStrideBits = 0, lsbFirst = true,
            ),
        )
        assertEquals(ME7_5120, service.binary(ME7, bin, listOf(kfurl, rpmAxis)))
    }

    @Test
    fun `missing evidence uses revision then draft then car`() {
        val withoutPressure = definitions("binaries/me7/8D0907551M-0002.xdf").filterNot(::pressureTable)
        assertEquals(CANNOT_TELL, service.definition(ME7, withoutPressure))
        assertEquals(CANNOT_TELL, service.binary(ME7, stock, withoutPressure))
        assertFalse(service.effectiveHack5120(CANNOT_TELL, false, true, true))
        assertTrue(service.effectiveHack5120(CANNOT_TELL, null, true, false))
        assertTrue(service.effectiveHack5120(CANNOT_TELL, null, null, true))
        assertFalse(service.effectiveHack5120(CANNOT_TELL))
        assertFalse(service.effectiveHack5120(STOCK, true, true, true))
        assertTrue(service.effectiveHack5120(ME7_5120, false, false, false))
    }

    @Test
    fun `a partly converted ME7 BIN defers to the stored revision`(@TempDir directory: File) {
        val definitions = definitions("binaries/me7/8D0907551M-0002.xdf")
        val partial = File(directory, "partial.bin").apply {
            writeBytes(stock.readBytes().apply {
                // 17312 counts = 270.5 hPa/V in Bosch units, while KFURL and KFPRG still hold stock words.
                this[0x13DEC] = 0xA0.toByte()
                this[0x13DED] = 0x43
            })
        }
        val platform = service.binary(ME7, partial, definitions)
        assertEquals(CANNOT_TELL, platform)
        assertTrue(service.effectiveHack5120(platform, revision = true))
    }

    private fun pressureTable(table: TableDefinition) = table.tableName in setOf("KFURL", "KFPRG")
}
