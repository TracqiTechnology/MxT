package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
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
    fun sentWritesTheEightTypedConstantsAndNothingElse() = privateReplay(false)

    @Test
    fun analogWritesTheEightTypedConstantsAndNothingElse() = privateReplay(true)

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
        val edits = sensorEdits(RawXdf(tune.xdfFile), stock, analog)
        val words = edits.flatMap { it.words }
        assertEquals(8, words.size)
        val gateway = tune.fixture.binWriter
        val originalCommit = gateway.commitCount.value
        runReplayUiTest(size = Size(1440f, 940f)) {
            val nav = NavigationState()
            showCarApp(FakeFileChooser(), nav, fixture = tune.fixture)
            openStep(CalibrationStepId.PRESSURE_SENSORS)
            waitUntil(timeoutMillis = REPARSE_TIMEOUT_MS) {
                onAllNodes(hasText("Before the throttle")).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Manifold").assertExists()
            val action = hasText("Write 8 values to Rev. 1") and hasClickAction()
            onNode(action and isEnabled()).assertExists()

            typeSensors(edits)
            assertTrue(stock.contentEquals(tune.binFile.readBytes()), "Typing must leave the draft alone")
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
            assertSensorWords(words, stock, tune.binFile.readBytes())
            assertTrue(stock.contentEquals(rootBin.readBytes()) && stock.contentEquals(source.readBytes()),
                "The sensors write must leave Rev. 0 and the user file alone")

            openStep(CalibrationStepId.INJECTORS)
            openStep(CalibrationStepId.PRESSURE_SENSORS)
            onNodeWithTag("pressure-sensors-reset-manifold").assertDoesNotExist()
            val written = tune.binFile.readBytes()
            onNode(action and isEnabled()).performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").assertDoesNotExist()
            onNodeWithText("Nothing changed").assertExists()
            assertEquals(originalCommit + 1, gateway.commitCount.value)
            assertTrue(written.contentEquals(tune.binFile.readBytes()))
        }
    }
}

/** A value typed into one field, and the word each of its constants must then hold. */
internal data class SensorEdit(val field: String, val text: String, val words: List<Pair<RawXdf.Table, Long>>)

/**
 * New values for the eight constants, each a few counts from the manifold or throttle word in [stock]: the text comes
 * from the XDF's own equation, so MxT's parser and writer have no say in what is expected.
 */
@OptIn(ExperimentalTestApi::class)
internal fun sensorEdits(xdf: RawXdf, stock: ByteArray, analog: Boolean): List<SensorEdit> {
    fun table(symbol: String): RawXdf.Table {
        val expression = Regex("(?<![A-Za-z0-9_])${Regex.escape(symbol)}(?![A-Za-z0-9_])", RegexOption.IGNORE_CASE)
        return xdf.tables.single { expression.containsMatchIn(it.title) || expression.containsMatchIn(it.description) }
    }
    fun edit(field: String, counts: Long, vararg symbols: String): SensorEdit {
        val tables = symbols.map(::table)
        val raw = tables.first().z.raw(stock, 0, 0) + counts
        val text = tables.first().z.value(raw.toDouble()).toBigDecimal().toPlainString()
        return SensorEdit("pressure-sensors-$field", text, tables.map { it to raw })
    }
    return listOf("manifold" to "PIntkVUs", "throttle" to "PThrVlvUs").flatMap { (card, prefix) ->
        val manifold = prefix == "PIntkVUs"
        if (analog) {
            listOf(
                edit("$card-factor", 5, "${prefix}_facCnvnSlopAdc_C"),
                edit("$card-offset", 5, "${prefix}_pADCVltgTrfPresOfs_C"),
                edit("$card-upper", -3, "${prefix}_uThresMax_C"),
                edit("$card-lower", 3, "${prefix}_uThresMin_C"),
            )
        } else {
            listOfNotNull(
                edit("$card-factor", 5, *listOfNotNull("${prefix}_facCnvnSlopSentB1_C",
                    "PIntkVUs_facPSentSnsrCnvn_C".takeIf { manifold }).toTypedArray()),
                edit("$card-offset", 5, *listOfNotNull("${prefix}_pCnvnOffsSentB1_C",
                    "PIntkVUs_ofsPSentSnsrCnvn_C".takeIf { manifold }).toTypedArray()),
                edit("$card-type", 1, "${prefix}_numSentSnsrIdn_C"),
            )
        }
    }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.typeSensors(edits: List<SensorEdit>) {
    for (edit in edits) onNodeWithTag(edit.field).performScrollTo().performTextReplacement(edit.text)
    waitForIdle()
}

internal fun assertSensorWords(expected: List<Pair<RawXdf.Table, Long>>, before: ByteArray, after: ByteArray) {
    assertEquals(before.size, after.size)
    for ((table, raw) in expected) assertTrue(table.z.raw(after, 0, 0) == raw, "Wrong stored word for a typed constant")
    val storage = expected.flatMap { assertNotNull(it.first.z.bytes).toList() }.toSet()
    assertTrue(before.indices.all { it in storage || before[it] == after[it] }, "The sensor write modified other bytes")
    assertTrue(!before.contentEquals(after), "The sensors did not write")
}
