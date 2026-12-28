package ui.screens.a2ltoxdf

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import di.FakeCalibrationRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.port.CalibrationState
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.runComposeUiTest
import ui.theme.MxTTheme
import java.io.File

@OptIn(ExperimentalTestApi::class)
class A2lToXdfParsingStateTddTest {

    @Test
    fun `shows Parsing state instead of 0 CHARACTERISTICs while initial A2L parse is in flight`(@TempDir dir: File) = runComposeUiTest {
        val a2lFile = File(dir, "sample.a2l").apply { writeText("ASAP2_VERSION 1 60\n") }
        val calRepo = FakeCalibrationRepository(
            CalibrationState(
                a2lFile = a2lFile,
                a2lDefinitionsSourceFile = null,
                a2lDefinitions = emptyList(),
                a2lCharacteristicCount = 0,
                a2lParseError = null,
            )
        )
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(Dispatchers.Unconfined), calibration = calRepo))
        )
        try {
            setContent {
                CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                    MxTTheme {
                        A2lToXdfScreen()
                    }
                }
            }
            waitForIdle()
            val parsingNodes = onAllNodesWithText("Parsing sample.a2l", substring = true).fetchSemanticsNodes()
            val zeroNodes = onAllNodesWithText("0 CHARACTERISTICs", substring = true).fetchSemanticsNodes()
            assertTrue(
                parsingNodes.isNotEmpty(),
                "Expected 'Parsing sample.a2l' while a2lDefinitionsSourceFile is null (in-flight parse)"
            )
            assertTrue(
                zeroNodes.isEmpty(),
                "Must not display '0 CHARACTERISTICs' green-check state while initial A2L parse is in flight"
            )
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `treats non-canonical and canonical paths to the same A2L file as already parsed`(@TempDir dir: File) = runComposeUiTest {
        val subDir = File(dir, "sub").apply { mkdirs() }
        val canonicalA2l = File(dir, "sample.a2l").apply { writeText("ASAP2_VERSION 1 60\n") }
        val nonCanonicalA2l = File(subDir, "../sample.a2l")
        val calRepo = FakeCalibrationRepository(
            CalibrationState(
                a2lFile = nonCanonicalA2l,
                a2lDefinitionsSourceFile = canonicalA2l,
                a2lDefinitions = emptyList(),
                a2lCharacteristicCount = 42,
                a2lParseError = null,
            )
        )
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(Dispatchers.Unconfined), calibration = calRepo))
        )
        try {
            setContent {
                CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                    MxTTheme {
                        A2lToXdfScreen()
                    }
                }
            }
            waitForIdle()
            val parsingNodes = onAllNodesWithText("Parsing sample.a2l", substring = true).fetchSemanticsNodes()
            val parsedNodes = onAllNodesWithText("42 CHARACTERISTICs", substring = true).fetchSemanticsNodes()
            assertTrue(
                parsingNodes.isEmpty(),
                "Non-canonical path pointing to the same canonical A2L must not stay stuck in Parsing state"
            )
            assertTrue(
                parsedNodes.isNotEmpty(),
                "Expected '42 CHARACTERISTICs' when a2lFile and a2lDefinitionsSourceFile share canonicalFile"
            )
        } finally {
            koinApp.close()
        }
    }
}
