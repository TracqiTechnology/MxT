package data.project

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** `car.json` from before the "On the car" block: what the car's pages held becomes its hardware, a default does not. */
class CarHardwareMigrationTest {

    /** Writes `car.json` as MxT wrote it, with no `hardware` under `setup` by default. */
    private fun writeLegacyCar(root: File, family: String, settings: String?, setupExtra: String = "", carExtra: String = ""): File {
        val folder = File(root, "cars/old").apply { mkdirs() }
        val setup = listOfNotNull(settings?.let { """"settings":$it""" }, setupExtra.takeIf { it.isNotEmpty() }).joinToString(",")
        return File(folder, "car.json").apply {
            writeText(
                """{"id":"old","customerId":"c","name":"S4","family":"$family","createdAt":"2026-12-01T00:00:00Z",$carExtra
                    "setup":{$setup},"revisions":[]}"""
            )
        }
    }

    private fun carFromBefore(root: File, family: String, settings: String?, setupExtra: String = ""): ProjectStore {
        writeLegacyCar(root, family, settings, setupExtra)
        return ProjectStore(root)
    }

    private fun settings(primary: String? = null, openLoop: String? = null, port: String? = null, direct: String? = null): String {
        val dual = listOfNotNull(
            port?.let { """"portInjectorFlowRateCcMin":$it""" },
            direct?.let { """"directInjectorFlowRateCcMin":$it""" },
        ).joinToString(",")
        return listOfNotNull(
            primary?.let { """"primaryFueling":{"fuelInjectorSize":$it}""" },
            openLoop?.let { """"openLoopFueling":{"fuelInjectorSize":$it}""" },
            dual.takeIf { it.isNotEmpty() }?.let { """"dualInjection":{$it}""" },
        ).joinToString(",", "{", "}")
    }

    private fun ProjectStore.old() = cars.value.single { it.id == "old" }

    @Test
    fun `a size typed on either page is the car's size, on both`(@TempDir dir: File) {
        for ((name, json) in listOf(
            "primary" to settings(primary = "630.0"),
            "openLoop" to settings(primary = "349.0", openLoop = "630.0"),
            "both" to settings(primary = "630.0", openLoop = "630.0"),
        )) {
            val car = carFromBefore(File(dir, name), "ME7", json).old()
            assertEquals(CarHardware(injectorCcMin = 630.0), car.setup.hardware, name)
            assertEquals(630.0, car.setup.settings!!.primaryFueling.fuelInjectorSize, name)
            assertEquals(630.0, car.setup.settings!!.openLoopFueling.fuelInjectorSize, name)
        }
    }

    @Test
    fun `two different sizes are both kept until the tuner picks one`(@TempDir dir: File) {
        val car = carFromBefore(dir, "ME7", settings(primary = "630.0", openLoop = "720.0")).old()

        assertNull(car.setup.hardware.injectorCcMin)
        assertEquals(LegacyInjectorConflict(630.0, 720.0), car.setup.hardware.legacyInjectorConflict)
        assertEquals(630.0, car.setup.settings!!.primaryFueling.fuelInjectorSize)
        assertEquals(720.0, car.setup.settings!!.openLoopFueling.fuelInjectorSize)
    }

    @Test
    fun `defaults written out by a save, and numbers no injector has, say nothing`(@TempDir dir: File) {
        val cases = mapOf(
            "defaults" to ("ME7" to settings(primary = "349.0", openLoop = "349.0", port = "145.0", direct = "1077.0")),
            "med17Defaults" to ("MED17" to settings(port = "145.0", direct = "1077.0")),
            "zero" to ("ME7" to settings(primary = "0.0", openLoop = "-5.0")),
            "empty" to ("MOTRONIC" to "{}"),
        )
        for ((name, case) in cases) {
            val car = carFromBefore(File(dir, name), case.first, case.second).old()
            assertEquals(CarHardware(), car.setup.hardware, name)
        }
        assertEquals(CarHardware(), carFromBefore(File(dir, "noSettings"), "ME7", null).old().setup.hardware)
    }

    @Test
    fun `MED9 takes only the primary size, having no Open Loop page`(@TempDir dir: File) {
        val car = carFromBefore(dir, "MED9", settings(primary = "780.0", openLoop = "630.0")).old()

        assertEquals(CarHardware(injectorCcMin = 780.0), car.setup.hardware)
    }

    @Test
    fun `MED17 takes its port and direct flows, each on its own`(@TempDir dir: File) {
        val port = carFromBefore(File(dir, "port"), "MED17", settings(primary = "900.0", port = "360.0", direct = "1077.0")).old()
        val direct = carFromBefore(File(dir, "direct"), "MED17", settings(port = "145.0", direct = "1400.0")).old()

        assertEquals(CarHardware(portCcMinAt3Bar = 360.0), port.setup.hardware)
        assertEquals(CarHardware(directCcMinAt100Bar = 1400.0), direct.setup.hardware)
    }

    @Test
    fun `reading rewrites nothing, and the next save keeps the hardware and everything else`(@TempDir dir: File) {
        for ((choice, expected) in listOf(""""feedForward":true""" to true, """"feedForward":false""" to false, """"feedForward":null""" to null, "" to null)) {
            val root = File(dir, "choice-$expected-${choice.length}")
            val extra = listOf(
                """"calibrationStrategy":"OEM"""",
                """"maps":{"krkte":{"title":"KRKTE","description":"d","unit":"u"}}""",
                choice,
            ).filter { it.isNotEmpty() }.joinToString(",")
            val file = writeLegacyCar(root, "ME7", settings(primary = "630.0"), extra, carExtra = """"vin":"WAUZZZ8D","hack5120":true,""")
            val before = file.readText()
            val store = ProjectStore(root)
            assertEquals(before, file.readText())

            store.updateCar("old") { it.copy(name = "Renamed") }
            val once = ProjectStore(root).old()
            val twice = ProjectStore(root).old()

            assertEquals(once, twice)
            assertEquals(CarHardware(injectorCcMin = 630.0), twice.setup.hardware)
            assertEquals(expected, twice.setup.feedForward)
            assertEquals("OEM", twice.setup.calibrationStrategy?.name)
            assertEquals("WAUZZZ8D", twice.vin)
            assertEquals("KRKTE", twice.setup.maps.getValue("krkte").title)
            assertEquals(true, twice.hack5120)
        }
    }

    @Test
    fun `a car that already has a hardware block is not read from its pages again`(@TempDir dir: File) {
        val car = carFromBefore(dir, "ME7", settings(primary = "630.0"), setupExtra = """"hardware":{}""").old()

        assertEquals(CarHardware(), car.setup.hardware)
    }

    @Test
    fun `a car file that cannot be read stays listed beside the migrated one`(@TempDir dir: File) {
        File(dir, "cars/broken").apply { mkdirs() }.resolve("car.json").writeText("[1,2")

        val store = carFromBefore(dir, "ME7", settings(primary = "630.0"))

        assertEquals(630.0, store.old().setup.hardware.injectorCcMin)
        assertEquals(listOf("broken"), store.unreadableCars.value.map { it.directoryName })
    }
}
