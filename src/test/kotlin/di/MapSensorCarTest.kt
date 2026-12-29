package di

import data.model.EcuPlatform
import data.project.CarContext
import data.project.CarHardware
import data.project.MapSensorConstants
import data.project.MapSensorPoints
import domain.model.me7.shownMapSensorRange
import domain.port.BinWriteOutcome
import domain.session.CarFlowService
import domain.session.CarSession
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAP_SENSOR
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.screens.me7maps.MapSensorField
import ui.screens.me7maps.Me7ProtectionViewModel
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The car's ME7 MAP sensor: what MAP Sensor, Setup and the step's dot read, and what a write does to a 551M. */
class MapSensorCarTest {

    private fun dslgradRaw(bin: ByteArray) = word(bin, 0x13DEC)
    private fun dslofsRaw(bin: ByteArray) = word(bin, 0x13DEE).toShort().toInt()
    private fun word(bin: ByteArray, at: Int) = (bin[at].toInt() and 0xFF) or ((bin[at + 1].toInt() and 0xFF) shl 8)

    private fun withCar(
        tmp: File,
        hardware: CarHardware = CarHardware(),
        test: (TestCarFixture, CarSession, CarFlowService, Me7ProtectionViewModel) -> Unit,
    ) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(tmp, "551M.bin"))
        val fixture = TestCarFixture.unconfined()
        try {
            fixture.openCar(
                family = EcuPlatform.ME7,
                bin = bin,
                xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"),
                openDraft = true,
            )
            fixture.settings.updateHardware { hardware }
            val context = CarContext.forCar(checkNotNull(fixture.openCar))
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, context)
            try {
                val vm = scope.get<Me7ProtectionViewModel> { parametersOf(context) }
                test(fixture, session, scope.get<CarFlowService>(), vm)
                vm.close()
            } finally {
                scope.close()
            }
        } finally {
            fixture.close()
        }
    }

    private fun CarFlowService.await(status: StepStatus) = runBlocking {
        withTimeout(60_000) { state.first { it.settled && it.status(MAP_SENSOR) == status } }
    }

    @Test
    fun `typed constants keep the dot waiting until written, then only their two words changed`(@TempDir tmp: File) =
        withCar(tmp) { fixture, session, flow, vm ->
            val draft = checkNotNull(fixture.workspace.state.value.openDraft).binFile
            val before = draft.readBytes()
            flow.start()

            vm.updateDslgrad("700")
            vm.updateDslofs("-25.00032")
            assertEquals(MapSensorConstants(700.0, -25.00032), fixture.settings.hardware.value.mapSensorConstants)
            flow.await(StepStatus.READY)
            assertEquals(listOf("DSLGRAD", "DSLOFS"), vm.uiState.value.changedConstants)

            vm.requestMapSensorWrite(session.binWriter.resolveWriteTarget())
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())

            // The XDF's equations: DSLGRAD = raw / 64, DSLOFS = raw * 0.039063, signed. 700 * 64, and -640 counts.
            val written = draft.readBytes()
            assertEquals(44800, dslgradRaw(written))
            assertEquals(-640, dslofsRaw(written))
            // ME7's checksums, each with its inverse, which every write corrects.
            val checksums = (0x1FC1A..0x1FC21) + (0x1FDBA..0x1FDC1) + (0xFFFE0..0xFFFE7) + (0x7A866..0x7A869)
            assertEquals(before.size, written.size)
            assertEquals(
                emptyList(),
                before.indices.filter { before[it] != written[it] && it !in 0x13DEC..0x13DEF && it !in checksums },
            )

            // The dot and the page agree afterwards, and a second write has nothing to change.
            runBlocking {
                withTimeout(60_000) { vm.uiState.first { it.changedConstants.isEmpty() } }
                withTimeout(60_000) { flow.state.first { it.settled && it.status(MAP_SENSOR) != StepStatus.READY } }
            }
            val commits = session.binWriter.commitCount.value
            vm.requestMapSensorWrite(session.binWriter.resolveWriteTarget())
            assertNull(vm.uiState.value.pendingWrite)
            assertEquals(commits, session.binWriter.commitCount.value)
            assertContentEquals(written, draft.readBytes())
        }

    @Test
    fun `one changed constant writes its own word only`(@TempDir tmp: File) =
        withCar(tmp) { fixture, session, _, vm ->
            val draft = checkNotNull(fixture.workspace.state.value.openDraft).binFile
            val before = draft.readBytes()

            vm.updateDslgrad("700")
            assertEquals(listOf("DSLGRAD"), vm.uiState.value.changedConstants)
            vm.requestMapSensorWrite(session.binWriter.resolveWriteTarget())
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())

            val written = draft.readBytes()
            assertEquals(44800, dslgradRaw(written))
            assertEquals(dslofsRaw(before), dslofsRaw(written))
        }

    @Test
    fun `a range saves its points in one change and a range MxT does not know proposes nothing`(@TempDir tmp: File) =
        withCar(tmp) { fixture, _, flow, vm ->
            val changes = mutableListOf<CarHardware>()
            flow.start()

            vm.updateRange("4000")
            changes += fixture.settings.hardware.value
            assertEquals(4000.0, changes.last().mapSensorRangeMbar)
            assertEquals(MapSensorPoints(0.40, 200.0, 4.65, 4000.0), changes.last().mapSensor)
            flow.await(StepStatus.READY)

            vm.updateRange("3500")
            assertEquals(3500.0, fixture.settings.hardware.value.mapSensorRangeMbar)
            assertNull(fixture.settings.hardware.value.mapSensor)
            assertEquals(emptyList(), vm.uiState.value.changedConstants)
            assertEquals("199.99", vm.uiState.value.p1Text, "The file's own line, no invented one")
            runBlocking {
                withTimeout(60_000) { flow.state.first { it.settled && it.status(MAP_SENSOR) != StepStatus.READY } }
            }
        }

    @Test
    fun `a car with points only shows the range Setup shows`(@TempDir tmp: File) {
        val points = MapSensorPoints(0.40, 200.0, 4.65, 3333.4)
        withCar(tmp, CarHardware(mapSensor = points)) { fixture, _, _, vm ->
            assertEquals("3333", vm.uiState.value.rangeText)
            assertEquals(3333.0, shownMapSensorRange(fixture.settings.hardware.value))
        }
    }

    @Test
    fun `a car with a range only shows it, with the file's line`(@TempDir tmp: File) =
        withCar(tmp, CarHardware(mapSensorRangeMbar = 3500.0)) { fixture, _, _, vm ->
            assertEquals("3500", vm.uiState.value.rangeText)
            assertEquals("2499.24", vm.uiState.value.p2Text)
            assertEquals(3500.0, shownMapSensorRange(fixture.settings.hardware.value))
            assertEquals(setOf(MapSensorField.RANGE), vm.uiState.value.typedFields)
        }

    @Test
    fun `a range's constants are written once, then the page and the dot are quiet`(@TempDir tmp: File) =
        withCar(tmp) { fixture, session, flow, vm ->
            val draft = checkNotNull(fixture.workspace.state.value.openDraft).binFile
            flow.start()
            vm.updateRange("3000")
            flow.await(StepStatus.READY)

            vm.requestMapSensorWrite(session.binWriter.resolveWriteTarget())
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())

            // 2800 mbar over 4.25 V is 658.82 hPa/V, 42164.7 counts of 1/64: the writer picks one of the two.
            val written = draft.readBytes()
            assertTrue(dslgradRaw(written) == 42164 || dslgradRaw(written) == 42165, "was ${dslgradRaw(written)}")
            assertEquals(-1626, dslofsRaw(written))
            assertQuiet(session, flow, vm, draft)
        }

    @Test
    fun `typed values between two counts are written once, then the page and the dot are quiet`(@TempDir tmp: File) =
        withCar(tmp) { fixture, session, flow, vm ->
            val draft = checkNotNull(fixture.workspace.state.value.openDraft).binFile
            flow.start()
            // A third of a count past 700 = 44800 / 64 and past -25.00032 = -640 * 0.039063.
            vm.updateDslgrad("700.0052")
            vm.updateDslofs("-25.0133")
            flow.await(StepStatus.READY)

            vm.requestMapSensorWrite(session.binWriter.resolveWriteTarget())
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())

            assertEquals(44800, dslgradRaw(draft.readBytes()))
            assertEquals(-640, dslofsRaw(draft.readBytes()))
            assertQuiet(session, flow, vm, draft)
        }

    @Test
    fun `a gradient the file would hold as zero is refused, typed or from the points`(@TempDir tmp: File) =
        withCar(tmp) { fixture, session, flow, vm ->
            val draft = checkNotNull(fixture.workspace.state.value.openDraft).binFile
            val before = draft.readBytes()
            flow.start()

            fun assertRefused() {
                assertEquals("DSLGRAD cannot be stored", vm.uiState.value.mapSensorRefusalReason)
                vm.requestMapSensorWrite(session.binWriter.resolveWriteTarget())
                assertNull(vm.uiState.value.pendingWrite)
                assertContentEquals(before, draft.readBytes())
                runBlocking {
                    withTimeout(20_000) { flow.state.first { it.settled && it.status(MAP_SENSOR) != StepStatus.READY } }
                }
            }
            vm.updateDslgrad("700")
            flow.await(StepStatus.READY)
            // A sixteenth of a count.
            vm.updateDslgrad("0.001")
            assertRefused()

            vm.updateDslgrad("700")
            flow.await(StepStatus.READY)
            // 0.02 hPa over 4.25 V from the file's P1 of 199.99.
            vm.updateP2("200.01")
            assertRefused()
        }

    private fun assertQuiet(session: CarSession, flow: CarFlowService, vm: Me7ProtectionViewModel, draft: File) {
        runBlocking {
            withTimeout(20_000) { vm.uiState.first { it.changedConstants.isEmpty() } }
            withTimeout(20_000) { flow.state.first { it.settled && it.status(MAP_SENSOR) != StepStatus.READY } }
        }
        val written = draft.readBytes()
        val commits = session.binWriter.commitCount.value
        vm.requestMapSensorWrite(session.binWriter.resolveWriteTarget())
        assertNull(vm.uiState.value.pendingWrite)
        assertEquals(commits, session.binWriter.commitCount.value)
        assertContentEquals(written, draft.readBytes())
    }

    @Test
    fun `a car file from before typed constants opens`() {
        val old = """{"injectorCcMin":349.0,"mapSensor":{"v1":0.4,"p1Hpa":200.0,"v2":4.65,"p2Hpa":3000.0},
            "mapSensorRangeMbar":3000.0}"""
        val hardware = Json.decodeFromString<CarHardware>(old).validated()
        assertNull(hardware.mapSensorConstants)
        assertEquals(3000.0, hardware.mapSensorRangeMbar)
        assertNotEquals(null, hardware.mapSensor)
    }
}
