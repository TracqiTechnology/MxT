package ui.screens.ldrpid

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.WriteTarget
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.BoostRunMaps
import domain.model.ldrpid.FixedDutyMeasurements
import domain.model.ldrpid.FixedDutyRevision
import domain.model.ldrpid.LdrpidCalculator
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.port.CalibrationState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.runDesktopComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class FixedDutyProductsTest {
    @Test
    fun `absolute base boost keeps the ambient paired with its rpm despite duplicate breakpoints`() {
        val actual = assertNotNull(finishedSweep().sweepProducts()[FixedDutyMap.CUT]).zAxis
        // The last 2000 rpm row gives 1350 hPa absolute, and 3000 rpm gives 1400 hPa.
        // The 1000 hPa request is below both (base minus 500); 1500 hPa is above both (350).
        assertContentEquals(arrayOf(850.0, 350.0), actual[0])
        assertContentEquals(arrayOf(900.0, 350.0), actual[1])
    }

    @Test
    fun `resolving maps ignores KFTVLDREW and infers missing cut name from baseBoost only`() {
        val axis = AxisDefinition("z", 0, 0x100, 2, 8, 2, 2, "hPa", "10 * X", "X", emptyList())
        val drl = TableDefinition("KFLDRL", "", axis, null, axis) to
            Map3d(arrayOf(0.0, 10.0), arrayOf(2000.0, 3000.0), Array(2) { arrayOf(0.0, 10.0) })
        val fallback = TableDefinition("KFTVLDREW", "", axis, null, axis) to
            Map3d(arrayOf(1400.0, 2000.0), arrayOf(2000.0, 3000.0), Array(2) { arrayOf(8.0, 30.0) })
        val resolved = BoostRunMaps.resolve(listOf(drl, fallback), drl, hack5120 = false)
        assertEquals("KFDLULS", resolved.missingCutName)
        val symbols = finishedSweep().sweepProducts().keys.map { it.symbol }
        assertEquals(listOf("KFDLULS"), symbols)
    }

    @Test
    fun `a typed 5120 baseline reaches the cut map in physical pressure exactly once`() {
        val stock = finishedSweep()
        val proposal = stock.proposal!!
        val curve = proposal.sweepCurve!!
        val halfCurve = curve.copy(older = curve.older.mapValues { (_, cells) ->
            cells.map { it?.copy(boost = it.boost / 2.0, ambient = it.ambient / 2.0) }
        })
        // The tuner entered 500 physical hPa. The measured edit stores 250 in the ECU's units.
        val scaled = stock.copy(
            fixedDuty = stock.fixedDuty!!.copy(pressureHpaPerUnit = 2.0),
            proposal = proposal.copy(sweepCurve = halfCurve, pressureUnit = 0.5),
            measuredBaselineEdits = mapOf(2000.0 to 250.0),
        )
        val cut = assertNotNull(scaled.sweepProducts()[FixedDutyMap.CUT])
        // At the later 2000 rpm breakpoint ambient is 950, so base is 1450 and the 1000 hPa cell is base minus 500.
        assertEquals(950.0, cut.zAxis[0][0])
    }

    private fun finishedSweep(): LdrpidUiState {
        val rpm = arrayOf(2000.0, 2000.0, 3000.0)
        val duty = arrayOf(0.0, 10.0)
        val drl = Map3d(duty, rpm, Array(3) { arrayOf(0.0, 10.0) })
        val imx = Map3d(arrayOf(100.0, 150.0), rpm, Array(3) { arrayOf(20.0, 40.0) })
        val axis = AxisDefinition("z", 0, 0x100, 2, 8, 2, 2, "hPa", "10 * X", "X", emptyList())
        val definition = TableDefinition("KFDLULS", "", axis, null, axis)
        val cut = Map3d(arrayOf(1000.0, 1500.0), arrayOf(2000.0, 3000.0), Array(2) { arrayOf(600.0, 600.0) })
        val cutMap = BoostRunMaps.CutMap("KFDLULS", definition to cut, BoostRunMaps.CutKind.OVER_REQUEST_BY_RPM_AND_REQUEST)
        val maps = BoostRunMaps(
            TableDefinition("KFLDRL", "", null, null, axis) to drl,
            cutMap, null, null, null, null, null, null
        )
        val snapshot = FixedDutyRevision.Snapshot(0, null, maps)
        val curve = FixedDutyMeasurements.Curve(
            rpm = rpm,
            held = emptyMap(),
            older = mapOf(0 to listOf(
                FixedDutyMeasurements.Cell(400.0, 900.0, 4),
                FixedDutyMeasurements.Cell(400.0, 950.0, 4),
                FixedDutyMeasurements.Cell(400.0, 1000.0, 4)
            )),
            nativeDuties = duty
        )
        return LdrpidUiState(
            fixedDuty = FixedDutyContext(maps, FixedDutyRevision.Resolution(snapshot, null, null), 0, false, false, 1.0, 1.0),
            proposal = BoostControlProposal.Proposal(
                BoostControlMode.BOSCH_LINEARIZED_PID,
                LdrpidCalculator.LdrpidResult(drl, drl, drl, imx),
                drl, imx, false, false, null, null, emptyArray(), emptyArray(), 0, false,
                sweepCurve = curve
            )
        )
    }

    private fun sweepWithBaseBoost(heldZeroRun: Boolean): LdrpidUiState {
        val rpm = arrayOf(2000.0, 3000.0, 4000.0)
        val duty = arrayOf(0.0, 10.0)
        val drl = Map3d(duty, rpm, Array(3) { arrayOf(0.0, 10.0) })
        val imx = Map3d(arrayOf(100.0, 150.0), rpm, Array(3) { arrayOf(20.0, 40.0) })
        val axis = AxisDefinition("z", 0, 0x100, 2, 8, 3, 2, "hPa", "10 * X", "X", emptyList())
        val cutDef = TableDefinition("KFDLULS", "", axis, null, axis)
        val cut = Map3d(arrayOf(1000.0, 1500.0), rpm, Array(3) { arrayOf(600.0, 600.0) })
        val cutMap = BoostRunMaps.CutMap("KFDLULS", cutDef to cut, BoostRunMaps.CutKind.OVER_REQUEST_BY_RPM_AND_REQUEST)
        val bbAxis = AxisDefinition("z", 0, 0x200, 2, 8, 3, 2, "hPa", "10 * X", "X", emptyList())
        val bbDef = TableDefinition("KFDPVDPU", "", bbAxis, null, bbAxis)
        val bb = Map3d(arrayOf(900.0, 1000.0), rpm, Array(3) { arrayOf(1200.0, 1300.0) })
        val maps = BoostRunMaps(
            kfldrl = TableDefinition("KFLDRL", "", null, null, axis) to drl,
            cut = cutMap,
            kfldrlLowLift = null,
            kfldimxLowLift = null,
            baseBoost = bbDef to bb,
            baseBoostFactor = null,
            cwmdapp = null,
            tvldmx = null
        )
        val snapshot = FixedDutyRevision.Snapshot(0, null, maps)
        val cells = listOf(
            FixedDutyMeasurements.Cell(400.0, 950.0, 4),
            FixedDutyMeasurements.Cell(450.0, 1000.0, 4),
            FixedDutyMeasurements.Cell(480.0, 1000.0, 4),
        )
        val curve = FixedDutyMeasurements.Curve(
            rpm = rpm,
            held = if (heldZeroRun) mapOf(0 to cells) else emptyMap(),
            older = if (heldZeroRun) emptyMap() else mapOf(0 to cells),
            nativeDuties = duty
        )
        return LdrpidUiState(
            fixedDuty = FixedDutyContext(maps, FixedDutyRevision.Resolution(snapshot, null, null), 0, false, false, 1.0, 1.0),
            proposal = BoostControlProposal.Proposal(
                BoostControlMode.BOSCH_LINEARIZED_PID,
                LdrpidCalculator.LdrpidResult(drl, drl, drl, imx),
                drl, imx, false, false, null, null, emptyArray(), emptyArray(), 0, false,
                sweepCurve = curve
            )
        )
    }

    private fun withVm(tmp: File, block: (LdrpidViewModel) -> Unit) {
        val bin = File(tmp, "test.bin").apply { writeBytes(ByteArray(64)) }
        val cal = FakeCalibrationRepository(CalibrationState(binFile = bin, mapSource = bin))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(UnconfinedTestDispatcher()), cal, logsFactory = { FakeLogSessionRepository() }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, ctx, "fixed-duty-products")
            val vm = scope.get<LdrpidViewModel> { parametersOf(ctx) }
            try {
                block(vm)
            } finally {
                vm.close()
                scope.close()
            }
        } finally {
            koin.close()
        }
    }

    @Test
    fun `without a 0 percent run KFDLULS still uses older logs baseline`() {
        val state = sweepWithBaseBoost(heldZeroRun = false)
        assertFalse(0 in state.sweep.runs)
        val cut = assertNotNull(state.sweepProducts()[FixedDutyMap.CUT], "KFDLULS must still use older logs baseline")
        assertContentEquals(arrayOf(850.0, 350.0), cut.zAxis[0])
        assertContentEquals(arrayOf(950.0, 350.0), cut.zAxis[1])
    }

    @Test
    fun `without a 0 percent run KFDPVDPU is not proposed, takes no edits, and renders file values only`(@TempDir tmp: File) {
        val state = sweepWithBaseBoost(heldZeroRun = false)
        assertFalse(0 in state.sweep.runs)
        assertNull(state.sweepProducts()[FixedDutyMap.BASE_BOOST], "KFDPVDPU must not be proposed without a 0 % run")
        assertNotNull(state.sweepProducts()[FixedDutyMap.CUT], "KFDLULS still comes from older logs")

        withVm(tmp) { vm ->
            val edited = Map3d(arrayOf(900.0, 1000.0), arrayOf(2000.0, 3000.0), Array(2) { arrayOf(1500.0, 1600.0) })
            vm.editSweepMap(FixedDutyMap.BASE_BOOST, edited)
            assertNull(
                vm.uiState.value.sweepEdits[FixedDutyMap.BASE_BOOST],
                "editSweepMap must ignore BASE_BOOST edits without a 0 % run"
            )

            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    MxTTheme(darkTheme = false) {
                        Surface(Modifier.fillMaxSize()) {
                            FixedDutyMapView(state, vm, FixedDutyMap.BASE_BOOST, "KFDPVDPU", "ldrpid-kfdpvdpu", null)
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("ldrpid-kfdpvdpu-original-cell-0-0").assertExists()
                assertEquals(
                    0,
                    onAllNodesWithTag("ldrpid-kfdpvdpu-calculated-cell-0-0").fetchSemanticsNodes().size,
                    "KFDPVDPU must not show an editable calculated table without a 0 % run"
                )
            }
        }
    }

    @Test
    fun `without a 0 percent run ticking BASE_BOOST writes nothing to KFDPVDPU`(@TempDir tmp: File) {
        val base = sweepWithBaseBoost(heldZeroRun = false)
        val ticked = base.copy(sweepTicks = mapOf(FixedDutyMap.BASE_BOOST to true))
        assertFalse(ticked.includes(FixedDutyMap.BASE_BOOST), "includes(BASE_BOOST) must be false without a 0 % run")
        withVm(tmp) { vm ->
            assertFalse(
                "KFDPVDPU" in vm.finishingNames(ticked),
                "finishingNames must exclude KFDPVDPU without a 0 % run: ${vm.finishingNames(ticked)}"
            )
        }
    }

    @Test
    fun `a KFDPVDPU edit offers no tick in the write band once its 0 percent run no longer counts`(@TempDir tmp: File) {
        // Raising Min Throttle Angle can take the rows of a 0 % run away while the map typed with it stays.
        val typed = Map3d(arrayOf(900.0, 1000.0), arrayOf(2000.0, 3000.0, 4000.0), Array(3) { arrayOf(1500.0, 1600.0) })
        withVm(tmp) { vm ->
            for ((heldZeroRun, ticks) in listOf(true to 1, false to 0)) {
                val state = sweepWithBaseBoost(heldZeroRun).copy(sweepEdits = mapOf(FixedDutyMap.BASE_BOOST to typed))
                runDesktopComposeUiTest(width = 1100, height = 800) {
                    setContent {
                        MxTTheme(darkTheme = false) {
                            Surface(Modifier.fillMaxSize()) {
                                FixedDutyBand(state, WriteTarget.ToNewDraft("car", number = 2, parent = 1), vm, null)
                            }
                        }
                    }
                    waitForIdle()
                    onNodeWithTag("ldrpid-write-kfdluls-tick").assertExists()
                    assertEquals(
                        ticks,
                        onAllNodesWithTag("ldrpid-write-kfdpvdpu-tick").fetchSemanticsNodes().size,
                        "KFDPVDPU ticks in the band with a 0 % run = $heldZeroRun"
                    )
                }
            }
        }
    }

    @Test
    fun `with a 0 percent run KFDPVDPU is proposed and included in finishing writes`(@TempDir tmp: File) {
        val state = sweepWithBaseBoost(heldZeroRun = true)
        assertTrue(0 in state.sweep.runs)
        assertNotNull(state.sweepProducts()[FixedDutyMap.BASE_BOOST], "KFDPVDPU must be proposed with a 0 % run")
        assertTrue(state.includes(FixedDutyMap.BASE_BOOST), "includes(BASE_BOOST) must be true with a 0 % run")
        withVm(tmp) { vm ->
            assertTrue(
                "KFDPVDPU" in vm.finishingNames(state),
                "finishingNames must include KFDPVDPU with a 0 % run: ${vm.finishingNames(state)}"
            )
        }
    }
}
