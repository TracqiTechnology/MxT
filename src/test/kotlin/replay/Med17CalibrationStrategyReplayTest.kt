package replay

import agent.MxTAgentEngine
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import data.project.CarSetup
import domain.model.fueltrim.FuelTrimBulkApply
import ecu.api.CalibrationStrategy
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import support.PrivateTestData
import support.RequiresPrivateTestData

@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
@Tag("replay")
class Med17CalibrationStrategyReplayTest : ProjectReplayTest() {

    @Test
    fun `DNWA keeps native trims and switched ignition together when the binary is DS1`() {
        firstStart()
        val fixture = projectFixture!!
        fixture.openCar(
            family = EcuPlatform.MED17,
            bin = PrivateTestData.file("example/med17/404H/ots/ots-stage-2x-980cc.bin"),
            xdf = PrivateTestData.file("example/med17/404H/404H_normal.xdf"),
            profileName = Car.NO_PROFILE,
        )
        app(FakeFileChooser()) {
            openSection("Setup")
            assertEquals(domain.model.platform.CalibrationPlatform.MED17_DS1, fixture.calibration.state.value.platformPair.binary)
            assertFalse(exists("strategy-active"))
            val titles = fixture.tables.map { it.first.tableName }
            val trims = (1..3).map { "Rel fuel mass fac inj type corr HO$it" }
            assertEquals(trims, titles.filter { it in trims }.sorted())
            assertFalse(titles.any { it.startsWith("Rel fuel mass fac inj type corr HO1 Gasoline") })
            for (bank in listOf("Gasoline", "Ethanol")) {
                for (slot in 0..9) {
                    assertTrue("Ignition GDI+-PFI ex cam control/std valve lift (MAIN) $bank $slot" in titles)
                }
            }
        }
    }

    @Test
    fun switchingBetweenDazaAndDnwaKeepsTargetsWithTheirCar() {
        val store = firstStart()
        val fixture = projectFixture!!
        fun add(variant: String, name: String): Car {
            val input = tempDir()
            fun copy(file: String) = PrivateTestData.file("example/med17/$variant/$file").copyTo(File(input, file))
            return fixture.openCar(
                family = EcuPlatform.MED17,
                carName = name,
                bin = copy("MED17_1_62_STOCK.bin"),
                xdf = copy("${variant}_normal.xdf"),
                setup = CarSetup(calibrationStrategy = CalibrationStrategy.DS1),
                profileName = Car.NO_PROFILE,
            ).car
        }
        val daza = add("404E", "DAZA")
        val dnwa = add("404H", "DNWA")
        val originals = listOf(daza, dnwa).associate { it.id to store.revisionBin(it.id, 0).readBytes() }
        app(FakeFileChooser()) {
            for (car in listOf(daza, dnwa, daza)) {
                click("rail-car-${car.id}")
                waitForTag("revisions-title")
                openSection("Setup")
                val switched = car.id == daza.id
                val ignition = if (switched) "Ignition GDI" else "Ignition GDI+-PFI"
                waitForMap("$ignition ex cam control/std valve lift (MAIN) Gasoline 0") { _, _ -> true }
                assertEquals(car.id, fixture.openCar?.id)
                assertEquals(domain.model.platform.CalibrationPlatform.MED17_DS1, fixture.calibration.state.value.platformPair.binary)
                val tables = FuelTrimBulkApply.enumerateRkwTables(fixture.tables)
                assertEquals(if (switched) 63 else 3, tables.size)
                assertEquals(if (switched) 60 else 0, FuelTrimBulkApply.selectByMapSwitch(tables, true).size)
                assertEquals(3, FuelTrimBulkApply.selectByMapSwitch(tables, false).size)
                assertFalse(fixture.tables.any { (def, _) ->
                    def.tableName == "Ignition GDI${if (switched) "+-PFI" else ""} ex cam control/std valve lift (MAIN) Gasoline 0"
                })
            }
        }
        for ((id, bytes) in originals) assertContentEquals(bytes, store.revisionBin(id, 0).readBytes())
    }

    private fun stockWithDefinitions(): File {
        val folder = tempDir("mxt-strategy")
        fun copy(name: String) = PrivateTestData.file("example/med17/404E/$name").copyTo(File(folder, name))
        copy("404E_normal.xdf")
        return copy("MED17_1_62_STOCK.bin")
    }

    @Test
    fun `detected DS1 keeps its profile and targets after restart despite legacy stock strategy`() {
        val root = tempDir()
        val store = firstStart(root)
        val chooser = FakeFileChooser()
        val stock = stockWithDefinitions()
        val ignition = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"
        val fuel = "PFI share normal op HOM warm"
        lateinit var id: String
        lateinit var assignments: Map<String, data.project.MapAssignment>
        app(chooser) {
            addCustomer("DAZA")
            val car = createCar(chooser, stock, "RS3", chooseProfileOption = 0)
            id = car.id
            openSection("Setup")
            waitForMap(ignition) { _, _ -> true }
            val fixture = projectFixture!!
            waitUntil(timeoutMillis = WAIT_MS) { fixture.openCar!!.setup.maps.isNotEmpty() }
            assignments = fixture.openCar!!.setup.maps
            fixture.controller.setCalibrationStrategy(id, CalibrationStrategy.OEM)
            waitForMap("$fuel Gasoline 0") { _, _ -> true }
            assertTrue(CarContext.forCar(fixture.openCar!!).module.writeTargetPolicy.supportsMapSwitching)
            assertEquals(assignments, fixture.openCar!!.setup.maps)
        }

        restart(root)
        projectFixture!!.awaitTables()
        assertEquals(id, projectFixture!!.openCar!!.id)
        assertEquals(assignments, projectFixture!!.openCar!!.setup.maps)
        MxTAgentEngine(storeRoot = root).use { engine ->
            val result = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", id)
            })
            assertTrue(result.getValue("ok").jsonPrimitive.boolean, result.toString())
            assertTrue(engine.mapList.any { it.first.tableName == ignition })
            val native = engine.mapList.first { it.first.tableName == fuel }
            val copy = stock.copyTo(File(tempDir(), "headless.bin"))
            engine.binWriteGateway.checkBatch(copy, listOf(native))
            assertContentEquals(stock.readBytes(), copy.readBytes())
        }
        assertTrue(projectFixture!!.tables.any { it.first.tableName == ignition })
        assertContentEquals(stock.readBytes(), store.revisionBin(id, 0).readBytes())
    }

    @Test
    fun `new car judges the definition chosen during creation`() {
        firstStart()
        val chooser = FakeFileChooser()
        val bin = stockWithDefinitions()
        app(chooser) {
            addCustomer("Manual choice")
            click("customer-home-new-car")
            chooser.queueOpen(bin)
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            click("new-car-profile-none")
            typeInto("new-car-name", "TT RS")
            click("new-car-change")
            val nativeOnly = File(tempDir(), "native.xdf").apply {
                writeText("""<XDFFORMAT version="1.50"><XDFHEADER><baseoffset>0</baseoffset></XDFHEADER>
                    <XDFTABLE uniqueid="0x0" flags="0x0"><title>KFZW</title><XDFAXIS id="z">
                    <EMBEDDEDDATA mmedaddress="0x120" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/>
                    <MATH equation="X"><VAR id="X"/></MATH></XDFAXIS></XDFTABLE></XDFFORMAT>""")
            }
            chooser.queueOpen(nativeOnly)
            click("new-car-xdf-browse")
            assertEnabled("new-car-create", true)
            click("new-car-create")
            waitForTag("revisions-title")
            openSection("Setup")
            waitForMap("KFZW") { _, _ -> true }
            assertText("draft-platform-mismatch", "Stock definition · DS1 binary")
            assertEquals(Car.NO_PROFILE, projectFixture!!.openCar!!.profileName)
            assertFalse(CarContext.forCar(projectFixture!!.openCar!!).module.writeTargetPolicy.supportsMapSwitching)
        }
    }
}
