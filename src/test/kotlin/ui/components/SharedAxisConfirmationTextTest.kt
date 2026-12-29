package ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import data.parser.bin.BinParser
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import data.writer.SharedAxisBatch
import data.writer.SharedAxisWriteRefusedException
import domain.math.map.Map3d
import domain.model.sharedaxis.SharedAxisWritePlanner
import replay.ReplayFixtures
import support.nodeText
import java.io.File
import java.io.FileInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import support.runComposeUiTest

/**
 * The shared-axis write confirmation may say the listed maps are resampled onto
 * the new breakpoints only on a path whose Confirm actually resamples them
 * (SharedAxisBatch.build with this branch's resampling body). A path that refuses
 * or leaves a listed map out must not claim it. Data: ME7 551M KFMIOP, whose load
 * axis 0x162E8 KFZWOP and KFZWOP2 share.
 */
@OptIn(ExperimentalTestApi::class)
class SharedAxisConfirmationTextTest {

    companion object {
        private val XDF = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
        private val BIN = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
        private const val RESAMPLED = "resampled onto the new breakpoints"

        // The stock axis stretched to 243.2 % (Me7SharedAxisReplayTest's target, the FR rlsol of 2500 mbar; the PLSOL
        // FR fix re-derived it from 226.2 %). The assertions below do not depend on these values, only on their
        // being a different axis from the stock one.
        private val NEW_LOAD_AXIS = arrayOf(
            9.750208, 20.362918121285773, 31.940420071779343, 61.848966777221065,
            77.28563604454583, 92.7223053118706, 122.63085201731232, 152.53939872275407,
            183.4127372574036, 213.32128396284526, 243.22983066828698
        )
    }

    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        ReplayFixtures.require(XDF)
        ReplayFixtures.require(BIN)
    }

    @AfterTest
    fun tearDown() {
        if (::tempDir.isInitialized) tempDir.deleteRecursively()
    }

    /**
     * The BIN the screens write is the shown one, and the dialog only claims a resample for a batch the writer accepts
     * on it (#217): a private copy of the stock BIN is shown, as the temp-copy rule has it.
     */
    private fun showBinCopy(): File {
        tempDir = kotlin.io.path.createTempDirectory("mxt-shared-axis-confirmation").toFile()
        return BIN.copyTo(File(tempDir, BIN.name))
    }

    private data class KfmiopWriteContext(
        val merged: List<TableDefinition>,
        val parsed: List<Pair<TableDefinition, Map3d>>,
        val impacts: List<SharedAxisQuery.SharedAxisImpact>,
        val primary: Pair<TableDefinition, Map3d>,
        val siblings: List<Pair<TableDefinition, Map3d>>,
    )

    private fun kfmiopWrite(): KfmiopWriteContext {
        val (_, defs) = XdfParser.parseToList(FileInputStream(XDF))
        val merged = BinParser.mergeDefinitions(defs, emptyList())
        val parsed = BinParser.parseToList(FileInputStream(BIN), merged)
        val (def, current) = parsed.first { it.first.tableName == "KFMIOP" }
        val primary = def to Map3d(NEW_LOAD_AXIS, current.yAxis, current.zAxis)
        val impacts = SharedAxisQuery.affectedTables(merged, def, primary.second, current)
        return KfmiopWriteContext(
            merged = merged,
            parsed = parsed,
            impacts = impacts,
            primary = primary,
            siblings = SharedAxisWritePlanner.siblingPairs(impacts, parsed),
        )
    }

    @Test
    fun `a Confirm that builds the resampled batch resamples every listed map`() {
        val ctx = kfmiopWrite()
        val binCopy = showBinCopy()
        // #184: KFMDS (DAMOS 0x1E302) is now defined on KFMIOP's axes, so it is listed and resampled too.
        assertEquals(setOf("KFMDS", "KFZWOP", "KFZWOP2"), ctx.impacts.flatMap { it.affectedTables }.toSet())
        assertTrue(
            SharedAxisWritePlanner.confirmResamplesListedMaps(
                impacts = ctx.impacts,
                tables = ctx.parsed,
                binFile = binCopy,
                confirmBatch = { SharedAxisBatch.build(ctx.primary, ctx.siblings) },
                checkBatch = { f, b -> BinWriter.checkBatch(f, b, knownDefinitions = ctx.merged) },
            )
        )
    }

    @Test
    fun `a refused, partial or absent Confirm does not resample the listed maps`() {
        val ctx = kfmiopWrite()
        val binCopy = showBinCopy()
        val check: (File, List<Pair<TableDefinition, Map3d>>) -> Unit = { f, b ->
            BinWriter.checkBatch(f, b, knownDefinitions = ctx.merged)
        }
        assertFalse(
            SharedAxisWritePlanner.confirmResamplesListedMaps(
                impacts = ctx.impacts,
                tables = ctx.parsed,
                binFile = binCopy,
                confirmBatch = {
                    throw SharedAxisWriteRefusedException(ctx.siblings.map { it.first }, "refused")
                },
                checkBatch = check,
            ),
            "refused path"
        )
        assertFalse(
            SharedAxisWritePlanner.confirmResamplesListedMaps(
                impacts = ctx.impacts,
                tables = ctx.parsed,
                binFile = binCopy,
                confirmBatch = {
                    SharedAxisBatch.build(ctx.primary, ctx.siblings.filter { it.first.tableName != "KFZWOP2" })
                },
                checkBatch = check,
            ),
            "KFZWOP2 left out of the batch"
        )
        assertFalse(
            SharedAxisWritePlanner.confirmResamplesListedMaps(
                impacts = ctx.impacts,
                tables = ctx.parsed,
                binFile = binCopy,
                confirmBatch = { emptyList() },
                checkBatch = check,
            ),
            "no batch"
        )
    }

    @Test
    fun `the dialog says resampled only when the path resamples`() {
        val ctx = kfmiopWrite()
        runComposeUiTest {
            var resampled by mutableStateOf(true)
            setContent { SharedAxisConfirmationText("Write KFMIOP?", ctx.impacts, listedMapsResampled = resampled) }
            waitForIdle()
            val yes = nodeText("shared-axis-warning")
            assertTrue(RESAMPLED in yes, yes)
            assertFalse("not resample" in yes || "unchanged" in yes, yes)

            resampled = false
            waitForIdle()
            val no = nodeText("shared-axis-warning")
            assertFalse(RESAMPLED in no, no)
            assertTrue("does not resample the listed maps" in no, no)
        }
    }

    @Test
    fun `tables left as they are show also when no listed map shares the axis`() = runComposeUiTest {
        setContent {
            SharedAxisConfirmationText(
                "Write KFZW?", emptyList(), listedMapsResampled = false,
                leftAsIs = listOf("DS1: 4 tables left as they are"),
            )
        }
        waitForIdle()

        assertEquals("DS1: 4 tables left as they are", nodeText("shared-axis-left-as-is"))
    }

    @Test
    fun `two moved x-axes say the x-axis once instead of repeating the x-axis and the x-axis`() = runComposeUiTest {
        val impacts = listOf(
            data.parser.xdf.SharedAxisQuery.SharedAxisImpact("x", 0x162E8, listOf("KFMDS")),
            data.parser.xdf.SharedAxisQuery.SharedAxisImpact("x", 0x12345, listOf("KFZWMS")),
        )
        setContent {
            SharedAxisConfirmationText("Write KFMIOP and KFZW?", impacts, listedMapsResampled = true)
        }
        waitForIdle()

        val warning = nodeText("shared-axis-warning")
        assertTrue("changes the x-axis stored at an address shared by 2 other map(s)" in warning, warning)
        assertFalse("the x-axis and the x-axis" in warning, warning)
    }
}
