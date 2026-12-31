package ui.screens.logs

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import data.logs.ImportResult
import data.model.EcuPlatform
import di.LocalMxTKoin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.RecordedProfileLogCar
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class RecordedProfileLogDetailTest {
    @Test
    fun `ME7 log detail counts the recorded profile's WOT rows`(@TempDir dir: File) =
        checkWotRows(RecordedProfileLogCar(dir, EcuPlatform.ME7))

    @Test
    fun `MED17 log detail counts the recorded profile's WOT rows`(@TempDir dir: File) =
        checkWotRows(RecordedProfileLogCar(dir, EcuPlatform.MED17))

    private fun checkWotRows(fixture: RecordedProfileLogCar) {
        TestCarFixture.unconfined(root = fixture.root, deleteRootOnClose = false).use { app ->
            app.controller.openCar(fixture.car.id)
            val car = app.openCar!!
            assertNull(car.setup.settings)
            val log = assertIs<ImportResult.Imported>(
                app.logLibrary.import(car, 0, listOf(fixture.customLog)).single()
            ).log
            val before = fixture.carJson.readBytes()
            val nav = NavigationState(initialEcuPlatform = fixture.family, initialCarOpen = true).apply {
                openCarSection(CarSection.LogDetail(log.id))
            }
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides app.koin) {
                        MxTTheme(darkTheme = true) {
                            LogDetailScreen(car, log.id, nav)
                        }
                    }
                }
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodes(hasTestTag("log-used-by-ldrpid") and hasText("120 WOT rows", substring = true))
                        .fetchSemanticsNodes().isNotEmpty()
                }
            }
            assertContentEquals(before, fixture.carJson.readBytes())
        }
    }
}
