package domain.model.platform

import data.model.EcuPlatform.MED17
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.model.platform.CalibrationPlatform.CANNOT_TELL
import domain.model.platform.CalibrationPlatform.MED17_DS1
import domain.model.platform.CalibrationPlatform.STOCK
import ecu.api.CalibrationStrategy
import java.io.File
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import kotlin.test.assertEquals

class Med17PlatformTest {
    @TempDir
    lateinit var directory: File
    private val service = CalibrationPlatformService

    @Test
    fun `live DS1 tables are distinct from stock bytes and indeterminate evidence`() {
        val definitions = List(12) { switchTable(it) }
        val bytes = ByteArray(1024)
        val bin = File(directory, "cal.bin")

        fun withRisingAxes(count: Int): File {
            bytes.fill(0)
            repeat(count) { index ->
                val offset = 16 + index * 32
                bytes[offset] = 10
                bytes[offset + 1] = 20
                bytes[offset + 2] = 30
            }
            return bin.apply { writeBytes(bytes) }
        }

        assertEquals(MED17_DS1, service.definition(MED17, definitions))
        assertEquals(MED17_DS1, service.binary(MED17, withRisingAxes(10), definitions))
        assertEquals(CANNOT_TELL, service.binary(MED17, withRisingAxes(8), definitions))
        assertEquals(STOCK, service.binary(MED17, withRisingAxes(6), definitions))
        assertEquals(CANNOT_TELL, service.binary(MED17, withRisingAxes(12), definitions.take(9)))
        // Rising axes are insufficient when the Z area is erased.
        withRisingAxes(12)
        repeat(12) { i -> bytes.fill(0xFF.toByte(), 24 + i * 32, 30 + i * 32) }
        bin.writeBytes(bytes)
        assertEquals(STOCK, service.binary(MED17, bin, definitions))
    }

    @Test
    fun `truncated DS1 binary does not count unreadable switch tables as stock evidence`() {
        val definitions = List(24) { switchTable(it) }
        val bytes = ByteArray(1024)
        repeat(24) { index ->
            val offset = 16 + index * 32
            bytes[offset] = 10
            bytes[offset + 1] = 20
            bytes[offset + 2] = 30
        }
        val bin = File(directory, "truncated-ds1.bin")
        bin.writeBytes(bytes)
        assertEquals(MED17_DS1, service.binary(MED17, bin, definitions))
        bin.writeBytes(bytes.copyOf(318))
        assertEquals(MED17_DS1, service.binary(MED17, bin, definitions), "ten complete tables are positive evidence")
        bin.writeBytes(bytes.copyOf(317))
        assertEquals(CANNOT_TELL, service.binary(MED17, bin, definitions), "the tenth table lacks its last Z cell")
        bin.writeBytes(bytes.copyOf(16))
        assertEquals(CANNOT_TELL, service.binary(MED17, bin, definitions), "no complete table")
    }

    @Test
    fun `unrecognized binary defers to stored strategy then active definition`() {
        val fullSize = File(directory, "full.bin").apply { writeBytes(ByteArray(4 * 1024 * 1024)) }
        assertEquals(CANNOT_TELL, service.binary(MED17, fullSize, emptyList()))
        val unknown = PlatformPair(MED17_DS1, CANNOT_TELL)
        assertEquals(STOCK, service.effectiveMed17Binary(unknown, CalibrationStrategy.OEM))
        assertEquals(MED17_DS1, service.effectiveMed17Binary(unknown, CalibrationStrategy.DS1))
        assertEquals(MED17_DS1, service.effectiveMed17Binary(unknown, null))
    }

    @RequiresPrivateTestData
    @Test
    fun `native and DS1 definitions are judged separately from a real calibration slice`() {
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val ds1 = PrivateTestData.file("example/med17/404E/404E_normal.xdf").inputStream().use { XdfParser.parseToList(it).second }
        val native = ds1.filterNot(CalibrationPlatformService::isMed17SwitchDefinition)
        assertEquals(STOCK, service.definition(MED17, native))
        assertEquals(MED17_DS1, service.definition(MED17, ds1))
        assertEquals(MED17_DS1, service.binary(MED17, bin, native))
        assertEquals(MED17_DS1, service.binary(MED17, bin, native, listOf(ds1)))
    }

    @Tag("internal-fixture")
    @RequiresPrivateTestData
    @Test
    fun `real GDI only full reads give no size inference and reject unrelated DS1 switch addresses`() {
        val root = System.getProperty("mxt.internal.fixtures")
            ?: PrivateTestData.missing("private fixture root")
        val ds1 = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
            .inputStream().use { XdfParser.parseToList(it).second }
        for (version in listOf("0006", "0009")) {
            val path = "med17/4.0T-S6-4G0906014C/pcmflash_4G0906014C__${version}.bin"
            val bin = File(root, path).takeIf(File::isFile) ?: PrivateTestData.missing(path)
            assertEquals(CANNOT_TELL, service.binary(MED17, bin, emptyList()), version)
            assertEquals(STOCK, service.binary(MED17, bin, ds1), version)
        }
    }

    private fun switchTable(index: Int): TableDefinition {
        val offset = 16 + index * 32
        fun axis(id: String, address: Int, count: Int, rows: Int = 1, columns: Int = 1) =
            AxisDefinition(id, 0, address, count, 8, rows, columns, "", "X", "X", emptyList())
        return TableDefinition(
            "Limit Gasoline ${index % 10}", "", axis("x", offset, 3), null,
            axis("z", offset + 8, 6, 2, 3),
        )
    }
}
