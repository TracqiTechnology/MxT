package ui.components

import data.parser.bin.BinParser
import data.parser.kp.KpHintParser
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import data.writer.SharedAxisBatch
import domain.math.map.Map3d
import domain.model.sharedaxis.SharedAxisWritePlanner
import replay.ReplayFixtures
import java.io.File
import java.io.FileInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #217: the shared-axis dialog may say Confirm resamples the listed maps only for a batch the writer accepts.
 * [SharedAxisWritePlanner.confirmResamplesListedMaps] verifies the batch against the writer so a batch the writer
 * refuses for conflicting bytes (#216) does not get the claim. The data is the 16-bit KFZW BIN with the 2019 XDF
 * and KP, whose load axis 0x10032 the XDF reads at 0.023438 per count and the KP's "KFZW2 16" at 0.0234375.
 */
class SharedAxisConfirmationWriterCheckTest {

    private companion object {
        val XDF = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
        val KP = ReplayFixtures.file("example/me7/kp/8D0907551M-20190711.kp")
        val BIN = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        const val LOAD_AXIS = 0x10032
    }

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        ReplayFixtures.require(XDF)
        ReplayFixtures.require(KP)
        ReplayFixtures.require(BIN)
        tempDir = kotlin.io.path.createTempDirectory("mxt-shared-axis-writer-check").toFile()
    }

    @AfterTest
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    /** A private copy of the BIN, which the dialog's check and the write may read and write; the screens write the shown BIN. */
    private fun shownBin(): File = BIN.copyTo(File(tempDir, "shown.bin"))

    private class KfzwLoadWrite(
        val merged: List<TableDefinition>,
        val parsed: List<Pair<TableDefinition, Map3d>>,
        val impacts: List<SharedAxisQuery.SharedAxisImpact>,
        val primary: Pair<TableDefinition, Map3d>,
        val siblings: List<Pair<TableDefinition, Map3d>>
    )

    /** The KFZW screen's write of "32.9886" over load breakpoint 2 (stock 1152 counts, 27.0006), on the XDF + KP definitions. */
    private fun kfzwLoadWrite(): KfzwLoadWrite {
        val (_, xdfDefs) = XdfParser.parseToList(FileInputStream(XDF))
        val merged = BinParser.mergeDefinitions(xdfDefs, emptyList(), KpHintParser.parseFileDefinitions(KP))
        val parsed = BinParser.parseToList(FileInputStream(BIN), merged)
        val (def, current) = parsed.first { it.first.tableName == "KFZW" && it.first.xAxis?.address == LOAD_AXIS }
        val primary = def to Map3d(current.xAxis.copyOf().also { it[2] = 32.9886 }, current.yAxis, current.zAxis)
        val impacts = SharedAxisQuery.affectedTables(merged, def, primary.second, current)
        return KfzwLoadWrite(merged, parsed, impacts, primary, SharedAxisWritePlanner.siblingPairs(impacts, parsed))
    }

    private fun confirmResamples(
        write: KfzwLoadWrite,
        binFile: File?,
        confirmBatch: () -> List<Pair<TableDefinition, Map3d>>,
    ): Boolean = SharedAxisWritePlanner.confirmResamplesListedMaps(
        impacts = write.impacts,
        tables = write.parsed,
        binFile = binFile,
        confirmBatch = confirmBatch,
        checkBatch = { f, b -> BinWriter.checkBatch(f, b, knownDefinitions = write.merged) },
    )

    @Test
    fun `a batch the writer refuses for conflicting bytes does not resample the listed maps`() {
        val write = kfzwLoadWrite()
        val listed = write.impacts.flatMap { it.affectedTables }.toSet()
        assertTrue("KFZW2 16" in listed && "KFZW2" in listed, "premise: the KP's KFZW2 16 is listed with KFZW2: $listed")
        val bin = shownBin()

        // Every listed map, each at the one value the user typed: the XDF's maps read 32.9886 as 1407 counts
        // (32.9886 / 0.023438 = 1407.48, rounded), the KP's "KFZW2 16" as 1408 (32.9886 / 0.0234375 = 1407.51). The
        // maps are all in the batch, so only the writer can tell it holds two counts for the one breakpoint.
        val refused = listOf(write.primary) + write.siblings.map { (def, current) ->
            def to Map3d(write.primary.second.xAxis, current.yAxis, current.zAxis)
        }
        assertEquals(
            listed, refused.drop(1).map { it.first.tableName }.toSet(), "premise: every listed map is in the batch"
        )
        val refusal = assertFailsWith<IllegalArgumentException> {
            BinWriter.writeBatch(bin, refused, knownDefinitions = write.merged)
        }
        assertTrue("encode conflicting bytes at 0x10036" in refusal.message.orEmpty(), refusal.message)

        assertFalse(confirmResamples(write, bin) { refused }, "the writer refuses this batch")
    }

    @Test
    fun `the batch the shared-axis build returns for the same write is accepted by the writer and resamples the listed maps`() {
        val write = kfzwLoadWrite()
        val bin = shownBin()
        val batch = SharedAxisBatch.build(write.primary, write.siblings)

        assertTrue(confirmResamples(write, bin) { batch }, "the dialog may claim the resample")
        BinWriter.writeBatch(bin, batch, knownDefinitions = write.merged) // accepted: nothing is thrown
    }

    @Test
    fun `no shown BIN to check the batch against does not resample the listed maps`() {
        val write = kfzwLoadWrite()
        val batch = SharedAxisBatch.build(write.primary, write.siblings)

        val missing = File(tempDir, "missing.bin")

        assertFalse(confirmResamples(write, missing) { batch }, "there is no BIN to write")
    }

    @Test
    fun `the check leaves the shown BIN as it was`() {
        val write = kfzwLoadWrite()
        val bin = shownBin()
        val stock = bin.readBytes()
        val batch = SharedAxisBatch.build(write.primary, write.siblings)
        val commits = BinWriter.commitCount.value

        assertTrue(confirmResamples(write, bin) { batch })

        assertTrue(stock.contentEquals(bin.readBytes()), "the dialog's check must not write")
        assertEquals(commits, BinWriter.commitCount.value, "nor count as a write")
    }
}
