package replay

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.me7log.Me7LogParser
import data.project.CarDefinitions
import data.project.CurrentProject
import org.junit.jupiter.api.Tag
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
 * Expected: example/me7/logs/me7/log_typical_20180722_131032.csv has 7224 optimizer rows
 * (7247 lines, the header block and the unit rows are not data).
 */
@Tag("replay")
class LogHeadersCarReopenReplayTest : ProjectReplayTest() {

    private val log = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")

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
            assertTrue(rows() in 7220..7225, "the ME7 log parses when the car is first opened: ${rows()}")

            CurrentProject.captureNow()   // what a settings change or a car switch runs
            CurrentProject.closeCar()
            CurrentProject.openCar(car.id)

            assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header)
            val reopened = rows()
            assertTrue(reopened in 7220..7225, "the ME7 log parses after capture and reopen: $reopened rows")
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
    fun `a capture during an unsaved header change does not put it into the car`() {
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
            assertTrue(rows() in 7220..7225, "the ME7 log parses after the reopen: ${rows()} rows")
        } finally {
            data.preferences.kfmiop.KfmiopPreferences.maxBoostPressure = boostBefore
            headersBefore.forEach { (h, v) -> h.header = v }
        }
    }
}
