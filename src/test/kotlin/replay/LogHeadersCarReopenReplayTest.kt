package replay

import data.contract.Med17LogFileContract
import data.logs.ImportResult
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.me7log.Me7LogParser
import data.project.CarDefinitions
import domain.port.CalibrationMapSlot
import androidx.compose.ui.test.ExperimentalTestApi
import org.junit.jupiter.api.Tag
import ui.screens.fueltrim.FuelTrimScreen
import kotlin.time.Duration.Companion.minutes
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runReplayUiTest

/**
 * An ME7 car is opened, the app records its settings into the car (the capture every settings change
 * and every car switch runs), the car is opened again: its ME7 log columns still carry the ME7 names,
 * so an ME7 log parses to its rows. The MED17 column names share keys with the ME7 ones (RPM, STFT, ...);
 * they must never end up in an ME7 car.
 *
 * Expected: example/me7/logs/me7/log_typical_20180722_131032.csv parses to exactly 7224 optimizer rows.
 * Counted by hand (python over the file, no MxT code): the file has 7247 lines; the first 24 are the logger's
 * banner, the column-name line (22), the unit line (23) and the pretty-name line (24); the 7224 lines after them
 * are samples, and every one holds a number in each of the nine columns the optimizer parse needs (TimeStamp,
 * nmot, wdkba, ldtvm, pus_w, pvdks_w, pssol_w, rlsol_w, rl_w), so none is dropped.
 *
 * The same holds the other way round for a 404E MED17 car: its DS1 column names (nmot_w, rl_w, ...) must not
 * become the ME7 ones (nmot, ...), or Fuel Trim fails with "Required fuel trim headers were not found: nmot".
 * The car is opened, captured and reopened, then the real Fuel Trim screen loads each of the three DS1 logs of
 * the Fuel Trim session and shows "Processed N samples" (the log rows it examined before any filter).
 * Expected N, counted by hand (python over each CSV, no MxT code): line 1 is the DS1 firmware line, line 2 the
 * column names, the rest are samples; a sample counts when its Time, nmot_w and rl_w cells are numbers and one of
 * frm_w, fr_w, fra_w, longft1_w is a number (what the Fuel Trim parse needs).
 *   2023-05-19_21.08.33: 12000 samples, all count    -> 12000
 *   2024-05-19_00.38.06:  4858 samples, all count    ->  4858
 *   2024-10-25_17.50.39: 12038 samples, 1378 count   ->  1378 (the others have no nmot_w or rl_w value)
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class LogHeadersCarReopenReplayTest : ProjectReplayTest() {

    private val log = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")
    private val ME7_ROWS = 7224

    private fun rows(headers: Map<Me7LogFileContract.Header, String> = Me7LogFileContract.DEFAULT_HEADERS) =
        Me7LogParser(headers)
            .parseLogFile(Me7LogParser.LogType.OPTIMIZER, log)[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!.size

    @Test
    fun `an ME7 car keeps its log column names across capture and reopen`() {
        val store = firstStart()
        val fx = projectFixture!!
        val ws = fx.workspace
        val customer = store.addCustomer("Customer")
        val bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
        val car = store.createCar(
            customerId = customer.id, name = "ME7 car", family = EcuPlatform.ME7, stockBin = bin,
            definitions = CarDefinitions(xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").absolutePath),
            profileName = null, partNumber = null,
        )
        fx.controller.openCustomer(customer.id)
        fx.controller.openCar(car.id)
        assertEquals(ME7_ROWS, rows(ws.state.value.logHeaders), "the ME7 log parses to its rows when the car is first opened")

        fx.settings.saveKfmiopSettings(fx.settings.loadKfmiopSettings())
        fx.controller.closeCar()
        fx.controller.openCar(car.id)

        assertEquals("nmot", ws.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
        assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header)
        assertEquals(ME7_ROWS, rows(ws.state.value.logHeaders), "the ME7 log parses to its rows after capture and reopen")
    }

    /**
     * Custom headers saved on another car (e.g. a MED9 car using nmot_w/ti_w) must never bleed into
     * an ME7 car when its settings are saved and it is reopened.
     */
    @Test
    fun `a capture while a sibling MED9 car holds custom column names leaves the ME7 car with ME7 defaults`() {
        val store = firstStart()
        val fx = projectFixture!!
        val ws = fx.workspace
        val customer = store.addCustomer("Customer")
        val car = store.createCar(
            customerId = customer.id, name = "ME7 car", family = EcuPlatform.ME7,
            stockBin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin"),
            definitions = CarDefinitions(xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").absolutePath),
            profileName = null, partNumber = null,
        )
        val med9Car = store.createCar(
            customerId = customer.id, name = "MED9 car", family = EcuPlatform.MED9,
            stockBin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin"),
            definitions = CarDefinitions(xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").absolutePath),
            profileName = null, partNumber = null,
        )
        fx.controller.openCustomer(customer.id)
        fx.controller.openCar(med9Car.id)
        ws.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "nmot_w")
        ws.setLogHeader(Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER, "ti_w")

        fx.controller.openCar(car.id)
        val currentKfmiop = fx.settings.loadKfmiopSettings()
        fx.settings.saveKfmiopSettings(currentKfmiop.copy(maxBoostPressure = currentKfmiop.maxBoostPressure + 1.0))

        fx.controller.closeCar()
        fx.controller.openCar(car.id)

        assertEquals("nmot", ws.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
        assertEquals(
            Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER.defaultHeader,
            ws.state.value.logHeaders[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER],
        )
        assertEquals(ME7_ROWS, rows(ws.state.value.logHeaders), "the ME7 log parses to its rows after the reopen")
    }

    @Test
    @RequiresPrivateTestData
    fun `a 404E car keeps its MED17 log column names across capture and reopen, Fuel Trim reads the DS1 logs`() {
        val expected = listOf(
            "example/med17/logs/2023-05-19_21.08.33_log.csv" to "12,000",
            "example/med17/logs/2024-05-19_00.38.06_log.csv" to "4,858",
            "example/med17/logs/2024-10-25_17.50.39_log.csv" to "1,378",
        )
        val store = firstStart()
        val fx = projectFixture!!
        val ws = fx.workspace
        val customer = store.addCustomer("Customer")
        val car = store.createCar(
            customerId = customer.id, name = "404E car", family = EcuPlatform.MED17,
            stockBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"),
            definitions = CarDefinitions(xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf").absolutePath),
            profileName = null, partNumber = null,
        )
        // The user also has an ME7 car: opening it and switching to the 404E applies the ME7 names first
        val me7Car = store.createCar(
            customerId = customer.id, name = "ME7 car", family = EcuPlatform.ME7,
            stockBin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin"),
            definitions = CarDefinitions(xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").absolutePath),
            profileName = null, partNumber = null,
        )
        fx.controller.openCustomer(customer.id)
        fx.controller.openCar(me7Car.id)
        fx.settings.saveKfmiopSettings(fx.settings.loadKfmiopSettings())
        fx.controller.closeCar()
        fx.controller.openCar(car.id)
        fx.settings.saveKfmiopSettings(fx.settings.loadKfmiopSettings())
        fx.controller.closeCar()
        fx.controller.openCar(car.id)

        fuelTrimOnTheDs1Logs(expected)
        assertEquals("nmot_w", ws.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
        assertEquals("nmot", ws.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
    }

    /**
     * The DS1 logs go into the open car's R0, the revision its tools read; the real Fuel Trim screen reads each
     * one alone (kept in "Change logs") and shows exactly the hand-counted "Processed N samples".
     */
    private fun fuelTrimOnTheDs1Logs(expected: List<Pair<String, String>>) {
        val fx = projectFixture ?: ReplayHarness.currentFixture()
        val car = fx.openCar ?: error("The 404E car is not open")
        val revision = fx.logLibrary.defaultRevision(car)?.number ?: error("The 404E car has no revision")
        fx.logLibrary.import(car, revision, expected.map { PrivateTestData.file(it.first) }).forEach {
            assertTrue(it is ImportResult.Imported, "the 404E car did not take a DS1 log: $it")
        }
        // Fuel Trim reads the revision's logs once its rk_w table is known. Select the table the bundled MED17
        // profile selects, without applying the profile: that would also set the log column names under test.
        val rkwTable = "Rel fuel mass fac inj type corr HO1 Gasoline 0"
        val rkw = awaitFlow(
            fx.calibration.state,
            "404E car maps containing '$rkwTable'",
            60_000,
        ) { state -> state.tables.any { it.first.tableName == rkwTable } }
            .tables.first { it.first.tableName == rkwTable }
        fx.selectMap(CalibrationMapSlot.RKW, rkw.first)
        runReplayUiTest(testTimeout = 5.minutes) {
            setContent { fx.ProvideKoin { FuelTrimScreen() } }
            awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded ${expected.size} file(s)") || it.startsWith("Error") }
            showView("samples") // the "Processed N samples" line is under the Samples view
            for ((path, samples) in expected) {
                loadLog(PrivateTestData.file(path))   // fails on "Error ...": no missing-header error
                waitUntil(timeoutMillis = 120_000) { hasTextOnScreen("Processed $samples samples") }
                assertTrue(!hasTextOnScreen("headers were not found"), "$path: a missing-header error is shown")
            }
        }
    }

    /**
     * (c) The MED17 direction: the user applies a profile that carries ME7 log columns and no MED17 ones (the bundled
     * ME7_27T_A4_A6: logHeaders only, RPM = nmot) on an ME7 car, and then makes a 404E car. Its MED17 RPM column
     * must still be nmot_w, not the profile's ME7 nmot, and the three DS1 logs parse for Fuel Trim to the hand-counted
     * rows (see the class comment).
     */
    @Test
    @RequiresPrivateTestData
    fun `an ME7 profile applied before a 404E car is made does not put nmot into the MED17 columns`() {
        val expected = listOf(
            "example/med17/logs/2023-05-19_21.08.33_log.csv" to "12,000",
            "example/med17/logs/2024-05-19_00.38.06_log.csv" to "4,858",
            "example/med17/logs/2024-10-25_17.50.39_log.csv" to "1,378",
        )
        val store = firstStart()
        val fx = projectFixture!!
        val ws = fx.workspace
        val customer = store.addCustomer("Customer")
        val me7Car = store.createCar(
            customerId = customer.id, name = "ME7 car", family = EcuPlatform.ME7,
            stockBin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin"),
            definitions = CarDefinitions(xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").absolutePath),
            profileName = null, partNumber = null,
        )
        fx.controller.openCustomer(customer.id)
        fx.controller.openCar(me7Car.id)
        fx.applyBundledProfile("/profiles/ME7_27T_A4_A6.mxtprofile.json")

        val car = store.createCar(
            customerId = customer.id, name = "404E car", family = EcuPlatform.MED17,
            stockBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"),
            definitions = CarDefinitions(xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf").absolutePath),
            profileName = null, partNumber = null,
        )
        fx.controller.openCar(car.id)
        fx.settings.saveKfmiopSettings(fx.settings.loadKfmiopSettings())
        fx.controller.closeCar()
        fx.controller.openCar(car.id)

        assertEquals("nmot_w", ws.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
        fuelTrimOnTheDs1Logs(expected)
    }

    /**
     * (d) The same on the New car screen: with an ME7 car open the user applies ME7_27T_A4_A6 (logHeaders only,
     * RPM = nmot) and then makes the 404E car on the New car screen. Opened, persisted, reopened: MED17 RPM is
     * still nmot_w and Fuel Trim reads the DS1 logs.
     */
    @Test
    @RequiresPrivateTestData
    fun `a 404E car made on the New car screen after an ME7 profile keeps nmot_w`() {
        val expected = listOf(
            "example/med17/logs/2023-05-19_21.08.33_log.csv" to "12,000",
            "example/med17/logs/2024-05-19_00.38.06_log.csv" to "4,858",
            "example/med17/logs/2024-10-25_17.50.39_log.csv" to "1,378",
        )
        fun folder(bin: File, xdf: File): File {
            val dir = tempDir("mxt-user-folder")
            bin.copyTo(File(dir, bin.name)); xdf.copyTo(File(dir, xdf.name))
            return File(dir, bin.name)
        }
        val root = tempDir("mxt-store")
        firstStart(root)
        val fx = projectFixture!!
        val chooser = FakeFileChooser()
        lateinit var carId: String
        app(chooser) {
            addCustomer("Customer")
            createCar(chooser, folder(File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin"),
                File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")), "ME7 car")
            fx.applyBundledProfile("/profiles/ME7_27T_A4_A6.mxtprofile.json")
            click("rail-new-car")   // the New car screen, from the open ME7 car's rail
            chooser.queueOpen(folder(PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"),
                PrivateTestData.file("example/med17/404E/404E_normal.xdf")))
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            waitForTag("new-car-name")
            if (exists("new-car-profile-none")) click("new-car-profile-none")   // a profile's own MED17 names would overwrite the ME7 ones
            typeInto("new-car-name", "404E car")
            click("new-car-create")
            waitForTag("revisions-title")
            carId = (fx.openCar ?: error("no car is open after Create car")).id
            fx.settings.saveKfmiopSettings(fx.settings.loadKfmiopSettings())
        }
        fx.controller.closeCar()
        fx.controller.openCar(carId)
        assertEquals("nmot_w", fx.workspace.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
        fuelTrimOnTheDs1Logs(expected)
    }
}
