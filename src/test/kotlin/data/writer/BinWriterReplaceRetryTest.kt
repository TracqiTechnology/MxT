package data.writer

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Issue #146: the limits of waiting for a held BIN. The wait is bounded, the
 * refusal says why, and only a refusal that can clear by waiting is retried.
 *
 * On Windows the open stream refuses the rename by itself. POSIX renames over an
 * open file, so there the same refusal is simulated at the rename.
 *
 * Fixture: public ME7 551M XDF + stock BIN, table KFMIRL (see
 * [BinWriterConcurrentReaderTest] for the derivation).
 */
class BinWriterReplaceRetryTest {

    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val stock = File("example/me7/bin/8D0907551M-0002.bin")
    private val onWindows = System.getProperty("os.name").startsWith("Windows")

    private lateinit var dir: File
    private lateinit var bin: File
    private lateinit var kfmirl: TableDefinition
    private lateinit var zOnly: Map3d
    private val defaultRetryMillis = BinWriter.replaceRetryMillis

    @BeforeTest
    fun setUp() {
        assertTrue(xdf.exists(), "XDF not found: ${xdf.absolutePath}")
        assertTrue(stock.exists(), "BIN not found: ${stock.absolutePath}")
        dir = Files.createTempDirectory("mxt-replace-retry").toFile()
        bin = File(dir, "tune.bin")
        stock.copyTo(bin)
        kfmirl = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
            .second.single { it.tableName == "KFMIRL" }
        val shown = BinParser.parseToList(ByteArrayInputStream(stock.readBytes()), listOf(kfmirl)).single().second
        val z = Array(shown.zAxis.size) { shown.zAxis[it].copyOf() }
        z[0][0] = 99.9911956
        zOnly = Map3d(emptyArray(), emptyArray(), z)
    }

    @AfterTest
    fun tearDown() {
        BinWriter.atomicReplace = BinWriter::moveAtomically
        BinWriter.replaceRetryMillis = defaultRetryMillis
        dir.deleteRecursively()
    }

    private fun stagedLeftovers(): List<String> =
        dir.list().orEmpty().filter { it.startsWith(".mxt-write-") }

    @Test
    fun `write that never gets the BIN reports it as in use and leaves it unchanged`() {
        val before = bin.readBytes()
        var attempts = 0
        if (!onWindows) {
            BinWriter.atomicReplace = { _, target ->
                attempts++
                throw AccessDeniedException(target.toString())
            }
        }
        BinWriter.replaceRetryMillis = 500L
        FileInputStream(bin).use { holder ->
            holder.read()
            val failure = assertFailsWith<IOException> { BinWriter.write(bin, kfmirl, zOnly) }
            val message = failure.message.orEmpty()
            assertTrue("tune.bin" in message, "the error must name the BIN: $message")
            assertTrue("in use" in message, "the error must say the BIN is in use: $message")
        }
        if (!onWindows) assertTrue(attempts > 1, "the rename must be retried before giving up, tried $attempts time(s)")
        assertContentEquals(before, bin.readBytes(), "a refused write must leave the BIN byte-identical")
        assertEquals(emptyList(), stagedLeftovers(), "the staged image must be deleted")
    }

    @Test
    fun `a failure that waiting cannot clear is not retried`() {
        val before = bin.readBytes()
        var attempts = 0
        BinWriter.atomicReplace = { source, _ ->
            attempts++
            throw NoSuchFileException(source.toString())
        }
        assertFailsWith<NoSuchFileException> { BinWriter.write(bin, kfmirl, zOnly) }
        assertEquals(1, attempts)
        assertContentEquals(before, bin.readBytes())
        assertEquals(emptyList(), stagedLeftovers(), "the staged image must be deleted")
    }

    @Test
    fun `transient plain FileSystemException sharing violation is retried until rename succeeds`() {
        var attempts = 0
        BinWriter.atomicReplace = { source, target ->
            attempts++
            if (attempts < 3) {
                throw FileSystemException(
                    source.toString(),
                    target.toString(),
                    "The process cannot access the file because it is being used by another process"
                )
            }
            BinWriter.moveAtomically(source, target)
        }
        BinWriter.replaceRetryMillis = 2_000L

        BinWriter.write(bin, kfmirl, zOnly)

        assertEquals(3, attempts, "rename must retry plain FileSystemException until target is free")
        val after = bin.readBytes()
        assertEquals(0xAA.toByte(), after[0x14BEE], "low byte of raw 4266 at 0x14BEE")
        assertEquals(0x10.toByte(), after[0x14BEF], "high byte of raw 4266 at 0x14BEF")
        assertEquals(emptyList(), stagedLeftovers(), "no staged image may be left behind")
    }
}
