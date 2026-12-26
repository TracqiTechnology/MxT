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
import kotlin.test.assertFailsWith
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
    fun `DNWA keeps native trims and switched ignition together when DS1 is confirmed`() {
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
            assertTrue(text("strategy-hint").contains("Dyno Spectrum DS1"))
            click("strategy-apply")
            assertText("strategy-active", "Active · Dyno Spectrum DS1")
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
                assertText("strategy-active", "Active · Dyno Spectrum DS1")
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
    fun `confirmed DS1 survives profile application and OEM excludes switch targets even after restart`() {
        val root = tempDir()
        val store = firstStart(root)
        val chooser = FakeFileChooser()
        val stock = stockWithDefinitions()
        val ignition = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"
        val fuel = "PFI share normal op HOM warm"
        lateinit var id: String
        app(chooser) {
            addCustomer("DAZA")
            val car = createCar(chooser, stock, "RS3", chooseProfileOption = 0)
            id = car.id
            openSection("Setup")
            waitForMap(ignition) { _, _ -> true }
            assertText("strategy-active", "Active · Dyno Spectrum DS1")
            val fixture = projectFixture!!
            waitUntil(timeoutMillis = WAIT_MS) { fixture.openCar!!.setup.maps.isNotEmpty() }
            val assignments = fixture.openCar!!.setup.maps
            val switched = fixture.tables.first { it.first.tableName == ignition }
            click("strategy-OEM")
            assertTrue(fixture.tables.contains(switched), "selection is only a preview until applied")
            click("strategy-apply")
            waitUntil(timeoutMillis = WAIT_MS) { fixture.tables.none { it.first.tableName == ignition } }
            waitForMap(fuel) { _, _ -> true }
            assertFalse(fixture.tables.any { it.first.tableName == "$fuel Gasoline 0" })
            assertFalse(CarContext.forCar(fixture.openCar!!).module.writeTargetPolicy.supportsMapSwitching)
            assertEquals(assignments, fixture.openCar!!.setup.maps)
            val copy = stock.copyTo(File(tempDir(), "probe.bin"))
            for (target in listOf(switched, fixture.tables.first { it.first.tableName == fuel })) {
                val error = assertFailsWith<IllegalStateException> {
                    fixture.binWriter.writeBatchToFile(copy, listOf(target))
                }
                assertTrue(error.message.orEmpty().contains("DS1"), error.message)
            }
            assertContentEquals(stock.readBytes(), copy.readBytes())
        }

        restart(root)
        projectFixture!!.awaitTables()
        assertEquals(id, projectFixture!!.openCar!!.id)
        MxTAgentEngine(storeRoot = root).use { engine ->
            val result = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", id)
            })
            assertTrue(result.getValue("ok").jsonPrimitive.boolean, result.toString())
            val native = engine.mapList.first { it.first.tableName == fuel }
            assertFalse(engine.mapList.any { it.first.tableName == ignition })
            val probe = stock.copyTo(File(tempDir(), "headless.bin"))
            val refusal = assertFailsWith<IllegalStateException> { engine.binWriteGateway.checkBatch(probe, listOf(native)) }
            assertTrue(refusal.message.orEmpty().startsWith("Refusing to write '$fuel'"), refusal.message)
        }
        assertFalse(projectFixture!!.tables.any { it.first.tableName == ignition })
        app(chooser) {
            openSection("Setup")
            assertText("strategy-active", "Active · OEM Bosch (experimental)")
            click("strategy-AUTO")
            assertTrue(text("strategy-hint").contains("Dyno Spectrum DS1"))
            click("strategy-apply")
            waitForMap(ignition) { _, _ -> true }
            waitForMap("$fuel Gasoline 0") { _, _ -> true }
            assertTrue(CarContext.forCar(projectFixture!!.openCar!!).module.writeTargetPolicy.supportsMapSwitching)
        }
        assertContentEquals(stock.readBytes(), store.revisionBin(id, 0).readBytes())
    }

    @Test
    fun `New car recomputes strategy for chosen definitions and never attaches a DS1 profile to OEM`() {
        firstStart()
        val chooser = FakeFileChooser()
        val bin = stockWithDefinitions()
        app(chooser) {
            addCustomer("Manual choice")
            click("customer-home-new-car")
            chooser.queueOpen(bin)
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            assertTrue(text("strategy-hint").contains("Dyno Spectrum DS1"))
            click("new-car-profile-option-0")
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
            waitUntil(timeoutMillis = WAIT_MS) { text("strategy-hint").contains("Definitions suggest OEM Bosch") }
            assertFalse(exists("new-car-profile-option-0"))
            click("new-car-xdf-none")
            assertTrue(text("strategy-hint").contains("No strategy identified"))
            assertEnabled("new-car-create", false)
            click("strategy-DS1")
            assertEnabled("new-car-create", true)
            click("new-car-xdf-404E_normal.xdf")
            click("strategy-OEM")
            assertFalse(exists("new-car-profile-option-0"))
            assertTrue(text("strategy-hint").contains("read-only"))
            click("new-car-create")
            waitForTag("revisions-title")
            openSection("Setup")
            waitForMap("PFI share normal op HOM warm") { _, _ -> true }
            assertText("strategy-active", "Active · OEM Bosch (experimental)")
            val car = projectFixture!!.openCar!!
            assertEquals(Car.NO_PROFILE, car.profileName)
            assertTrue(car.setup.maps.isEmpty())
            val fixture = projectFixture!!
            val ds1 = fixture.controller.defaultProfiles.value.first { it.ecuPlatform == EcuPlatform.MED17.name }
            val refusal = fixture.controller.applyProfileForCar(car.id, ds1, fixture.defs)
            assertTrue(refusal.orEmpty().contains("manual map assignments"))
            fixture.controller.autoApplyProfileForCar(car.id, ds1, fixture.defs)
            assertEquals(car.setup, fixture.openCar!!.setup)
            assertEquals(Car.NO_PROFILE, fixture.openCar!!.profileName)
            val replacement = File(bin.parentFile, "404E_normal.xdf").copyTo(File(tempDir(), "new-404E.xdf"))
            chooser.queueOpen(replacement)
            click(setupOpenTag("xdf"))
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.openCar?.definitions?.xdf == replacement.absolutePath &&
                    projectFixture!!.tables.isNotEmpty()
            }
            assertText("strategy-active", "Active · OEM Bosch (experimental)")
            assertFalse(projectFixture!!.tables.any { it.first.tableName.endsWith("Gasoline 0") })
        }
    }
}
