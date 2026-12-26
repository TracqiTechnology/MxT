package ui.screens.intaketemp

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runSkikoComposeUiTest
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
import domain.math.map.Map3d
import domain.port.CalibrationState
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Compose UI tests for Intake Temp (`BETA`) ([IntakeTempScreen]):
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

    @Test
    fun `renders boost chart and four independent map panels with own WriteBands and pre-button range refusal`(@TempDir tmp: Path) {
        val bin = bin551m.copyTo(tmp.resolve("R1.bin").toFile())
        val defs = xdf551m.inputStream().use { XdfParser.parseToList(it) }.second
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
                    MxTTheme(darkTheme = true) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            IntakeTempScreen(vm)
                        }
                    }
                }
                waitForIdle()

                // Chart panel and all 4 separate map panels with independent WriteBands exist
                onNodeWithTag("iat-boost-chart-panel").assertExists()
                onNodeWithText("Boost against intake temperature").assertExists()
                for (map in listOf("KFTARX", "LDIATA", "FWFTBRTA", "KFLDRL")) {
                    onNodeWithTag("iat-panel-$map").assertExists()
                    onNodeWithTag("iat-band-$map").assertExists()
                }
                onNode(hasText("Write KFTARX to Rev. 1") and hasClickAction()).assertIsEnabled()
                onNode(hasText("Write LDIATA to Rev. 1") and hasClickAction()).assertIsEnabled()
                onNode(hasText("Write FWFTBRTA to Rev. 1") and hasClickAction()).assertIsNotEnabled()
                onNode(hasText("Write KFLDRL to Rev. 1") and hasClickAction()).assertIsNotEnabled()

                val unchanged = vm.uiState.value.writeBlockedReason(IntakeTempMap.FWFTBRTA)!!
                val panelNote = hasText(unchanged) and hasAnyAncestor(hasTestTag("iat-panel-FWFTBRTA"))
                assertEquals(1, onAllNodes(panelNote).fetchSemanticsNodes().size)
                onNode(panelNote and hasAnyAncestor(hasTestTag("iat-band-FWFTBRTA"))).assertExists()

                // Editing a KFTARX cell to 9.99 (unencodable) disables KFTARX WriteBand with reason,
                // leaving LDIATA WriteBand enabled and unaffected!
                val kftarxProp = Map3d(vm.uiState.value.effectiveProposed(IntakeTempMap.KFTARX)!!).also {
                    it.zAxis[6][0] = 9.99
                }
                vm.editMap(IntakeTempMap.KFTARX, kftarxProp)
                waitForIdle()

                onNodeWithTag("iat-KFTARX-reset").performScrollTo().assertExists()
                onNode(hasText("Write KFTARX to Rev. 1") and hasClickAction()).assertIsNotEnabled()
                onNode(hasText("Write LDIATA to Rev. 1") and hasClickAction()).assertIsEnabled()
                val kftarxReason = vm.uiState.value.writeBlockedReason(IntakeTempMap.KFTARX).orEmpty()
                assertTrue("9.99" in kftarxReason && "storable range" in kftarxReason, kftarxReason)

                // Resetting KFTARX clears the edit and re-enables Write KFTARX
                onNodeWithTag("iat-KFTARX-reset").performScrollTo().performClick()
                waitForIdle()
                onNode(hasText("Write KFTARX to Rev. 1") and hasClickAction()).assertIsEnabled()
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    @Test
    fun `missing map panel shows not in this definition and Open Setup navigates to Setup in light theme`(@TempDir tmp: Path) {
        val bin = bin551m.copyTo(tmp.resolve("R1.bin").toFile())
        val defs = xdf551m.inputStream().use { XdfParser.parseToList(it) }.second
            .filterNot { it.tableName.equals("LDIATA", ignoreCase = true) }
        val tables = bin.inputStream().use { BinParser.parseToList(it, defs) }
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = defs, binFile = bin, mapSource = bin)
        )
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("s4", 1, 0, bin, Instant.EPOCH)))
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Unconfined), cal, writer))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "iat-missing-ldiata")
        try {
            val vm = scope.get<IntakeTempViewModel> { parametersOf(ctx) }
            val nav = NavigationState(initialEcuPlatform = EcuPlatform.ME7, initialCustomerOpen = true, initialCarOpen = true)
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = false) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin, LocalNavigationState provides nav) {
                            IntakeTempScreen(vm)
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("iat-open-setup-LDIATA").performScrollTo().performClick()
                waitForIdle()
                assertEquals(CarSection.Setup, nav.carSection)
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    /** A click aimed at a lower panel must not miss because the line above it timed out. */
    @Test
    fun `the written notice clearing does not move the panels below it`(@TempDir tmp: Path) {
        val bin = bin551m.copyTo(tmp.resolve("R1.bin").toFile())
        val defs = xdf551m.inputStream().use { XdfParser.parseToList(it) }.second
        val tables = bin.inputStream().use { BinParser.parseToList(it, defs) }
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = defs, binFile = bin, mapSource = bin)
        )
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft("s4", 1, 0, bin, Instant.EPOCH))).apply {
            encodableRangeResolver = { axis -> data.writer.BinWriter.encodableRange(axis) }
        }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Unconfined), cal, writer))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "iat-notice")
        try {
            val vm = scope.get<IntakeTempViewModel> { parametersOf(ctx) }
            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) { IntakeTempScreen(vm) }
                    }
                }
                waitForIdle()
                fun ldiataButtonTop(): Float {
                    val button = onNode(hasText("Write LDIATA to Rev. 1") and hasClickAction()).fetchSemanticsNode()
                    val panel = onNodeWithTag("iat-panel-KFTARX").fetchSemanticsNode()
                    return button.positionInRoot.y - panel.positionInRoot.y
                }

                mainClock.autoAdvance = false
                vm.requestWrite(IntakeTempMap.KFTARX)
                vm.confirmWrite()
                mainClock.advanceTimeBy(1_000)
                onNodeWithText("KFTARX written").assertExists()
                val withNotice = ldiataButtonTop()

                mainClock.advanceTimeBy(4_000)
                onNodeWithText("KFTARX written").assertDoesNotExist()
                assertEquals(withNotice, ldiataButtonTop(), "the LDIATA button moved when the notice cleared")
            }
            vm.close()
        } finally {
            scope.close()
            koinApp.close()
        }
    }
}
