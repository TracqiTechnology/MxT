package domain.model.me7

import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The 2017 551M definitions list DSLGRAD (0x13DEC) twice under one name and description: at the ECU's scale,
 * 0.015625 hPa/V, and doubled for a halved 5120 BIN. MxT keeps the first, the doubled one. Whichever it has, the BIN
 * must get the sensor the page shows: half the slope makes the ECU see half the boost.
 */
class MapSensorDoubledViewTest {

    private fun written(dir: File, xdf: String, hack5120: Boolean): Pair<Int, Int> {
        val source = File("example/me7/bin/8D0907551M-0002.bin")
        assertTrue(source.isFile && File(xdf).isFile, "missing fixture: $source or $xdf")
        val bin = source.copyTo(File(dir, "car.bin"), overwrite = true)
        val definitions = BinParser.mergeDefinitions(File(xdf).inputStream().use { XdfParser.parseToList(it) }.second, emptyList())
        val maps = bin.inputStream().use { BinParser.parseToList(it, definitions) }
        val (slope, offset) = MapSensorWizard.resolveDslDefinitions(maps)
        // 2.5 bar sensor: 0.40 V = 200 hPa, 4.65 V = 2500 hPa.
        val sensor = MapSensorWizard.calculate(0.40, 200.0, 4.65, 2500.0, hack5120)
        val (grad, ofs) = MapSensorWizard.writeValuesForDefinitions(sensor, slope!!.first, offset!!.first)
        fun one(value: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))
        BinWriter.writeBatch(bin, listOf(slope.first to one(grad), offset.first to one(ofs)))
        val b = bin.readBytes()
        fun word(at: Int) = (b[at].toInt() and 0xFF) or (b[at + 1].toInt() shl 8)
        return (word(0x13DEC) and 0xFFFF) to word(0x13DEE)
    }

    private fun assertSensor(xdf: String, hack5120: Boolean, slope: Int, offset: Int, dir: File) {
        val (gotSlope, gotOffset) = written(dir, xdf, hack5120)
        assertEquals(slope.toDouble(), gotSlope.toDouble(), 1.0, "DSLGRAD's word through $xdf")
        assertTrue(abs(gotOffset - offset) <= 1, "DSLOFS's word through $xdf: $gotOffset, not $offset")
    }

    // Slope 2300 hPa / 4.25 V = 541.176 hPa/V = 34635 / 64. Offset 200 - 0.4 * 541.176 = -16.471 hPa = -421 * 10 / 256.

    @Test
    fun `a stock BIN gets the whole slope through a definition that doubles it`(@TempDir dir: File) {
        assertSensor("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf", false, 34635, -421, dir)
        assertSensor("example/me7/xdf/8D0907551M-20190711.xdf", false, 34635, -421, dir)
    }

    @Test
    fun `a 5120 BIN gets half the slope through every definition`(@TempDir dir: File) {
        assertSensor("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf", true, 17317, -210, dir)
        assertSensor("example/me7/xdf/8D0907551M-20190711.xdf", true, 17317, -210, dir)
    }
}
