package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.navigation.NavigationState
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
class PressureSensorsReplayTest : ReplayTestBase() {

    @Test
    fun sentWritesOneCompleteBatchAndRestoresItsOwnFactoryPair() = privateReplay(false)

    @Test
    fun analogWritesOneCompleteBatchFromAnUnmatchedPair() = privateReplay(true)

    private fun privateReplay(analog: Boolean) = PublicLog.only(emptyList()) {
        try {
            exercise(analog)
        } catch (failure: Exception) {
            throw AssertionError(PublicLog.blank(failure.message ?: failure.javaClass.simpleName))
        } catch (failure: AssertionError) {
            throw AssertionError(PublicLog.blank(failure.message ?: "Pressure sensor replay failed"))
        }
    }

    private fun exercise(analog: Boolean) {
        val variant = if (analog) "404H" else "404E"
        val source = PrivateTestData.file("example/med17/$variant/MED17_1_62_STOCK.bin")
        val xdf = PrivateTestData.file("example/med17/$variant/${variant}_normal.xdf")
        val tune = loadTune(
            EcuPlatform.MED17, xdf, source, "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
            xdfReady = { it.isNotEmpty() }, mapsReady = { it.isNotEmpty() },
        )
        val stock = source.readBytes()
        val carId = assertNotNull(tune.fixture.openCar).id
        val rootBin = assertNotNull(tune.fixture.calibration.findRevisionBin(carId, 0))
        val counts = expectedSensorWords(RawXdf(tune.xdfFile), analog)
        val gateway = tune.fixture.binWriter
        val originalCommit = gateway.commitCount.value
        val targetRange = if (analog) 5 else 4
        runReplayUiTest(size = Size(1440f, 940f)) {
            val nav = NavigationState()
            showCarApp(FakeFileChooser(), nav, fixture = tune.fixture)
            openStep(CalibrationStepId.PRESSURE_SENSORS)
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasText("Before the throttle")).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Manifold").assertExists()
            if (analog) onNodeWithTag("pressure-sensors-3-bar").assertIsNotSelected()
            else {
                onNodeWithTag("pressure-sensors-3-bar").assertIsSelected()
                onNodeWithTag("pressure-sensors-5-bar").assertDoesNotExist()
            }

            onNodeWithTag("pressure-sensors-$targetRange-bar").performClick()
            waitForIdle()
            val action = hasText("Write ${counts.size} values to Rev. 1") and hasClickAction()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { onAllNodes(action and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(stock.contentEquals(tune.binFile.readBytes()), "Selecting a preset must leave the draft alone")
            onNode(action).performClick()
            onNode(hasText("No") and hasClickAction()).performClick()
            assertEquals(originalCommit, gateway.commitCount.value)
            assertTrue(stock.contentEquals(tune.binFile.readBytes()), "Cancelling must leave the draft alone")

            onNode(action).performClick()
            onNodeWithTag("write-confirm-yes").performClick()
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                val state = tune.fixture.calibration.state.value
                gateway.commitCount.value == originalCommit + 1 && state.readCommit == state.writeCommit
            }
            val newBytes = tune.binFile.readBytes()
            assertSensorWords(counts, stock, newBytes)
            assertTrue(stock.contentEquals(rootBin.readBytes()) && stock.contentEquals(source.readBytes()),
                "The sensors write must leave Rev. 0 and the user file alone")
            openStep(CalibrationStepId.INJECTORS)
            openStep(CalibrationStepId.PRESSURE_SENSORS)
            onNodeWithTag("pressure-sensors-$targetRange-bar").assertIsSelected()
            assertTrue(onAllNodes(action and isEnabled()).fetchSemanticsNodes().isEmpty(), "A matched preset must not offer another write")

            if (!analog) {
                onNodeWithTag("pressure-sensors-3-bar").performClick()
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { onAllNodes(action and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                onNode(action).performClick()
                onNodeWithTag("write-confirm-yes").performClick()
                waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) { gateway.commitCount.value == originalCommit + 2 }
                assertTrue(stock.contentEquals(tune.binFile.readBytes()), "Factory preset must restore the original words from Rev. 0")
            }
        }
    }
}

/** Independent sheet-derived words, looked up by Bosch symbols in the XDF itself. */
internal fun expectedSensorWords(xdf: RawXdf, analog: Boolean): List<Pair<RawXdf.Table, Long>> {
    val roles = buildMap {
        for (prefix in listOf("PThrVlvUs", "PIntkVUs")) {
            if (analog) {
                put("${prefix}_facCnvnSlopAdc_C", 50000L)
                put("${prefix}_pADCVltgTrfPresOfs_C", -8000L)
            } else {
                put("${prefix}_facCnvnSlopSentB1_C", 863L)
                put("${prefix}_pCnvnOffsSentB1_C", -1322L)
                put("${prefix}_numSentSnsrIdn_C", 7L)
            }
        }
        if (!analog) {
            put("PIntkVUs_facPSentSnsrCnvn_C", 863L)
            put("PIntkVUs_ofsPSentSnsrCnvn_C", -1322L)
        }
        put("PVDMX", if (analog) 65280L else 52480L)
        put("PSRMX", if (analog) 65280L else 52480L)
    }
    return roles.map { (symbol, expected) ->
        val expression = Regex("(?<![A-Za-z0-9_])${Regex.escape(symbol)}(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE)
        val table = xdf.tables.single { expression.containsMatchIn(it.title) || expression.containsMatchIn(it.description) }
        table to expected
    }
}

internal fun assertSensorWords(expected: List<Pair<RawXdf.Table, Long>>, before: ByteArray, after: ByteArray) {
    assertEquals(before.size, after.size)
    for ((table, raw) in expected) assertTrue(table.z.raw(after, 0, 0) == raw, "Wrong stored word for the pressure preset")
    val storage = expected.flatMap { assertNotNull(it.first.z.bytes).toList() }.toSet()
    assertTrue(before.indices.all { it in storage || before[it] == after[it] }, "Pressure preset modified unrelated bytes")
    assertTrue(!before.contentEquals(after), "The pressure preset did not write")
}
