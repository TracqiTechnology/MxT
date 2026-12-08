package replay

import data.contract.Med17LogFileContract
import data.logs.ImportResult
import data.logs.ProjectAccess
import data.parser.bin.BinParser
import data.preferences.rkw.RkwPreferences
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.me7log.Me7LogParser
import data.project.CarDefinitions
import data.project.CurrentProject
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Tag
import ui.screens.fueltrim.FuelTrimScreen
import kotlin.time.Duration.Companion.minutes
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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

    private fun rows() = Me7LogParser()
        .parseLogFile(Me7LogParser.LogType.OPTIMIZER, log)[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!.size

    @Test
    fun `an ME7 car keeps its log column names across capture and reopen`() {
        val headersBefore = Me7LogFileContract.Header.entries.associateWith { it.header }
        try {
            val store = firstStart()
            val customer = store.addCustomer("Customer")
            val bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
            val car = store.createCar(
                customerId = customer.id, name = "ME7 car", family = EcuPlatform.ME7, stockBin = bin,
                definitions = CarDefinitions(xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").absolutePath),
                profileName = null, partNumber = null,
                setup = data.project.PrefsBridge.captureSetup("ME7 car"),
            )
            CurrentProject.openCustomer(customer.id)
            CurrentProject.openCar(car.id)
            assertEquals(ME7_ROWS, rows(), "the ME7 log parses to its rows when the car is first opened")

            CurrentProject.captureNow()   // what a settings change or a car switch runs
            CurrentProject.closeCar()
            CurrentProject.openCar(car.id)

            assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header)
            assertEquals(ME7_ROWS, rows(), "the ME7 log parses to its rows after capture and reopen")
        } finally {
            headersBefore.forEach { (h, v) -> h.header = v }
        }
    }

    /**
     * A test (the MED9 log tests do it) sets a column name on the enum for a while without saving it. A capture
     * that lands meanwhile (the preference listener runs one on the UI thread) must not record that name into
     * the car: reopening the car afterwards gives the ME7 defaults.
     */
    @Test
    fun `a capture while a test holds an unsaved column name leaves the car with the ME7 defaults`() {
        val headersBefore = Me7LogFileContract.Header.entries.associateWith { it.header }
        val boostBefore = data.preferences.kfmiop.KfmiopPreferences.maxBoostPressure
        try {
            val store = firstStart()
            val customer = store.addCustomer("Customer")
            val car = store.createCar(
                customerId = customer.id, name = "ME7 car", family = EcuPlatform.ME7,
                stockBin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin"),
                definitions = CarDefinitions(xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").absolutePath),
                profileName = null, partNumber = null,
                setup = data.project.PrefsBridge.captureSetup("ME7 car"),
            )
            CurrentProject.openCustomer(customer.id)
            CurrentProject.openCar(car.id)

            Me7LogFileContract.Header.RPM_COLUMN_HEADER.header = "nmot_w"       // as Med9LogParserTest.setup does
            Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER.header = "ti_w"
            // a settings change fires the preference listener, which captures on the UI thread
            data.preferences.kfmiop.KfmiopPreferences.maxBoostPressure += 1.0
            java.awt.EventQueue.invokeAndWait { }      // drain what the listener queued
            CurrentProject.captureNow()
            Me7LogFileContract.Header.entries.forEach { it.header = headersBefore.getValue(it) }   // the test's teardown

            CurrentProject.closeCar()
            CurrentProject.openCar(car.id)

            assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header)
            assertEquals(headersBefore.getValue(Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER),
                Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER.header)
            assertEquals(ME7_ROWS, rows(), "the ME7 log parses to its rows after the reopen")
        } finally {
            data.preferences.kfmiop.KfmiopPreferences.maxBoostPressure = boostBefore
            headersBefore.forEach { (h, v) -> h.header = v }
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `a 404E car keeps its MED17 log column names across capture and reopen, Fuel Trim reads the DS1 logs`() {
        val me7Before = Me7LogFileContract.Header.entries.associateWith { it.header }
        val med17Before = Med17LogFileContract.Header.entries.associateWith { it.header }
        val expected = listOf(
            "example/med17/logs/2023-05-19_21.08.33_log.csv" to "12,000",
            "example/med17/logs/2024-05-19_00.38.06_log.csv" to "4,858",
            "example/med17/logs/2024-10-25_17.50.39_log.csv" to "1,378",
        )
        try {
            val store = firstStart()
            val customer = store.addCustomer("Customer")
            val car = store.createCar(
                customerId = customer.id, name = "404E car", family = EcuPlatform.MED17,
                stockBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"),
                definitions = CarDefinitions(xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf").absolutePath),
                profileName = null, partNumber = null,
                setup = data.project.PrefsBridge.captureSetup("404E car"),
            )
            // The user also has an ME7 car: opening it and switching to the 404E applies the ME7 names first
            val me7Car = store.createCar(
                customerId = customer.id, name = "ME7 car", family = EcuPlatform.ME7,
                stockBin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin"),
                definitions = CarDefinitions(xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").absolutePath),
                profileName = null, partNumber = null,
                setup = data.project.PrefsBridge.captureSetup("ME7 car"),
            )
            CurrentProject.openCustomer(customer.id)
            CurrentProject.openCar(me7Car.id)
            CurrentProject.captureNow()
            CurrentProject.closeCar()
            CurrentProject.openCar(car.id)
            CurrentProject.captureNow()   // what a settings change or a car switch runs
            CurrentProject.closeCar()
            CurrentProject.openCar(car.id)

            fuelTrimOnTheDs1Logs(expected)
            assertEquals("nmot_w", Med17LogFileContract.Header.RPM_COLUMN_HEADER.header)
            assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header)
        } finally {
            me7Before.forEach { (h, v) -> h.header = v }
            med17Before.forEach { (h, v) -> h.header = v }
        }
    }

    /**
     * The DS1 logs go into the open car's R0, the revision its tools read; the real Fuel Trim screen reads each
     * one alone (kept in "Change logs") and shows exactly the hand-counted "Processed N samples".
     */
    private fun fuelTrimOnTheDs1Logs(expected: List<Pair<String, String>>) {
        val car = CurrentProject.car.value ?: error("The 404E car is not open")
        val revision = ProjectAccess.defaultRevision(car)?.number ?: error("The 404E car has no revision")
        ProjectAccess.logs().import(car, revision, expected.map { PrivateTestData.file(it.first) }).forEach {
            assertTrue(it is ImportResult.Imported, "the 404E car did not take a DS1 log: $it")
        }
        // Fuel Trim reads the revision's logs once its rk_w table is known. Select the table the bundled MED17
        // profile selects, without applying the profile: that would also set the log column names under test.
        val rkwTable = "Rel fuel mass fac inj type corr HO1 Gasoline 0"
        val deadline = System.currentTimeMillis() + 60_000
        while (BinParser.mapList.value.none { it.first.tableName == rkwTable } && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
        }
        val rkw = BinParser.mapList.value.firstOrNull { it.first.tableName == rkwTable }
            ?: error("the 404E car's maps have no '$rkwTable'")
        RkwPreferences.setSelectedMap(rkw.first)
        runComposeUiTest(testTimeout = 5.minutes) {
            setContent { FuelTrimScreen() }
            awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded ${expected.size} file(s)") || it.startsWith("Error") }
            for ((path, samples) in expected) {
                loadLog(PrivateTestData.file(path))   // fails on "Error ...": no missing-header error
                waitUntil(timeoutMillis = 120_000) { hasTextOnScreen("Processed $samples samples") }
                assertTrue(!hasTextOnScreen("headers were not found"), "$path: a missing-header error is shown")
            }
        }
    }

    /**
     * (c) The MED17 direction: the user applies a profile that carries ME7 log columns and no MED17 ones (the bundled
     * ME7_27T_A4_A6: logHeaders only, RPM = nmot) on the Configuration screen, and then makes a 404E car. The car's
     * settings are captured when it is made: its MED17 RPM column must still be nmot_w, not the profile's ME7 nmot,
     * and the three DS1 logs parse for Fuel Trim to the hand-counted rows (see the class comment).
     */
    @Test
    @RequiresPrivateTestData
    fun `an ME7 profile applied before a 404E car is made does not put nmot into the MED17 columns`() {
        val me7Before = Me7LogFileContract.Header.entries.associateWith { it.header }
        val med17Before = Med17LogFileContract.Header.entries.associateWith { it.header }
        val expected = listOf(
            "example/med17/logs/2023-05-19_21.08.33_log.csv" to "12,000",
            "example/med17/logs/2024-05-19_00.38.06_log.csv" to "4,858",
            "example/med17/logs/2024-10-25_17.50.39_log.csv" to "1,378",
        )
        try {
            val store = firstStart()
            val customer = store.addCustomer("Customer")
            val stream = data.profile.ProfileManager::class.java.getResourceAsStream("/profiles/ME7_27T_A4_A6.mxtprofile.json")
                ?: error("profile not found")
            data.profile.ProfileManager.applyProfile(
                kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                    .decodeFromString(data.profile.ConfigurationProfile.serializer(), stream.bufferedReader().readText())
            )
            val car = store.createCar(
                customerId = customer.id, name = "404E car", family = EcuPlatform.MED17,
                stockBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"),
                definitions = CarDefinitions(xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf").absolutePath),
                profileName = null, partNumber = null,
                setup = data.project.PrefsBridge.captureSetup("404E car"),
            )
            CurrentProject.openCustomer(customer.id)
            CurrentProject.openCar(car.id)
            CurrentProject.captureNow()
            CurrentProject.closeCar()
            CurrentProject.openCar(car.id)

            assertEquals("nmot_w", Med17LogFileContract.Header.RPM_COLUMN_HEADER.header)
            fuelTrimOnTheDs1Logs(expected)
        } finally {
            me7Before.forEach { (h, v) -> h.header = v }
            med17Before.forEach { (h, v) -> h.header = v }
        }
    }

    /**
     * (d) The same on the New car screen: with an ME7 car open the user applies ME7_27T_A4_A6 (logHeaders only,
     * RPM = nmot) and then makes the 404E car on the New car screen, so its setup is captured after ME7's names
     * were written last. Opened, captured, reopened: MED17 RPM is still nmot_w and Fuel Trim reads the DS1 logs.
     */
    @Test
    @RequiresPrivateTestData
    fun `a 404E car made on the New car screen after an ME7 profile keeps nmot_w`() {
        val me7Before = Me7LogFileContract.Header.entries.associateWith { it.header }
        val med17Before = Med17LogFileContract.Header.entries.associateWith { it.header }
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
        try {
            val root = tempDir("mxt-store")
            firstStart(root)
            val chooser = FakeFileChooser()
            lateinit var carId: String
            app(chooser) {
                addCustomer("Customer")
                createCar(chooser, folder(File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin"),
                    File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")), "ME7 car")
                val stream = data.profile.ProfileManager::class.java.getResourceAsStream("/profiles/ME7_27T_A4_A6.mxtprofile.json")
                    ?: error("profile not found")
                data.profile.ProfileManager.applyProfile(
                    kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                        .decodeFromString(data.profile.ConfigurationProfile.serializer(), stream.bufferedReader().readText())
                )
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
                carId = (CurrentProject.car.value ?: error("no car is open after Create car")).id
                CurrentProject.captureNow()
            }
            CurrentProject.closeCar()
            CurrentProject.openCar(carId)
            assertEquals("nmot_w", Med17LogFileContract.Header.RPM_COLUMN_HEADER.header)
            fuelTrimOnTheDs1Logs(expected)
        } finally {
            me7Before.forEach { (h, v) -> h.header = v }
            med17Before.forEach { (h, v) -> h.header = v }
        }
    }
}
