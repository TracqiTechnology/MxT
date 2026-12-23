package domain.model.me7

import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the sensor page calls the BIN's DSLGRAD and DSLOFS is what the ECU makes of them, whichever view the definition has. */
class MapSensorEcuUnitsTest {

    @Test
    fun `the page reads the BIN in the ECU's own units through either view`() {
        for (xdf in listOf("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf", "example/me7/xdf/8D0907551M-20190711.xdf")) {
            val definitions = BinParser.mergeDefinitions(File(xdf).inputStream().use { XdfParser.parseToList(it) }.second, emptyList())
            val maps = File("example/me7/bin/8D0907551M-0002.bin").inputStream().use { BinParser.parseToList(it, definitions) }
            val (slope, offset) = MapSensorWizard.resolveDslDefinitions(maps)
            // xxd of the stock 0002 BIN: 40 87 at 0x13DEC = 34624 / 64 hPa/V, 5C FE at 0x13DEE = -420 * 10 / 256 hPa.
            assertEquals(541.0, MapSensorWizard.ecuDslgrad(slope!!), 1e-6, "DSLGRAD through $xdf")
            assertEquals(-16.406, MapSensorWizard.ecuDslofs(offset!!), 1e-3, "DSLOFS through $xdf")
        }
    }
}
