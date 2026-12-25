package ui.screens.kfmirl

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import di.FakeCalibrationRepository
import di.TestDispatcherProvider
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import kotlinx.coroutines.Dispatchers
import org.koin.dsl.module
import support.TestCarFixture
import support.nodeText
import support.textsContaining
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bug #15: the DS1 scalar path rescales KFMIRL's torque x-axis; a target max
 * load whose rescaled axis exceeds the encodable maximum must be REFUSED with
 * that exact reason (clamping breakpoints would create duplicates the writer
 * rejects anyway).
 *
 * Constructed definitions (this is not a reproduction test): torque axis is
 * 16-bit unsigned, eq X*0.00152587890625 → hand-derived max
 * 65535 * 100 / 65536 = 99.99847412109375 %.
 */
@OptIn(ExperimentalTestApi::class)
class KfmirlScalarAxisRefusalTest {

    private lateinit var fixture: TestCarFixture

    private fun axis(id: String, address: Int, count: Int, equation: String, sizeBits: Int = 16) =
        AxisDefinition(
            id = id, type = 0, address = address, indexCount = count,
            sizeBits = sizeBits, rowCount = 0, columnCount = 0, unit = "%",
            equation = equation, varId = "X", axisValues = emptyList()
        )

    private val kfmiopDef = TableDefinition(
        "KFMIOP scalar", "", null, null,
        axis("z", 0x100, 0, "X*0.0234375").copy(rowCount = 1, columnCount = 1)
    )
    private val kfmirlDef = TableDefinition(
        "KFMIRL", "",
        axis("x", 0x200, 3, "X*0.00152587890625"),
        axis("y", 0x300, 2, "X*0.25"),
        axis("z", 0x400, 0, "X*0.0234375").copy(rowCount = 2, columnCount = 3)
    )

    private val kfmiopMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(400.0)))
    private val kfmirlMap = Map3d(
        arrayOf(10.0, 50.0, 99.0),
        arrayOf(1000.0, 2000.0),
        arrayOf(arrayOf(50.0, 100.0, 150.0), arrayOf(60.0, 110.0, 160.0))
    )

    @BeforeTest
    fun setUp() {
        val fakeCal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfmiopDef to kfmiopMap, kfmirlDef to kfmirlMap),
                tableDefinitions = listOf(kfmiopDef, kfmirlDef),
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFMIOP, kfmiopDef to kfmiopMap)
            assignSlot(CalibrationMapSlot.KFMIRL, kfmirlDef to kfmirlMap)
        }
        fixture = TestCarFixture(
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { fakeCal } }),
        )
        fixture.openCar(family = EcuPlatform.MED17, bin = null, openDraft = false)
    }

    @AfterTest
    fun tearDown() {
        if (::fixture.isInitialized) fixture.close()
    }

    @Test
    fun scalarPathRefusesUnencodableTorqueAxisWithReason() = runComposeUiTest {
        setContent { fixture.ProvideKoin { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIRL) } }
        waitForIdle()

        // Untouched, KFMIRL stays out of the write. The target typed is the KFMIOP scalar (400 %): stretching the torque
        // axis [10, 50, 99] to end at 400 gives 10, 10 + 40/89 * 390 = 185.281
        // and 400: the last two exceed the encodable max 99.998474 %.
        assertEquals(0, textsContaining("exceeds the maximum encodable").size)
        onNodeWithTag("kfmiop-scalar-value").performTextReplacement("400")
        waitForIdle()
        val shown = textsContaining("exceeds the maximum encodable")
        assertEquals(1, shown.size, "the scalar path must refuse the unencodable torque axis and say why")
        val reason = shown.single()
        assertTrue("99.998 %" in reason, "reason must give the encodable maximum: $reason")
        assertTrue("185.281 %, 400.000 %" in reason, "reason must list the offending breakpoints: $reason")
        assertTrue("10.000" !in reason, "an encodable breakpoint is not offending: $reason")
        assertTrue("MDNORM" in reason && "torque scale" in reason, "reason must point at MDNORM: $reason")
        assertTrue("check MDNORM or reduce the target max load" in reason, reason)

        val status = nodeText("write-target-reason")
        assertTrue(
            status.contains("exceeds the maximum encodable"),
            "scalar path must refuse with the encodable-max reason, got: $status"
        )
        onNodeWithText("Write", substring = true).assertIsNotEnabled()
    }
}
