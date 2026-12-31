package data.repository

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.logger.LoggerConfig
import data.logger.LoggerManager
import data.logger.LoggerStatus
import data.logs.ImportResult
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.preferences.AppUiPreferences
import data.preferences.InMemoryUiPreferencesStore
import data.preferences.PickerIds
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import data.project.Revision
import data.project.draft.DraftCar
import di.LogSettingsStub
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimSettings
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CarLogLibraryRepository
import domain.port.ClosedLoopFilterSettings
import domain.port.DispatcherProvider
import domain.port.DualInjectionSettings
import domain.port.OpenLoopFilterSettings
import domain.port.OptimizerSettings
import domain.port.PlsolSettings
import domain.port.PrimaryFuelingSettings
import domain.port.RecordingCoordinator
import domain.port.RecordingSaveStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.prefs.Preferences

/**
 * Red-before-green TDD regression suite covering core persistence, caching, concurrency,
 * migration, and safety bugs surfaced by adversarial review.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AdversarialReviewCoreBugTddTest {

    private val asyncDispatchers = object : DispatcherProvider {
        override val main = Dispatchers.Default
        override val io = Dispatchers.IO
        override val default = Dispatchers.Default
    }

    private val unconfinedDispatchers = object : DispatcherProvider {
        override val main = Dispatchers.Unconfined
        override val io = Dispatchers.Unconfined
        override val default = Dispatchers.Unconfined
    }

    private fun writeSimpleXdf(file: File, tableName: String, zAddressHex: String, xAddressHex: String = "0x08") {
        file.writeText(
            """
            <XDFFORMAT version="1.60">
              <XDFTABLE uniqueid="0x1">
                <title>$tableName</title>
                <description>$tableName table</description>
                <XDFAXIS id="x" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="$xAddressHex" mmedelementsizebits="8" mmedcolcount="2"/>
                  <indexcount>2</indexcount>
                  <units>%</units>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
                <XDFAXIS id="y" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="0x04" mmedelementsizebits="8" mmedrowcount="2"/>
                  <indexcount>2</indexcount>
                  <units>rpm</units>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="$zAddressHex" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/>
                  <units>%</units>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
              </XDFTABLE>
            </XDFFORMAT>
            """.trimIndent()
        )
    }

    private fun writeSharedAxisXdf(file: File) {
        file.writeText(
            """
            <XDFFORMAT version="1.60">
              <XDFTABLE uniqueid="0x1">
                <title>KFMIOP</title>
                <description>Optimal torque</description>
                <XDFAXIS id="x" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="0x08" mmedelementsizebits="8" mmedcolcount="2"/>
                  <indexcount>2</indexcount>
                  <units>%</units>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
                <XDFAXIS id="y" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="0x04" mmedelementsizebits="8" mmedrowcount="2"/>
                  <indexcount>2</indexcount>
                  <units>rpm</units>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="0x10" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/>
                  <units>%</units>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
              </XDFTABLE>
              <XDFTABLE uniqueid="0x2">
                <title>KFZWOP</title>
                <description>Optimal ignition</description>
                <XDFAXIS id="x" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="0x08" mmedelementsizebits="8" mmedcolcount="2"/>
                  <indexcount>2</indexcount>
                  <units>%</units>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
                <XDFAXIS id="y" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="0x06" mmedelementsizebits="8" mmedrowcount="2"/>
                  <indexcount>2</indexcount>
                  <units>rpm</units>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="0x20" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/>
                  <units>deg</units>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
              </XDFTABLE>
            </XDFFORMAT>
            """.trimIndent()
        )
    }

    private fun awaitCondition(msg: String, timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("Timed out waiting for: $msg")
            }
            Thread.sleep(5)
        }
    }

    @Test
    fun `StoreCalibrationRepository A-to-B-to-A car switch cancels B parse and keeps Car A tables`(@TempDir dir: File) {
        val xdfA = File(dir, "A.xdf").also { writeSimpleXdf(it, "MAP_A", "0x10") }
        val binA = File(dir, "A.bin").also { it.writeBytes(ByteArray(64) { 11 }) }
        val xdfB = File(dir, "B.xdf").also { writeSimpleXdf(it, "MAP_B", "0x20") }
        val binB = File(dir, "B.bin").also { it.writeBytes(ByteArray(64) { 22 }) }

        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val gw = createStoreBinWriteGateway(controller.draftService)
        val cal = StoreCalibrationRepository(controller, gw, asyncDispatchers)
        try {
            val customer = store.addCustomer("You")
            val carA = store.createCar(customer.id, "Car A", EcuPlatform.ME7, binA, CarDefinitions(xdf = xdfA.absolutePath), null, null)
            val carB = store.createCar(customer.id, "Car B", EcuPlatform.ME7, binB, CarDefinitions(xdf = xdfB.absolutePath), null, null)

            controller.openCar(carA.id)
            awaitCondition("Car A parsed") { cal.state.value.tables.any { it.first.tableName == "MAP_A" } }

            // Block async parse execution while switching A -> B -> A.
            runBlocking { cal.parseMutex.lock() }
            try {
                controller.openCar(carB.id)
                controller.openCar(carA.id)
            } finally {
                cal.parseMutex.unlock()
            }

            awaitCondition("Car A re-parsed cleanly") {
                cal.state.value.tables.any { it.first.tableName == "MAP_A" }
            }
            // Wait briefly so any uncancelled Car B job would have landed if still alive.
            Thread.sleep(200)
            val state = cal.state.value
            assertEquals(carA.id, controller.openCar.value?.id)
            assertEquals(listOf("MAP_A"), state.tables.map { it.first.tableName }, "Stale Car B parse must not overwrite Car A tables")
            assertEquals(listOf("MAP_A"), state.tableDefinitions.map { it.tableName }, "Stale Car B defs must not overwrite Car A defs")
            assertEquals(File(carA.workingBin!!).canonicalFile, state.mapSource?.canonicalFile)
        } finally {
            cal.close()
            controller.close()
        }
    }

    @Test
    fun `StoreCalibrationRepository XDF1-to-XDF2-to-XDF1 plus BIN reload never caches empty definitions`(@TempDir dir: File) {
        val xdf1 = File(dir, "X1.xdf").also { writeSimpleXdf(it, "MAP_1", "0x10") }
        val xdf2 = File(dir, "X2.xdf").also { writeSimpleXdf(it, "MAP_2", "0x20") }
        val bin1 = File(dir, "B1.bin").also { it.writeBytes(ByteArray(64) { 15 }) }

        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val gw = createStoreBinWriteGateway(controller.draftService)
        val cal = StoreCalibrationRepository(controller, gw, asyncDispatchers)
        try {
            val customer = store.addCustomer("You")
            val car = store.createCar(customer.id, "Car 1", EcuPlatform.ME7, bin1, CarDefinitions(xdf = xdf1.absolutePath), null, null)
            controller.openCar(car.id)
            awaitCondition("Initial X1 parsed") { cal.state.value.tables.any { it.first.tableName == "MAP_1" } }

            runBlocking { cal.parseMutex.lock() }
            try {
                controller.switchDefinitionFile(xdf = xdf2)
                controller.switchDefinitionFile(xdf = xdf1)
                controller.setWorkingBin(File(car.workingBin!!))
            } finally {
                cal.parseMutex.unlock()
            }

            awaitCondition("X1 definitions and tables restored after A->B->A + BIN reload", timeoutMs = 3_000L) {
                cal.state.value.tableDefinitions.any { it.tableName == "MAP_1" } &&
                    cal.state.value.tables.any { it.first.tableName == "MAP_1" }
            }
            assertEquals(listOf("MAP_1"), cal.state.value.tableDefinitions.map { it.tableName })
            assertEquals(listOf("MAP_1"), cal.state.value.tables.map { it.first.tableName })
        } finally {
            cal.close()
            controller.close()
        }
    }

    /** The 2017 XDF gives KFTARX the engine speeds at 0x15FD8; the 551M reads them at 0x12AB6, with their count 8 in the word before. */
    @Test
    fun `the definitions name the axes the ECU reads, and the file's own ones for another software`(@TempDir dir: File) {
        val stock = File(dir, "stock.bin").also { File("example/me7/bin/8D0907551M-0002.bin").copyTo(it) }
        val other = File(dir, "other.bin").also { it.writeBytes(stock.readBytes().also { bytes -> bytes[0x12AB4] = 9 }) }
        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val cal = StoreCalibrationRepository(controller, createStoreBinWriteGateway(controller.draftService), asyncDispatchers)
        fun listed() = cal.state.value.tableDefinitions.single { it.tableName == "KFTARX" }.yAxis!!.address
        fun read() = cal.state.value.tables.singleOrNull { it.first.tableName == "KFTARX" }?.first?.yAxis?.address
        try {
            val xdf = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf").absolutePath
            val car = store.createCar(store.addCustomer("You").id, "Car", EcuPlatform.ME7, stock, CarDefinitions(xdf = xdf), null, null)
            controller.openCar(car.id)
            awaitCondition("the stock file is read") { read() != null }
            assertEquals(0x12AB6 to 0x12AB6, listed() to read())
            controller.setWorkingBin(other)
            awaitCondition("the other file is read") { cal.state.value.mapSource?.name == other.name }
            assertEquals(0x15FD8 to 0x15FD8, listed() to read())
        } finally {
            cal.close()
            controller.close()
        }
    }

    @Test
    fun `StoreCalibrationRepository same-XDF BIN-A to BIN-B to BIN-A switch invalidates lastBinKey and restores BIN-A tables`(@TempDir dir: File) {
        val sharedXdf = File(dir, "shared.xdf").also { writeSimpleXdf(it, "MAP_SHARED", "0x10") }
        val binA = File(dir, "A.bin").also { it.writeBytes(ByteArray(64) { 11 }) }
        val binB = File(dir, "B.bin").also { it.writeBytes(ByteArray(64) { 22 }) }

        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val gw = createStoreBinWriteGateway(controller.draftService)
        val cal = StoreCalibrationRepository(controller, gw, asyncDispatchers)
        try {
            val customer = store.addCustomer("You")
            val carA = store.createCar(customer.id, "Car A", EcuPlatform.ME7, binA, CarDefinitions(xdf = sharedXdf.absolutePath), null, null)
            val carB = store.createCar(customer.id, "Car B", EcuPlatform.ME7, binB, CarDefinitions(xdf = sharedXdf.absolutePath), null, null)

            controller.openCar(carA.id)
            awaitCondition("Car A parsed with shared XDF") {
                cal.state.value.tables.firstOrNull()?.second?.zAxis?.get(0)?.get(0) == 11.0
            }

            // Same XDF (dChanged == false), different BIN path (bPathChanged == true), switch A -> B -> A while parse blocked.
            runBlocking { cal.parseMutex.lock() }
            try {
                controller.openCar(carB.id)
                controller.openCar(carA.id)
            } finally {
                cal.parseMutex.unlock()
            }

            awaitCondition("Car A tables restored after same-XDF BIN-A->BIN-B->BIN-A switch", timeoutMs = 3_000L) {
                cal.state.value.tables.firstOrNull()?.second?.zAxis?.get(0)?.get(0) == 11.0
            }
            assertEquals(11.0, cal.state.value.tables.single().second.zAxis[0][0], 1e-6)
            assertEquals(File(carA.workingBin!!).canonicalFile, cal.state.value.mapSource?.canonicalFile)
        } finally {
            cal.close()
            controller.close()
        }
    }

    @Test
    fun `StoreCalibrationRepository sets xdfSource when XDF parses cleanly without a BIN`(@TempDir dir: File) {
        val xdf = File(dir, "only.xdf").also { writeSimpleXdf(it, "MAP_ONLY", "0x10") }
        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val gw = createStoreBinWriteGateway(controller.draftService)
        val cal = StoreCalibrationRepository(controller, gw, unconfinedDispatchers)
        try {
            val customer = store.addCustomer("You")
            val car = store.createCarWithoutBin(customer.id, "No Bin Car", EcuPlatform.ME7, null, CarDefinitions(xdf = xdf.absolutePath), null, null)
            controller.openCar(car.id)
            assertEquals(listOf("MAP_ONLY"), cal.state.value.xdfDefinitions.map { it.tableName })
            assertEquals(xdf.canonicalFile, cal.state.value.xdfSource?.canonicalFile, "xdfSource must be populated when XDF parses without a BIN")
        } finally {
            cal.close()
            controller.close()
        }
    }

    @Test
    fun `shared-axis write guard refuses single-table write while newly created draft BIN is still parsing`(@TempDir dir: File) {
        val xdf = File(dir, "shared.xdf").also { writeSharedAxisXdf(it) }
        val bin = File(dir, "stock.bin").also {
            val bytes = ByteArray(64)
            bytes[0x04] = 10; bytes[0x05] = 20
            bytes[0x06] = 10; bytes[0x07] = 20
            bytes[0x08] = 10; bytes[0x09] = 30
            it.writeBytes(bytes)
        }

        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val koinApp = di.MxTKoin.createApplication(
            listOf(
                di.mxTStoreAppModule(
                    controller = controller,
                    uiPreferences = InMemoryUiPreferencesStore(),
                    dispatchers = asyncDispatchers,
                )
            )
        )
        try {
            val cal = koinApp.koin.get<StoreCalibrationRepository>()
            val koinGw = koinApp.koin.get<BinWriteGateway>()
            val customer = store.addCustomer("You")
            val car = store.createCar(customer.id, "Shared Axis Car", EcuPlatform.ME7, bin, CarDefinitions(xdf = xdf.absolutePath), null, null)
            controller.openCar(car.id)
            awaitCondition("Initial R0 parsed") { cal.state.value.tables.size == 2 }
            val (kfmiopDef, kfmiopMap) = cal.state.value.tables.first { it.first.tableName == "KFMIOP" }

            // Block draft BIN parsing while creating draft and attempting single-table write changing shared x-axis.
            runBlocking { cal.parseMutex.lock() }
            try {
                val draft = controller.draftService.create(DraftCar(car.id, store.carDir(car.id)))
                val mutated = Map3d(arrayOf(15.0, 35.0), kfmiopMap.yAxis, kfmiopMap.zAxis)
                val outcome = koinGw.writeToDraft(kfmiopDef, mutated)
                assertTrue(
                    outcome is BinWriteOutcome.Error,
                    "Single-table write changing shared x-axis must be refused even while draft BIN parse is in flight, got: $outcome"
                )
                val onDisk = draft.binFile.readBytes()
                assertEquals(10.toByte(), onDisk[0x08], "Shared axis byte 0x08 must remain untouched")
                assertEquals(30.toByte(), onDisk[0x09], "Shared axis byte 0x09 must remain untouched")
            } finally {
                cal.parseMutex.unlock()
            }
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `profileless MED17 car uses realistic 145cc PFI and 1077cc GDI defaults`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val settingsRepo = StoreCarSettingsRepository(controller)
        try {
            val customer = store.addCustomer("You")
            val car = store.createCarWithoutBin(
                customerId = customer.id,
                name = "RS3 No Profile",
                family = EcuPlatform.MED17,
                workingBin = null,
                definitions = CarDefinitions(),
                profileName = Car.NO_PROFILE,
                partNumber = null,
            )
            controller.openCar(car.id)
            val dual = settingsRepo.dualInjectionSettings.value
            assertEquals(145.0, dual.portInjectorFlowRateCcMin, 1e-6, "Default MED17 PFI flow must be 145.0 cc/min")
            assertEquals(1077.0, dual.directInjectorFlowRateCcMin, 1e-6, "Default MED17 GDI flow must be 1077.0 cc/min")
        } finally {
            settingsRepo.close()
            controller.close()
        }
    }

    @Test
    fun `applying a bundled profile preserves user-only fuelTrim, optimizer, openLoop, closedLoop, plsol, flex-fuel, and dual-injection settings`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val settingsRepo = StoreCarSettingsRepository(controller)
        try {
            val customer = store.addCustomer("You")
            val car = store.createCarWithoutBin(
                customerId = customer.id,
                name = "B5 S4",
                family = EcuPlatform.ME7,
                workingBin = null,
                definitions = CarDefinitions(),
                profileName = null,
                partNumber = null,
            )
            controller.openCar(car.id)

            settingsRepo.saveFuelTrimSettings(
                FuelTrimSettings(
                    trimThresholdPercent = 1.5,
                    minimumSamples = 8,
                    outlierTolerancePercent = 7.5,
                    includeWotWideband = true,
                )
            )
            settingsRepo.saveOptimizerSettings(
                OptimizerSettings(
                    mapToleranceMbar = 45.0,
                    ldrxnTarget = 240.0,
                    kfldimxOverheadPercent = 12.0,
                    minThrottleAngle = 85.0,
                    kfurl = 0.12,
                )
            )
            settingsRepo.saveOpenLoopSettings(
                OpenLoopFilterSettings(
                    stoichAfr = 9.765,
                    transportLagMs = 180.0,
                    mlofsKgH = 200.0,
                    widebandMe75Mode = true,
                    cleanBinning = true,
                    tvubDeadTimeMs = 0.72,
                )
            )
            settingsRepo.saveClosedLoopSettings(
                ClosedLoopFilterSettings(
                    mlofsKgH = 14.5,
                    useRobustEstimator = true,
                )
            )
            settingsRepo.savePlsolSettings(PlsolSettings(pbrints = 85.0))
            settingsRepo.savePrimaryFuelingSettings(
                PrimaryFuelingSettings(
                    e0Density = 0.742,
                    e0Afr = 14.4,
                    e100Density = 0.791,
                    e100Afr = 8.95,
                )
            )
            settingsRepo.saveDualInjectionSettings(
                DualInjectionSettings(
                    portInjectorFlowRateCcMin = 185.0,
                    directInjectorFlowRateCcMin = 1250.0,
                    portInjectorDeadTimeMs = 0.85,
                    directInjectorDeadTimeMs = 0.42,
                    krkateAlreadyPressureCompensated = true,
                    referencePortDifferentialPressureBar = 4.5,
                    operatingManifoldPressureBarGauge = 1.8,
                    referenceDirectPressureBarAbsolute = 220.0,
                )
            )

            val mbox = controller.defaultProfiles.value.first { it.name.contains("MBox") }
            controller.applyProfile(mbox, emptyList())

            assertEquals(1.5, settingsRepo.fuelTrimSettings.value.trimThresholdPercent, 1e-6)
            assertTrue(settingsRepo.fuelTrimSettings.value.includeWotWideband)
            assertEquals(240.0, settingsRepo.optimizerSettings.value.ldrxnTarget, 1e-6)
            assertEquals(0.12, settingsRepo.optimizerSettings.value.kfurl, 1e-6)
            assertEquals(9.765, settingsRepo.openLoopSettings.value.stoichAfr, 1e-6)
            assertEquals(180.0, settingsRepo.openLoopSettings.value.transportLagMs, 1e-6)
            assertEquals(200.0, settingsRepo.openLoopSettings.value.mlofsKgH, 1e-6)
            assertTrue(settingsRepo.openLoopSettings.value.widebandMe75Mode)
            assertTrue(settingsRepo.openLoopSettings.value.cleanBinning)
            assertEquals(0.72, settingsRepo.openLoopSettings.value.tvubDeadTimeMs, 1e-6)
            assertEquals(14.5, settingsRepo.closedLoopSettings.value.mlofsKgH, 1e-6)
            assertTrue(settingsRepo.closedLoopSettings.value.useRobustEstimator)
            assertEquals(85.0, settingsRepo.plsolSettings.value.pbrints, 1e-6)
            assertEquals(0.742, settingsRepo.primaryFuelingSettings.value.e0Density, 1e-6)
            assertEquals(14.4, settingsRepo.primaryFuelingSettings.value.e0Afr, 1e-6)
            assertEquals(0.791, settingsRepo.primaryFuelingSettings.value.e100Density, 1e-6)
            assertEquals(8.95, settingsRepo.primaryFuelingSettings.value.e100Afr, 1e-6)
            assertEquals(185.0, settingsRepo.dualInjectionSettings.value.portInjectorFlowRateCcMin, 1e-6)
            assertEquals(1250.0, settingsRepo.dualInjectionSettings.value.directInjectorFlowRateCcMin, 1e-6)
            assertEquals(0.85, settingsRepo.dualInjectionSettings.value.portInjectorDeadTimeMs, 1e-6)
            assertEquals(0.42, settingsRepo.dualInjectionSettings.value.directInjectorDeadTimeMs, 1e-6)
            assertTrue(settingsRepo.dualInjectionSettings.value.krkateAlreadyPressureCompensated)
            assertEquals(220.0, settingsRepo.dualInjectionSettings.value.referenceDirectPressureBarAbsolute, 1e-6)
        } finally {
            settingsRepo.close()
            controller.close()
        }
    }

    @Test
    fun `clearKpFile and clearWinOlsCsvFile restore matching definitionLibrary map assignments`(@TempDir dir: File) {
        val xdf1 = File(dir, "X1.xdf").also { writeSharedAxisXdf(it) }
        val kp1 = File(dir, "pack.kp").also { it.writeBytes(byteArrayOf(1, 2, 3)) }
        val csv1 = File(dir, "pack.csv").also { it.writeText("Name,Address\n") }
        val bin = File(dir, "b.bin").also { it.writeBytes(ByteArray(64)) }

        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val gw = createStoreBinWriteGateway(controller.draftService)
        val cal = StoreCalibrationRepository(controller, gw, unconfinedDispatchers)
        try {
            val customer = store.addCustomer("You")
            val car = store.createCar(customer.id, "Lib Car", EcuPlatform.ME7, bin, CarDefinitions(xdf = xdf1.absolutePath), null, null)
            controller.openCar(car.id)
            val kfmiopDef = cal.state.value.tableDefinitions.first { it.tableName == "KFMIOP" }
            val kfzwopDef = cal.state.value.tableDefinitions.first { it.tableName == "KFZWOP" }
            cal.selectMap(CalibrationMapSlot.KFMIOP, kfmiopDef)
            cal.selectMap(CalibrationMapSlot.KFZWOP, kfzwopDef)

            // Switch to XDF1 + KP (clears maps on new combo), then clear KP.
            controller.switchDefinitionFile(kp = kp1, clearMapsOnNew = true)
            assertTrue(controller.openCar.value!!.setup.maps.isEmpty())
            controller.clearKpFile()

            val afterClearKp = controller.openCar.value!!
            assertTrue(CalibrationMapSlot.KFMIOP.storageKey in afterClearKp.setup.maps, "clearKpFile must restore KFMIOP")
            assertTrue(CalibrationMapSlot.KFZWOP.storageKey in afterClearKp.setup.maps, "clearKpFile must restore KFZWOP")

            // Assigning another map must NOT clobber KFMIOP / KFZWOP in definitionLibrary.
            cal.selectMap(CalibrationMapSlot.MLHFM, kfmiopDef)
            val libEntry = controller.openCar.value!!.definitionLibrary.first { it.definitions.kp == null && it.definitions.winOlsCsv == null }
            assertTrue(CalibrationMapSlot.KFMIOP.storageKey in libEntry.maps)
            assertTrue(CalibrationMapSlot.KFZWOP.storageKey in libEntry.maps)
            assertTrue(CalibrationMapSlot.MLHFM.storageKey in libEntry.maps)

            // Same check for WinOLS CSV.
            controller.switchDefinitionFile(winOlsCsv = csv1, clearMapsOnNew = true)
            assertTrue(controller.openCar.value!!.setup.maps.isEmpty())
            controller.clearWinOlsCsvFile()
            val afterClearCsv = controller.openCar.value!!
            assertTrue(CalibrationMapSlot.KFMIOP.storageKey in afterClearCsv.setup.maps, "clearWinOlsCsvFile must restore KFMIOP")
        } finally {
            cal.close()
            controller.close()
        }
    }

    @Test
    fun `AppUiPreferences reads legacy dotted KP and WinOLS CSV chooser nodes`() {
        val root = Preferences.userRoot().node("mxt-test-uiprefs-dotted-${System.nanoTime()}")
        try {
            val newNode = root.node("com/tracqi/mxt/ui")
            val legacyRoot = root.node("data/preferences")
            root.node("data.preferences.kp.KpFileChooserPreferences").put("kp_last_dir", "/v1/kp/dir")
            root.node("data.preferences.csv.WinOlsCsvFileChooserPreferences").put("winols_csv_last_dir", "/v1/csv/dir")

            val prefs = AppUiPreferences(node = newNode, legacyRoot = legacyRoot)
            assertEquals("/v1/kp/dir", prefs.lastDirectory(PickerIds.KP))
            assertEquals("/v1/csv/dir", prefs.lastDirectory(PickerIds.WINOLS_CSV))
        } finally {
            root.removeNode()
        }
    }

    @Test
    fun `RecordingCoordinator stopAndSaveAll saves recording even when StateFlow conflates CONNECTED-LOGGING-CONNECTED`(@TempDir dir: File) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dp = object : DispatcherProvider {
            override val main: CoroutineDispatcher = dispatcher
            override val io: CoroutineDispatcher = dispatcher
            override val default: CoroutineDispatcher = dispatcher
        }
        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val customer = store.addCustomer("You")
        val bin = File(dir, "stock.bin").also { it.writeBytes(ByteArray(32)) }
        val car = store.createCar(customer.id, "S4", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
        controller.openCar(car.id)
        controller.markRevisionOnTheCar(0)

        val savedNames = CopyOnWriteArrayList<String>()
        val coordinator = RecordingCoordinator(
            projects = controller,
            logs = fakeLogLibrary { _, rev, _, name ->
                savedNames += name
                ImportResult.Imported(
                    fileName = name,
                    log = StoredLog(car.id, rev, File(name), LogOrigin.RECORDED, name, "2026-01-01T00:00:00Z", "sha1", LogFacts(LogKind.MXT_LOGGER_CSV))
                )
            },
            dispatchers = dp,
        )
        try {
            val logger = FakeLoggerManager()
            val watch = coordinator.watch(logger, car)
            // Advance so watch.job observes initial CONNECTED state.
            testScheduler.runCurrent()

            // Start logging WITHOUT running watch.job yet, then immediately call stopAndSaveAll().
            logger.simulateStart(sampleCount = 5, startTime = 1_700_000_000_000L)
            val result = coordinator.stopAndSaveAll()

            assertNull(result, "stopAndSaveAll must succeed instead of timing out, got: $result")
            assertEquals(RecordingCoordinator.Phase.IDLE, watch.phase.value)
            assertFalse(watch.busy)
            assertEquals(1, savedNames.size, "Recording must be persisted on conflated stopAndSaveAll")
            assertTrue(watch.save.value is RecordingSaveStatus.Saved)
        } finally {
            coordinator.close()
            controller.close()
        }
    }

    @Test
    fun `RecordingCoordinator retry prevents duplicate saves on double click and does not drop a new recording started mid-retry`(@TempDir dir: File) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dp = object : DispatcherProvider {
            override val main: CoroutineDispatcher = dispatcher
            override val io: CoroutineDispatcher = dispatcher
            override val default: CoroutineDispatcher = dispatcher
        }
        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val customer = store.addCustomer("You")
        val bin = File(dir, "stock.bin").also { it.writeBytes(ByteArray(32)) }
        val car = store.createCar(customer.id, "S4", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
        controller.openCar(car.id)
        controller.markRevisionOnTheCar(0)

        val saveCalls = AtomicInteger(0)
        var failNext = true
        val coordinator = RecordingCoordinator(
            projects = controller,
            logs = fakeLogLibrary { _, rev, _, name ->
                val n = saveCalls.incrementAndGet()
                if (failNext) {
                    failNext = false
                    ImportResult.Failed(name, "disk busy")
                } else {
                    ImportResult.Imported(
                        fileName = name,
                        log = StoredLog(car.id, rev, File(name), LogOrigin.RECORDED, name, "2026-01-01T00:00:00Z", "sha$n", LogFacts(LogKind.MXT_LOGGER_CSV))
                    )
                }
            },
            dispatchers = dp,
        )
        try {
            val logger = FakeLoggerManager()
            val watch = coordinator.watch(logger, car)
            testScheduler.runCurrent()

            // Recording 1 fails to save.
            logger.simulateStart(sampleCount = 3, startTime = 1_700_000_000_000L)
            testScheduler.runCurrent()
            logger.stopLogging()
            testScheduler.runCurrent()
            assertTrue(watch.save.value is RecordingSaveStatus.Failed)
            assertEquals(1, saveCalls.get())

            // Double-click retry BEFORE scheduler advances -> must launch only ONE save!
            watch.retry()
            watch.retry()
            testScheduler.runCurrent()
            assertEquals(2, saveCalls.get(), "Double-clicking retry must only execute one persist()")
        } finally {
            coordinator.close()
        }

        // Now verify Recording 2 started while retry is in-flight is NOT dropped.
        val ioSaves = AtomicInteger(0)
        var failFirst = true
        val enteredRetry = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Unit>()
        val ioCoordinator = RecordingCoordinator(
            projects = controller,
            logs = fakeLogLibrary { _, rev, _, name ->
                val n = ioSaves.incrementAndGet()
                if (failFirst) {
                    failFirst = false
                    ImportResult.Failed(name, "disk full")
                } else {
                    if (n == 2) {
                        enteredRetry.complete(Unit)
                        runBlocking { releaseRetry.await() }
                    }
                    ImportResult.Imported(
                        fileName = name,
                        log = StoredLog(car.id, rev, File(name), LogOrigin.RECORDED, name, "2026-01-01T00:00:00Z", "sha$n", LogFacts(LogKind.MXT_LOGGER_CSV))
                    )
                }
            },
            dispatchers = asyncDispatchers,
        )
        try {
            val ioLogger = FakeLoggerManager()
            val ioWatch = ioCoordinator.watch(ioLogger, car)
            ioLogger.simulateStart(sampleCount = 3, startTime = 1_700_000_000_000L)
            awaitCondition("rec1 recording") { ioWatch.phase.value == RecordingCoordinator.Phase.RECORDING }
            ioLogger.stopLogging()
            awaitCondition("rec1 failed") { ioWatch.save.value is RecordingSaveStatus.Failed && ioWatch.phase.value == RecordingCoordinator.Phase.IDLE }

            ioWatch.retry()
            runBlocking { enteredRetry.await() }
            // Start Recording 2 while Recording 1 retry is still SAVING.
            ioLogger.simulateStart(sampleCount = 9, startTime = 1_700_000_120_000L)
            Thread.sleep(50)
            releaseRetry.complete(Unit)
            awaitCondition("watch catches Recording 2 after retry finishes", timeoutMs = 2_000L) {
                ioWatch.phase.value == RecordingCoordinator.Phase.RECORDING
            }
            ioLogger.stopLogging()
            awaitCondition("Recording 2 saved", timeoutMs = 2_000L) {
                ioSaves.get() == 3 && ioWatch.phase.value == RecordingCoordinator.Phase.IDLE
            }
            assertEquals(3, ioSaves.get(), "Recording 2 started mid-retry must be saved (1 failed + 1 retry + 1 rec2)")
        } finally {
            ioCoordinator.close()
        }

        // Also verify Recording 2 that BOTH starts AND stops while retry is still SAVING is persisted via startedDuringSave.
        val quickSaves = AtomicInteger(0)
        var failQuickFirst = true
        val enteredQuickRetry = CompletableDeferred<Unit>()
        val releaseQuickRetry = CompletableDeferred<Unit>()
        val quickCoordinator = RecordingCoordinator(
            projects = controller,
            logs = fakeLogLibrary { _, rev, _, name ->
                val n = quickSaves.incrementAndGet()
                if (failQuickFirst) {
                    failQuickFirst = false
                    ImportResult.Failed(name, "disk full")
                } else {
                    if (n == 2) {
                        enteredQuickRetry.complete(Unit)
                        runBlocking { releaseQuickRetry.await() }
                    }
                    ImportResult.Imported(
                        fileName = name,
                        log = StoredLog(car.id, rev, File(name), LogOrigin.RECORDED, name, "2026-01-01T00:00:00Z", "q$n", LogFacts(LogKind.MXT_LOGGER_CSV))
                    )
                }
            },
            dispatchers = asyncDispatchers,
        )
        try {
            val quickLogger = FakeLoggerManager()
            val quickWatch = quickCoordinator.watch(quickLogger, car)
            quickLogger.simulateStart(sampleCount = 3, startTime = 1_700_000_000_000L)
            awaitCondition("quick rec1 recording") { quickWatch.phase.value == RecordingCoordinator.Phase.RECORDING }
            quickLogger.stopLogging()
            awaitCondition("quick rec1 failed") { quickWatch.save.value is RecordingSaveStatus.Failed && quickWatch.phase.value == RecordingCoordinator.Phase.IDLE }

            quickWatch.retry()
            runBlocking { enteredQuickRetry.await() }
            // Start AND stop Recording 2 while Recording 1 retry is still in SAVING.
            quickLogger.simulateStart(sampleCount = 12, startTime = 1_700_000_240_000L)
            Thread.sleep(50)
            quickLogger.stopLogging()
            Thread.sleep(50)
            releaseQuickRetry.complete(Unit)
            awaitCondition("Recording 2 started and stopped mid-retry is saved", timeoutMs = 3_000L) {
                quickSaves.get() == 3 && quickWatch.phase.value == RecordingCoordinator.Phase.IDLE
            }
            assertEquals(3, quickSaves.get(), "Recording 2 started and stopped mid-retry must be saved")
        } finally {
            quickCoordinator.close()
            controller.close()
        }
    }

    @Test
    fun `StoreCarLogLibraryRepository changes observes external RevisionLogStore imports`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val repo = StoreCarLogLibraryRepository(controller)
        try {
            val customer = store.addCustomer("You")
            val bin = File(dir, "stock.bin").also { it.writeBytes(ByteArray(32)) }
            val car = store.createCar(customer.id, "S4", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
            val logFile = File("example/me7/logs/me7/log_typical_20200825_141742.csv").copyTo(File(dir, "ext_log.csv"))
            val before = repo.changes.value
            val results = controller.logStore.import(car, 0, listOf(logFile))
            assertTrue(results.first() is ImportResult.Imported, "Expected import to succeed, got: $results")
            assertTrue(
                repo.changes.value > before,
                "StoreCarLogLibraryRepository.changes must increment when RevisionLogStore is mutated externally"
            )
        } finally {
            repo.close()
            controller.close()
        }
    }

    @Test
    fun `StoreProjectWorkspaceRepository keeps custom ME7 and MED17 headers strictly per-car without mutating enum defaults`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val gw = createStoreBinWriteGateway(controller.draftService)
        val cal = StoreCalibrationRepository(controller, gw, asyncDispatchers)
        val drafts = StoreDraftRepository(controller.draftService, controller.logStore)
        val repo = StoreProjectWorkspaceRepository(controller, cal, drafts, InMemoryUiPreferencesStore())
        try {
            val customer = store.addCustomer("You")
            val car = store.createCarWithoutBin(customer.id, "MED17", EcuPlatform.MED17, null, CarDefinitions(), null, null)
            controller.openCar(car.id)
            repo.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "nmot_custom_leak_test")
            repo.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_ds1_custom_leak_test")
            assertEquals("nmot_custom_leak_test", repo.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
            assertEquals("rpm_ds1_custom_leak_test", repo.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
            assertEquals(
                Me7LogFileContract.Header.RPM_COLUMN_HEADER.defaultHeader,
                Me7LogFileContract.Header.RPM_COLUMN_HEADER.header,
                "Setting a car's ME7 log header must never mutate the global enum default"
            )
            assertEquals(
                Med17LogFileContract.Header.RPM_COLUMN_HEADER.defaultHeader,
                Med17LogFileContract.Header.RPM_COLUMN_HEADER.header,
                "Setting a car's MED17 log header must never mutate the global enum default"
            )
        } finally {
            repo.close()
            cal.close()
            controller.close()
        }
    }

    // ── Minimal fakes for RecordingCoordinator unit tests ─────────────────────

    private class FakeLoggerManager : LoggerManager {
        private val _status = MutableStateFlow(LoggerStatus.CONNECTED)
        override val status: StateFlow<LoggerStatus> = _status
        private val _statusMessage = MutableStateFlow("")
        override val statusMessage: StateFlow<String> = _statusMessage
        private val _samples = MutableSharedFlow<LogSample>(extraBufferCapacity = 16)
        override val samples: SharedFlow<LogSample> = _samples
        private val _variables = MutableStateFlow<List<LogVariable>>(emptyList())
        override val variables: StateFlow<List<LogVariable>> = _variables
        private val _session = MutableStateFlow<LogSession?>(null)
        override val session: StateFlow<LogSession?> = _session

        fun simulateStart(sampleCount: Int, startTime: Long) {
            val s = LogSession(startTime = startTime, variables = emptyList())
            repeat(sampleCount) { i -> s.samples.add(LogSample(i * 0.1, doubleArrayOf())) }
            _session.value = s
            _status.value = LoggerStatus.LOGGING
        }

        override suspend fun connect(config: LoggerConfig) { _status.value = LoggerStatus.CONNECTED }
        override suspend fun disconnect() { _status.value = LoggerStatus.DISCONNECTED }
        override suspend fun startLogging() { _status.value = LoggerStatus.LOGGING }
        override suspend fun stopLogging() { _status.value = LoggerStatus.CONNECTED }
    }

    private fun fakeLogLibrary(
        onSave: (Car, Int, LogSession, String) -> ImportResult,
    ): CarLogLibraryRepository = object : CarLogLibraryRepository, LogSettingsStub {
        override fun effectiveSettingsFor(car: Car): ConfigurationProfile? = car.setup.settings
        override val changes: StateFlow<Long> = MutableStateFlow(0L)
        override fun list(carId: String, revision: Int): List<StoredLog> = emptyList()
        override fun listCar(car: Car): Map<Int, List<StoredLog>> = emptyMap()
        override fun count(carId: String, revision: Int): Int = 0
        override fun find(carId: String, logId: String): StoredLog? = null
        override fun import(car: Car, revision: Int, files: List<File>): List<ImportResult> = emptyList()
        override fun saveRecording(car: Car, revision: Int, session: LogSession, fileName: String): ImportResult =
            onSave(car, revision, session, fileName)
        override fun onTheCar(car: Car): Revision? = car.revisions.firstOrNull { it.onTheCar }
        override fun defaultRevision(car: Car): Revision? = car.revisions.firstOrNull()
        override fun getChoice(carId: String, toolKey: String): CarLogLibraryRepository.ToolLogChoice? = null
        override fun setChoice(carId: String, toolKey: String, choice: CarLogLibraryRepository.ToolLogChoice) {}
        override fun resetChoice(carId: String, toolKey: String) {}
        override fun reloadCount(carId: String, toolKey: String): Int = 0
        override fun bumpReload(carId: String, toolKey: String) {}
        override fun clearChoices() {}
    }
}
