package ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import data.parser.bin.BinParser
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.XdfParser
import data.writer.SharedAxisBatch
import data.writer.SharedAxisWriteRefusedException
import domain.math.map.Map3d
import replay.ReplayFixtures
import support.GlobalTestStateSnapshot
import support.nodeText
import java.io.FileInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The shared-axis write confirmation (#133's ui/components/SharedAxisConfirmation.kt)
 * may say the listed maps are resampled onto the new breakpoints only on a path
 * whose Confirm actually resamples them (SharedAxisBatch.build with this branch's
 * resampling body). A path that refuses or leaves a listed map out must not claim
 * it. Data: ME7 551M KFMIOP, whose load axis 0x162E8 KFZWOP and KFZWOP2 share.
 */
@OptIn(ExperimentalTestApi::class)
class SharedAxisConfirmationTextTest {

    companion object {
        private val XDF = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
        private val BIN = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
        private const val RESAMPLED = "resampled onto the new breakpoints"

        // The stock axis stretched to 226.2 % (Me7SharedAxisReplayTest's target).
        private val NEW_LOAD_AXIS = arrayOf(
            9.750208, 19.588805756486753, 30.321821490835937, 58.048778804571334,
            72.35946645037023, 86.67015409616917, 114.39711140990457, 142.12406872363994,
            170.7454440152378, 198.47240132897315, 226.19935864270855
        )
    }

    private lateinit var state: GlobalTestStateSnapshot

    @BeforeTest
    fun setUp() {
        state = GlobalTestStateSnapshot.capture()
        ReplayFixtures.require(XDF)
        ReplayFixtures.require(BIN)
    }

    @AfterTest
    fun tearDown() = state.restore()

    private fun kfmiopWrite(): Triple<List<SharedAxisQuery.SharedAxisImpact>, Pair<data.parser.xdf.TableDefinition, Map3d>, List<Pair<data.parser.xdf.TableDefinition, Map3d>>> {
        val (_, defs) = XdfParser.parseToList(FileInputStream(XDF))
        val merged = BinParser.mergeDefinitions(defs, emptyList())
        val parsed = BinParser.parseToList(FileInputStream(BIN), merged)
        val (def, current) = parsed.first { it.first.tableName == "KFMIOP" }
        val primary = def to Map3d(NEW_LOAD_AXIS, current.yAxis, current.zAxis)
        val impacts = SharedAxisQuery.affectedTables(merged, def, primary.second, current)
        return Triple(impacts, primary, sharedAxisSiblingPairs(impacts, parsed))
    }

    @Test
    fun `a Confirm that builds the resampled batch resamples every listed map`() {
        val (impacts, primary, siblings) = kfmiopWrite()
        assertEquals(setOf("KFZWOP", "KFZWOP2"), impacts.flatMap { it.affectedTables }.toSet())
        assertTrue(confirmResamplesListedMaps(impacts) { SharedAxisBatch.build(primary, siblings) })
    }

    @Test
    fun `a refused, partial or absent Confirm does not resample the listed maps`() {
        val (impacts, primary, siblings) = kfmiopWrite()
        assertFalse(
            confirmResamplesListedMaps(impacts) {
                throw SharedAxisWriteRefusedException(siblings.map { it.first }, "refused")
            },
            "refused path"
        )
        assertFalse(
            confirmResamplesListedMaps(impacts) {
                SharedAxisBatch.build(primary, siblings.filter { it.first.tableName != "KFZWOP2" })
            },
            "KFZWOP2 left out of the batch"
        )
        assertFalse(confirmResamplesListedMaps(impacts, null), "no batch")
    }

    @Test
    fun `the dialog says resampled only when the path resamples`() {
        val (impacts, _, _) = kfmiopWrite()
        runComposeUiTest {
            var resampled by mutableStateOf(true)
            setContent { SharedAxisConfirmationText("Write KFMIOP?", impacts, listedMapsResampled = resampled) }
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
}
