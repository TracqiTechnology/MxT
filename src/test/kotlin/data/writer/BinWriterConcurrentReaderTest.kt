package data.writer

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Issue #146: a BIN write must not lose to someone else reading the BIN.
 *
 * The app re-reads the whole BIN in the background after every committed write,
 * and on Windows a plain [FileInputStream] (the handle type that re-read, an
 * antivirus scanner or a hex editor holds) refuses the rename that replaces the
 * file. The holder below is exactly such a stream. On Linux and macOS a rename
 * over an open file succeeds, so only Windows can show the failure.
 *
 * Fixture: public ME7 551M XDF + stock BIN, table KFMIRL. Hand derivation from
 * the XDF z axis: mmedaddress=0x14BEE, 16 rows x 12 cols, 16-bit,
 * mmedtypeflags=0x02 (LSB first), equation 0.023438 * X, base offset 0. Cell
 * (0,0) is therefore the two bytes at 0x14BEE. Writing 99.9911956 gives raw
 * 99.9911956 / 0.023438 = 4266.2 -> 4266 = 0x10AA -> bytes AA 10.
 */
class BinWriterConcurrentReaderTest {

    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val stock = File("example/me7/bin/8D0907551M-0002.bin")

    private lateinit var dir: File
    private lateinit var bin: File
    private lateinit var kfmirl: TableDefinition
    private lateinit var zOnly: Map3d

    @BeforeTest
    fun setUp() {
        assertTrue(xdf.exists(), "XDF not found: ${xdf.absolutePath}")
        assertTrue(stock.exists(), "BIN not found: ${stock.absolutePath}")
        dir = Files.createTempDirectory("mxt-concurrent-reader").toFile()
        bin = File(dir, "tune.bin")
        stock.copyTo(bin)
        kfmirl = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
            .second.single { it.tableName == "KFMIRL" }
        assertEquals(CELL_ADDRESS, kfmirl.zAxis.address)
        val shown = BinParser.parseToList(ByteArrayInputStream(stock.readBytes()), listOf(kfmirl)).single().second
        val z = Array(shown.zAxis.size) { shown.zAxis[it].copyOf() }
        z[0][0] = NEW_VALUE
        zOnly = Map3d(emptyArray(), emptyArray(), z)
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun stagedLeftovers(): List<String> =
        dir.list().orEmpty().filter { it.startsWith(".mxt-write-") }

    @Test
    fun `write succeeds when another reader holds the BIN open for a moment`() {
        val before = bin.readBytes()
        val holder = FileInputStream(bin)
        holder.read()
        val releaser = thread(name = "bin-reader") {
            Thread.sleep(HOLD_MILLIS)
            holder.close()
        }
        try {
            BinWriter.write(bin, kfmirl, zOnly)
        } finally {
            releaser.join()
        }

        val after = bin.readBytes()
        assertEquals(0xAA.toByte(), after[CELL_ADDRESS], "low byte of raw 4266 at 0x14BEE")
        assertEquals(0x10.toByte(), after[CELL_ADDRESS + 1], "high byte of raw 4266 at 0x14BEF")
        val changed = before.indices.filter { before[it] != after[it] }
        assertTrue(
            changed.all { it == CELL_ADDRESS || it == CELL_ADDRESS + 1 },
            "only cell (0,0) may change, changed offsets: ${changed.take(8)}"
        )
        assertEquals(emptyList(), stagedLeftovers(), "no staged image may be left behind")
    }

    @Test
    @EnabledOnOs(
        OS.WINDOWS,
        disabledReason = "only Windows refuses to rename over a file that is open; POSIX replaces it"
    )
    fun `write that never gets the BIN reports it as in use and leaves it unchanged`() {
        val before = bin.readBytes()
        FileInputStream(bin).use { holder ->
            holder.read()
            val failure = assertFailsWith<java.io.IOException> { BinWriter.write(bin, kfmirl, zOnly) }
            val message = failure.message.orEmpty()
            assertTrue("tune.bin" in message, "the error must name the BIN: $message")
            assertTrue("in use" in message, "the error must say the BIN is in use: $message")
        }
        assertContentEquals(before, bin.readBytes(), "a refused write must leave the BIN byte-identical")
        assertEquals(emptyList(), stagedLeftovers(), "the staged image must be deleted")
    }

    private companion object {
        const val CELL_ADDRESS = 0x14BEE
        const val NEW_VALUE = 99.9911956
        const val HOLD_MILLIS = 300L
    }
}
