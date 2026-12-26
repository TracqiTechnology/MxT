package ui.screens.projects

import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.logger.LoggerConfig
import data.logger.LoggerManager
import data.logger.LoggerStatus
import data.logs.LogFacts
import data.logs.LogKind
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.Detection
import data.project.FoundDefinitions
import di.FakeAppProjectRepository
import di.FakeCalibrationRepository
import di.FakeCarLogLibraryRepository
import di.TestDispatcherProvider
import domain.port.AppProjectRepository
import domain.port.LogGuess
import domain.port.QuickLogCar
import domain.port.RecordingCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A BIN or a log dropped while the Logger records: no car is made until the recording is stopped and saved, and
 * "Keep recording" leaves the quick start free for the next file.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QuickCarRecordingTest {

    private class RecordingLogger : LoggerManager {
        private val _status = MutableStateFlow(LoggerStatus.LOGGING)
        override val status: StateFlow<LoggerStatus> = _status
        override val statusMessage: StateFlow<String> = MutableStateFlow("")
        override val samples: SharedFlow<LogSample> = MutableSharedFlow()
        private val v = LogVariable("nmot", "nmot", "rpm", 0)
        override val variables: StateFlow<List<LogVariable>> = MutableStateFlow(listOf(v))
        override val session: StateFlow<LogSession?> =
            MutableStateFlow(LogSession(listOf(v), mutableListOf(LogSample(0.0, doubleArrayOf(3000.0))), 1000L))
        override suspend fun connect(config: LoggerConfig) = Unit
        override suspend fun startLogging() = Unit
        override suspend fun stopLogging() { _status.value = LoggerStatus.CONNECTED }
        override suspend fun disconnect() { _status.value = LoggerStatus.DISCONNECTED }
    }

    private class Harness {
        val binCars = mutableListOf<String>()
        val logCars = mutableListOf<String>()
        val opened = mutableListOf<String>()
        val bin: File = File.createTempFile("quick-rec", ".bin").apply { writeBytes(ByteArray(64) { it.toByte() }); deleteOnExit() }
        val log: File = File.createTempFile("quick-rec", ".csv").apply { writeText("x\n"); deleteOnExit() }
        private val fake = FakeAppProjectRepository()
        private fun car(name: String) = Car(id = "car-$name", customerId = "unfiled", name = name, family = EcuPlatform.ME7, createdAt = "2026-12-19T00:00:00Z")
        val repo: AppProjectRepository = object : AppProjectRepository by fake {
            override fun detectEcuForBin(bin: File) = Detection(
                families = listOf(EcuPlatform.ME7), profiles = emptyList(), matchedPartNumber = null,
                definitions = FoundDefinitions(), reasons = emptyList(),
            )
            override fun startCarFromBin(
                bin: File, name: String, family: EcuPlatform, definitions: CarDefinitions,
                profileName: String?, partNumber: String?, setup: CarSetup, profileSource: String?,
            ): Car { binCars += name; return car(name) }
            override fun inspectLog(log: File) = LogGuess(
                LogFacts(kind = LogKind.MXT_LOGGER_CSV, rows = 10, signals = listOf("nmot")), listOf(EcuPlatform.ME7),
            )
            override fun startCarFromLog(log: File, name: String, family: EcuPlatform): QuickLogCar {
                logCars += name; return QuickLogCar(car(name), "logs/$name.csv")
            }
            override fun openCar(id: String) { opened += id }
        }
        val unconfined = UnconfinedTestDispatcher()
        val coordinator = RecordingCoordinator(repo, FakeCarLogLibraryRepository(), TestDispatcherProvider(unconfined))
        val quick = QuickStart(
            repo, coordinator, NavigationState(), FakeCalibrationRepository(),
            CoroutineScope(unconfined), io = unconfined, cpu = unconfined,
        )

        fun startRecording() {
            coordinator.watch(RecordingLogger(), car("current"))
            assertTrue(coordinator.active().isNotEmpty(), "the fake logger records")
        }
    }

    @Test
    fun `a BIN dropped during a recording makes no car until the recording is saved, and Keep recording leaves the start usable`() {
        val h = Harness()
        h.startRecording()

        h.quick.openFile(h.bin)
        assertNotNull(h.coordinator.pending.value, "the guard asks first")
        assertTrue(h.binCars.isEmpty(), "no car before the answer")
        assertNull(h.quick.busyWith, "nothing is in progress while the guard asks")

        h.coordinator.keepRecording()
        assertTrue(h.binCars.isEmpty() && h.opened.isEmpty(), "Keep recording leaves nothing behind")
        assertNull(h.quick.busyWith)
        assertNull(h.quick.dialog)

        // The next file is taken, not ignored as a start still running.
        h.quick.openFile(h.bin)
        val pending = assertNotNull(h.coordinator.pending.value, "a second drop is accepted")
        runBlocking { h.coordinator.leave(pending) }
        assertEquals(1, h.binCars.size, "the car is made once the switch is accepted")
        assertEquals(listOf("car-${h.binCars.single()}"), h.opened)
        assertNull(h.quick.busyWith)
    }

    @Test
    fun `a log dropped during a recording makes no car until the recording is saved, and Keep recording leaves the start usable`() {
        val h = Harness()
        h.startRecording()

        h.quick.openFile(h.log)
        assertNotNull(h.coordinator.pending.value)
        assertTrue(h.logCars.isEmpty(), "no car before the answer")
        h.coordinator.keepRecording()
        assertTrue(h.logCars.isEmpty() && h.opened.isEmpty())
        assertNull(h.quick.busyWith)

        h.quick.openFile(h.log)
        val pending = assertNotNull(h.coordinator.pending.value)
        runBlocking { h.coordinator.leave(pending) }
        assertEquals(1, h.logCars.size)
        assertNull(h.quick.busyWith)
    }
}
