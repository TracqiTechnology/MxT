package replay

import data.logs.ImportResult
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.CarContext
import data.project.CarHardware
import data.project.draft.DraftCar
import di.MxTKoin
import domain.model.mlhfm.HousingScaling
import domain.model.mlhfm.MlhfmCurve
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.session.CarFlowService
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import ui.screens.logs.LogTool
import ui.screens.logs.resolveToolLogs
import ui.screens.maf.MafUiState
import ui.screens.maf.MafViewModel
import java.io.File
import java.util.Locale

/**
 * The public 8D0907551M as a car, with the MAF page's view model on it. Addresses are those of its public XDF.
 *
 * MLHFM is 512 words of 0.1 kg/h at [MLHFM], KFKHFM 14×14 bytes of 0.007813 at [KFKHFM] (rows rpm 720…6520, columns
 * load 9.75…159.75), KFMLDMX 8×8 words of 0.1 kg/h at [KFMLDMX] (rows throttle 0…100, columns rpm 500…6000) and MLMAX
 * one word of 0.1 kg/h at [MLMAX].
 */
object MafPublicCar {
    val bin = File("example/me7/bin/8D0907551M-0002.bin")
    val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")

    const val MLHFM = 0x14254
    const val KFKHFM = 0x10CA1
    const val KFMLDMX = 0x1BA86
    const val MLMAX = 0x1BEB0

    fun word(bytes: ByteArray, at: Int): Int = (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)

    fun install(): LogsCar = LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = "8D0907551M").also { car ->
        val tables = car.fixture.awaitTables()
        val mlhfm = tables.first { it.first.tableName == "MLHFM" && it.first.zAxis.unit.equals("kg/h", ignoreCase = true) }
        car.fixture.selectMap(CalibrationMapSlot.MLHFM, mlhfm.first)
    }

    /** MLHFM's voltage breakpoint [index], read from the XDF's own labels. */
    private val voltages: List<String> by lazy {
        val text = xdf.readText(Charsets.ISO_8859_1)
        val table = text.substring(0, text.indexOf("mmedaddress=\"0x14254\"")).substringAfterLast("<XDFTABLE")
        Regex("""<LABEL index="(\d+)" value="([^"]+)"""").findAll(table).map { it.groupValues[2] }.toList()
    }

    fun voltage(index: Int): String = voltages[index]

    /** Rows of one operating point at one MLHFM breakpoint. */
    data class Run(
        val index: Int,
        val rows: Int,
        val rpm: Int,
        val load: Double,
        val stft: Double,
        val throttle: Double = 20.0,
    )

    /** An ME7Logger log of closed-loop rows: [runs] in order, one every 50 ms. */
    fun log(file: File, runs: List<Run>): File {
        val lines = mutableListOf(
            "TimeStamp, nmot, uhfm_w, wdkba, fr_w, fra_w, B_lr, rl_w",
            "sec.ms, U/min, V, % DK, -, -, 0/1, %",
            "TIME, RPM, MAF, TPS, STFT, LTFT, LR, LOAD",
        )
        var row = 0
        fun add(run: Run, active: Int) {
            lines += String.format(
                Locale.ROOT, "%.3f, %d, %s, %.2f, %.4f, 1.0, %d, %.2f",
                row++ * 0.05, run.rpm, voltage(run.index), run.throttle, run.stft, active, run.load,
            )
        }
        // The first row only starts the voltage derivative.
        add(runs.first(), 0)
        runs.forEach { run -> repeat(run.rows) { add(run, 1) } }
        file.writeText(lines.joinToString("\n", postfix = "\n"), Charsets.ISO_8859_1)
        return file
    }

    fun import(car: LogsCar, file: File, revision: Int = 0): StoredLog =
        (car.fixture.logLibrary.import(car.car, revision, listOf(file)).single() as ImportResult.Imported).log

    /** The user's answer under *MAF housing*: the file's curve was made for [mm]. */
    fun saidInFile(car: LogsCar, mm: Double) {
        val fixture = car.fixture
        val (definition, curve) = checkNotNull(
            fixture.calibration.findMapByStorageKey(CalibrationMapSlot.MLHFM.storageKey, fixture.awaitTables())
        )
        fixture.settings.recordMlhfmHousing(HousingScaling.curveKey(definition, MlhfmCurve.toColumn(curve)), mm)
    }

    /** The BIN of the open draft, which the writes go into; null without a draft. */
    fun draft(car: LogsCar): File? =
        car.fixture.drafts.draftOf(DraftCar(car.id, car.fixture.store.carDir(car.id)))?.binFile

    fun setHousingOnCar(car: LogsCar, mm: Double) {
        car.fixture.controller.updateCarSetup(car.id) { it.copy(hardware = CarHardware(mafHousingMm = mm)) }
    }

    /** The page's view model on the car's scope, as the screen builds it. */
    class Page(val car: LogsCar) : AutoCloseable {
        private val context = CarContext.forCar(checkNotNull(car.fixture.openCar))
        private val scope: Scope = MxTKoin.openCarScope(car.fixture.koin, context, "maf-test").first
        var vm: MafViewModel = scope.get { parametersOf(context) }
            private set

        /** The page left and opened again: a new view model while the car stays open. */
        fun openAgain() {
            vm.close()
            vm = scope.get { parametersOf(context) }
        }

        /** What the Guided steps dot of MAF says, from the open car's own scan. */
        fun dot(): StepStatus {
            val service = scope.get<CarFlowService>()
            service.start()
            return runBlocking { withTimeout(60_000) { service.state.first { it.settled } } }.status(CalibrationStepId.MAF)
        }

        /** Waits for the scan that follows a change of the car to say [expected] for MAF. */
        fun awaitDot(expected: StepStatus) {
            val service = scope.get<CarFlowService>()
            service.start()
            runBlocking { withTimeout(60_000) { service.state.first { it.settled && it.status(CalibrationStepId.MAF) == expected } } }
        }

        /** Hands the page the logs picked for the MAF step, as the screen does. */
        fun readPickedLogs() {
            val library = car.fixture.logLibrary
            await("the logs were analysed") { library.analysisSnapshot(car.car).ready }
            val picked = resolveToolLogs(car.car, LogTool.MAF, library)
            vm.onLogsChanged(picked.logs.joinToString { it.id }, picked.logs, picked.label)
            val wideband = resolveToolLogs(car.car, LogTool.OPEN_LOOP_AFR, library)
            vm.onAfrLogsChanged(wideband.signature, wideband.files)
        }

        /**
         * Writes as a tuner does, once the page takes a write. A reread delivered late makes the page calculate again
         * for a moment, and it refuses to write meanwhile.
         */
        fun write(): BinWriteOutcome? {
            var outcome: BinWriteOutcome? = null
            await("the page takes a write") {
                outcome = vm.write()
                (outcome as? BinWriteOutcome.Error)?.message !in setOf("Reading the logs", "Reading the BIN…")
            }
            return outcome
        }

        fun await(what: String, condition: (MafUiState) -> Boolean): MafUiState {
            val deadline = System.currentTimeMillis() + 60_000
            while (!condition(vm.uiState.value)) {
                check(System.currentTimeMillis() < deadline) { "Timed out waiting until $what: ${vm.uiState.value}" }
                Thread.sleep(20)
            }
            return vm.uiState.value
        }

        override fun close() {
            vm.close()
            scope.close()
        }
    }
}
