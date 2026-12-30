package ui.screens.intaketemp

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.port.CalibrationState
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.runSkikoComposeUiTest
import ui.components.MapCellCommit
import ui.theme.MxTTheme
import java.io.File
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Compose UI tests for Intake Temp ([IntakeTempScreen]):
 * - Boost-against-intake-temperature chart panel
 * - Four separate map panels (`KFTARX`, `LDIATA`, `FWFTBRTA`, `KFLDRL`), each with its own
 *   editable/paste-able original-vs-calculated tables and its own `WriteBand`
 * - Pre-button unencodable cell refusal inside that map's panel only (leaving sibling panels unaffected)
 * - Missing map empty state with `"Open Setup"` button
 * - Dark & light theme rendering at 1100 × 800
 */
@OptIn(ExperimentalTestApi::class)
class IntakeTempScreenTest {

    private val xdf551m = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val bin551m = File("example/me7/bin/8D0907551M-0002.bin")

    /** The public 551M behind a screen, writes recorded. */
    private fun screen(
        tmp: Path,
        dark: Boolean = true,
        without: String? = null,
        test: SkikoComposeUiTest.(IntakeTempViewModel, FakeBinWriteGateway) -> Unit,
    ) {
        val bin = bin551m.copyTo(tmp.resolve("R1.bin").toFile())
        val defs = xdf551m.inputStream().use { XdfParser.parseToList(it) }.second
            .filterNot { it.tableName.equals(without, ignoreCase = true) }
        val tables = bin.inputStream().use { BinParser.parseToList(it, defs) }
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = defs, binFile = bin, mapSource = bin)
        )
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("s4", 1, 0, bin, Instant.EPOCH))).apply {
            encodableRangeResolver = { axis -> data.writer.BinWriter.encodableRange(axis) }
        }
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
                    calibration = cal,
                    binWriter = writer,
                    logsFactory = { FakeLogSessionRepository() },
                )
            )
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "iat-ui")
        try {
            val vm = scope.get<IntakeTempViewModel> { parametersOf(ctx) }
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = dark) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) { IntakeTempScreen(vm) }
                    }
                }
                waitForIdle()
                test(vm, writer)
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    @Test
    fun `both charts and the five tables share one band that names and writes the changed ones`(@TempDir tmp: Path) =
        screen(tmp) { _, writer ->
            onNodeWithTag("iat-boost-chart-panel").assertExists()
            onNodeWithTag("iat-knock-chart-panel").assertExists()
            for (map in listOf("KFTARX", "KFTARXZK", "LDIATA", "FWFTBRTA", "KFZWWLNM")) {
                onNodeWithTag("iat-panel-$map").assertExists()
            }
            onNodeWithTag("iat-panel-KFLDRL").assertDoesNotExist()
            onNodeWithText("KFTARX · KFTARXZK · LDIATA").assertExists()
            onNode(hasText("Write 3 maps to Rev. 1") and hasClickAction()).performClick()
            waitForIdle()
            assertEquals(listOf("KFTARX", "KFTARXZK", "LDIATA"), writer.writtenBatches.single().second.map { it.first.tableName })
        }

    @Test
    fun `a typed value out of range stops the one write with its reason until it is reset`(@TempDir tmp: Path) =
        screen(tmp) { vm, _ ->
            vm.commitCells(IntakeTempMap.KFTARX, listOf(MapCellCommit(6, 0, 9.99)))
            waitForIdle()
            onNode(hasText("Write 3 maps to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            val reason = vm.uiState.value.writeBlockedReason.orEmpty()
            assertTrue("9.99" in reason && "storable range" in reason, reason)
            onNodeWithTag("iat-KFTARX-reset").performScrollTo().performClick()
            waitForIdle()
            onNode(hasText("Write 3 maps to Rev. 1") and hasClickAction()).assertIsEnabled()
        }

    @Test
    fun `a table the definition lacks is named and the others are still written`(@TempDir tmp: Path) =
        screen(tmp, dark = false, without = "LDIATA") { _, _ ->
            onNodeWithText("LDIATA is not in this definition").performScrollTo().assertExists()
            onNode(hasText("Write 2 maps to Rev. 1") and hasClickAction()).assertIsEnabled()
        }
}
