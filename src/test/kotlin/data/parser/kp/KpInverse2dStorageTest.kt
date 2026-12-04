package data.parser.kp

import data.parser.bin.BinParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * WinOLS "2D inverse" records (map type 5), which is how the 551M KP stores nearly every 2D map: the ECU still
 * holds them row by row, `rows` (rpm) outside and `cols` (load) inside, as DAMOS C22mb31g and the XDF read them.
 *
 * Expected values are the BIN's own bytes (`xxd`), signed byte x 0.75:
 *   0x11C72  22 22 1a 14 11 0a 00 00 f2 f2 f2 f2   KFZW row 0
 *   0x11C7E  26 26 1f 18 14 0c 05 01 f6 f2 f2 f2   KFZW row 1
 *   0x11D26  37 37 35 31 2d 2b 25 20 19 13 03 fe   KFZW row 15
 */
class KpInverse2dStorageTest {

    private companion object {
        fun fixture(path: String) = File(System.getProperty("user.dir"), path)
        val KP = fixture("example/me7/kp/8D0907551M-20190711.kp")
        val BIN = fixture("example/me7/bin/8D0907551M-0002.bin")

        fun grad(vararg bytes: Int) = bytes.map { (if (it > 127) it - 256 else it) * 0.75 }
    }

    @Test
    fun `KFZW from the 551M KP reads as the ECU stores it, row by row`() {
        val definition = KpDefinitionAdapter.toTableDefinitions(KpHintParser.parseFileDefinitions(KP))
            .single { it.tableName == "KFZW" }

        val z = BinParser.parseToList(BIN.inputStream(), listOf(definition)).single().second.zAxis

        assertEquals(16, z.size, "rpm rows")
        assertEquals(grad(0x22, 0x22, 0x1a, 0x14, 0x11, 0x0a, 0x00, 0x00, 0xf2, 0xf2, 0xf2, 0xf2), z[0].toList(), "row 0")
        assertEquals(grad(0x26, 0x26, 0x1f, 0x18, 0x14, 0x0c, 0x05, 0x01, 0xf6, 0xf2, 0xf2, 0xf2), z[1].toList(), "row 1")
        assertEquals(grad(0x37, 0x37, 0x35, 0x31, 0x2d, 0x2b, 0x25, 0x20, 0x19, 0x13, 0x03, 0xfe), z[15].toList(), "row 15")
    }
}
