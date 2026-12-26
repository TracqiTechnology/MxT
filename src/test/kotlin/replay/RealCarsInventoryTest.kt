package replay

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.kp.KpHintParser
import data.parser.xdf.XdfParser
import domain.model.simulator.plant.EcuCalibrationSnapshot
import org.junit.jupiter.api.Tag
import support.RequiresPrivateTestData
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every BIN and every definition in the repository, the private test data and (with `-PtuneCars=corpus` or `all`) the
 * private corpus is driven by a tuning session, or is named in [RealCars.leftOut] with the reason it cannot be. A new
 * file, or a car dropped from the list, fails here. Files are compared by content: some are kept in two places.
 */
@Tag("real-tune")
@RequiresPrivateTestData
class RealCarsInventoryTest {

    @Test
    fun `every BIN and definition is tuned, or says why not`() {
        val withCorpus = System.getProperty("mxt.tune.cars", "bundled") != "bundled"
        val root = ReplayTestBase.PROJECT_ROOT
        val internal = System.getProperty("mxt.internal.fixtures")?.let(::File)
        val places = listOf("example", "binaries", "src/test/resources").map { File(root, it) } +
            listOfNotNull(internal?.let { if (withCorpus) it else File(it, "mxt-fixtures/med17-test-data") })
        val driven = (BinSweepPairs.all + if (withCorpus) RealCars.corpus else emptyList()).flatMap { listOf(it.bin, it.xdf) }.map(::hash).toSet()

        val files = places.flatMap { place ->
            place.walkTopDown().onEnter { it.name !in setOf(".git", "build", ".gradle") }
                .filter { it.isFile && it.extension.lowercase() in setOf("bin", "ori", "xdf", "kp") }
        }
        assertTrue(files.size >= 30, "only ${files.size} BINs and definitions found under $places")
        val forgotten = files.filter { it.name !in RealCars.leftOut && hash(it) !in driven }
        assertEquals(emptyList(), forgotten.map { it.path }, "no tuning session loads these")
    }

    /**
     * Where each car's target load can come from: its LDRXN curve and, on MED17, the torque limit (read through
     * KFLMIRL) and the intake temperature limit. The app's reading of every car is held against a second reader of the
     * same definition, so a car that has a limit and loses it fails here. Prints counts per family and nothing else.
     */
    @Test
    fun `each car's target load maps are read as its definition lists them`() {
        val cars = BinSweepPairs.all + if (System.getProperty("mxt.tune.cars", "bundled") != "bundled") RealCars.corpus else emptyList()
        assertTrue(cars.isNotEmpty())
        val problems = mutableListOf<String>()
        val counts = sortedMapOf<String, IntArray>()
        for (car in cars) {
            val family = EcuPlatform.valueOf(car.platform.uppercase())
            val bin = car.bin.readBytes()
            val xdfDefs = if (car.isKp) emptyList() else car.xdf.inputStream().use { XdfParser.parseToList(it).second }
            val kpDefs = if (car.isKp) KpHintParser.parseFileFull(car.xdf).second else emptyList()
            val definitions = BinParser.mergeDefinitions(xdfDefs, emptyList(), kpDefs, emptyList())
            val app = EcuCalibrationSnapshot.fromMapList(BinParser.parseToList(bin.inputStream(), definitions), family, car.label)
            val listed = RealCars.referenceXdf(car).tables
            // The Bosch symbol opens a table's title, or its description where the title is prose.
            fun named(table: RawXdf.Table, symbol: Regex) = symbol.containsMatchIn(table.name) || symbol.containsMatchIn(table.description.trim())
            fun has(symbol: Regex) = listed.any { named(it, symbol) }

            val curves = listed.filter { named(it, LDRXN) }
            val med17 = family == EcuPlatform.MED17
            val torque = med17 && has(Regex("^(KLMDMXNMOT|KFMDRLMXNMOT)\\b")) && has(Regex("^KF(L)?MIRL\\b"))
            val temperature = med17 && has(Regex("^KFRLXTSRN\\b"))
            val appTorque = med17 && app.kfmirl != null && (app.klmdmxnmot != null || app.kfmdrlmxnmot != null)
            // A KP is compared with an XDF of the same layout, and may hold fewer maps than it: then only its own names count.
            val holdsCurve = if (car.isKp) kpDefs.any { LDRXN.containsMatchIn(it.name) || LDRXN.containsMatchIn(it.description) } else curves.isNotEmpty()
            if ((app.ldrxn != null) != holdsCurve) problems += "$car: LDRXN is ${if (!holdsCurve) "not " else ""}listed, the app ${if (app.ldrxn == null) "reads none" else "reads one"}"
            app.ldrxn?.let { read ->
                val values = read.zAxis.flatten().sorted()
                val matches = curves.any { curve ->
                    val want = curve.z.values(bin).flatten().sorted()
                    want.size == values.size && want.indices.all { abs(want[it] - values[it]) <= 1e-3 }
                }
                if (curves.isNotEmpty() && !matches) problems += "$car: the app's LDRXN holds other values than any listed curve"
            }
            if (appTorque != torque) problems += "$car: torque limit listed=$torque, read=$appTorque"
            if ((med17 && app.kfrlxtsrn != null) != temperature) problems += "$car: temperature limit listed=$temperature, read=${app.kfrlxtsrn != null}"

            val row = counts.getOrPut(car.platform) { IntArray(6) }
            row[0]++
            if (app.ldrxn != null) row[1]++
            if (appTorque) row[2]++
            if (med17 && app.kfrlxtsrn != null) row[3]++
            if (appTorque && app.kfrlxtsrn != null) row[4]++
            if (app.ldrxn == null && !appTorque && !(med17 && app.kfrlxtsrn != null)) row[5]++
        }
        counts.forEach { (family, n) ->
            println("TARGET INVENTORY $family: cars=${n[0]} LDRXN=${n[1]} torqueLimit=${n[2]} temperatureLimit=${n[3]} bothNative=${n[4]} none=${n[5]}")
        }
        assertEquals(emptyList(), problems, "target load maps")
    }

    private fun hash(file: File): String = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private companion object {
        val LDRXN = Regex("^\\[?LDRXN(_|\\b)(?!.*PSI)|\\(LD(RX|XR)N\\)")
    }
}
