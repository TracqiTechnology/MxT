package ui.screens.intaketemp

import data.model.EcuPlatform
import data.project.CarContext
import di.MxTKoin
import domain.model.intaketemp.ColdLogs
import domain.port.BinWriteOutcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.koin.core.parameter.parametersOf
import support.RealWiringTestBase.Companion.ME7_PROFILE
import support.TestCarFixture
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Intake Temp on a real car and its draft: the same logs never take the same knock out of KFZWWLNM twice. */
class IntakeTempRepeatKnockTest {

    /** 1.5° at 25 °C and 4.5° at 45 °C, both at 4000 rpm and 150 % load, where FZWWLRLN is 1. */
    private fun warmKnock(dir: File, name: String) = File(dir, name).also { file ->
        ColdLogs.csv(
            file,
            ColdLogs.pull(4000.0, 25.0, load = 150.0, knock = 1.5) + ColdLogs.pull(4000.0, 45.0, load = 150.0, knock = 4.5),
        )
    }

    private class Car(val fixture: TestCarFixture, val vm: IntakeTempViewModel, val draft: File) {
        /** The state once the file as it now is, with [logs], is worked out. */
        fun read(logs: List<File>, revisions: Map<File, Int> = emptyMap()): IntakeTempUiState {
            vm.onToolLogsChanged(logs, revisions)
            return runBlocking { withTimeout(60_000) { vm.uiState.first { !it.isAnalyzing && it.result?.knock?.points?.isNotEmpty() == true } } }
        }

        fun writeAndReread(): ByteArray {
            val kfzwwlnm = assertNotNull(vm.uiState.value.result?.kfzwwlnm)
            assertEquals(BinWriteOutcome.Success, vm.write())
            runBlocking {
                withTimeout(60_000) {
                    vm.uiState.first { state ->
                        !state.isAnalyzing && state.result?.kfzwwlnm?.current?.zAxis.contentDeepEquals(kfzwwlnm.proposed.zAxis)
                    }
                }
            }
            return draft.readBytes()
        }
    }

    private fun withCar(test: Car.() -> Unit) {
        TestCarFixture().use { fixture ->
            val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(fixture.root, "source.bin"))
            val car = fixture.openCar(
                family = EcuPlatform.ME7, bin = bin, xdf = File("example/me7/xdf/8D0907551M-20190711.xdf"), openDraft = true,
            )
            // The assigned maps: the knock split needs to know which KFZW the car runs.
            fixture.applyBundledProfile(ME7_PROFILE)
            fixture.awaitCalibrationState { it.tables.isNotEmpty() }
            val context = CarContext.forCar(assertNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context, "intake-repeat")
            try {
                Car(fixture, scope.get { parametersOf(context) }, car.draft!!.binFile).test()
            } finally {
                scope.close()
            }
        }
    }

    private fun IntakeTempUiState.timingCells() = assertNotNull(result?.kfzwwlnm).changedCells

    @Test
    fun `logs of no known revision are read against the revision on the car, not the draft they changed`() = withCar {
        val logs = listOf(warmKnock(fixture.root, "warm.csv"))
        assertTrue(read(logs).timingCells() > 0)
        val written = writeAndReread()

        assertEquals(0, read(logs).timingCells())
        assertContentEquals(written, draft.readBytes())
    }

    @Test
    fun `logs of a revision that cannot be read take nothing out of KFZWWLNM, and the page says so`() = withCar {
        val log = warmKnock(fixture.root, "warm.csv")
        val state = read(listOf(log), mapOf(log to 7))

        assertEquals(0, state.timingCells())
        assertTrue(assertNotNull(state.result).notes.any { "revision cannot be read" in it }, "${state.result!!.notes}")
    }
}
