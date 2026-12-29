package ecu

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.boostrequest.Ds1Fuel
import domain.model.lambdatarget.LambdaTargetKey
import domain.model.med17.rows.FlapPosition
import domain.model.med17.rows.ValveLift
import domain.model.platform.CalibrationPlatform
import domain.model.platform.PlatformPair
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.CalibrationState
import ecu.registry.EcuModules
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Simulate reads the lambda target from the table the Lambda Target page shows. */
class Med17LambdaTargetLookupTest {

    @TempDir
    lateinit var dir: File

    private val rpm = arrayOf(2000.0, 4000.0, 6000.0)
    private val load = arrayOf(50.0, 100.0, 150.0)

    private fun table(name: String, lambda: Double, address: Int, unit: String = "-"): Pair<TableDefinition, Map3d> =
        TableDefinition(
            name, name,
            AxisDefinition("x", 0, 0, 3, 16, 1, 3, "", "X", "X", emptyList()),
            AxisDefinition("y", 0, 0, 3, 16, 3, 1, "", "X", "X", emptyList()),
            AxisDefinition("z", 0, address, 9, 16, 3, 3, unit, "X", "X", emptyList())
        ) to Map3d(load, rpm, Array(3) { Array(3) { lambda } })

    private fun simulated(tables: List<Pair<TableDefinition, Map3d>>, switch: String = "Gasoline 0", bin: File? = null) =
        EcuCalibrationSnapshot.fromMapList(tables, EcuPlatform.MED17, label = "lambda", binFile = bin, ds1MapSwitchLabel = switch)

    private fun cell(snapshot: EcuCalibrationSnapshot): Double? = snapshot.kflbts?.zAxis?.get(1)?.get(1)

    /** Twenty switch tables with a lambda of their own, each behind a flap-open table of the same slot. */
    private fun switched(): List<Pair<TableDefinition, Map3d>> = buildList {
        Ds1Fuel.entries.forEachIndexed { f, fuel ->
            for (sw in 0..9) {
                val address = 0x1000 + (f * 10 + sw) * 0x40
                add(table("KFLBTSLBKO ${fuel.label} $sw", 0.99, address + 0x800))
                add(table("KFLBTS ${fuel.label} $sw", 0.70 + f * 0.1 + sw * 0.005, address))
            }
        }
    }

    @Test
    fun `an unswitched definition is read from the base state, whatever is listed first`() {
        val snapshot = simulated(listOf(table("KFLBTSLBKO", 0.91, 0x1000), table("KFLBTS", 0.82, 0x2000)))
        assertEquals(0.82, assertNotNull(cell(snapshot)), 1e-9)
    }

    @Test
    fun `every DS1 fuel and switch is read from its own base table`() {
        val tables = switched()
        for ((f, fuel) in Ds1Fuel.entries.withIndex()) for (sw in 0..9) {
            val snapshot = simulated(tables, "${fuel.label} $sw")
            assertEquals(0.70 + f * 0.1 + sw * 0.005, assertNotNull(cell(snapshot)), 1e-9, "${fuel.label} $sw")
        }
    }

    @Test
    fun `a switch the page has no table for gives the simulator none`() {
        val tables = listOf(table("KFLBTS", 0.82, 0x1000), table("KFLBTS Gasoline 0", 0.80, 0x2000))
        assertNull(simulated(tables, "Gasoline 3").kflbts)
    }

    @Test
    fun `two tables of one switch at different addresses give the simulator none`() {
        val tables = listOf(table("KFLBTS Gasoline 0", 0.80, 0x1000), table("[KFLBTS] KFLBTS Gasoline 0", 0.81, 0x2000))
        assertNull(simulated(tables).kflbts)
    }

    @Test
    fun `a stock BIN under library switch definitions is read from the stock table`() {
        // Erased bytes where the switch tables would be: the BIN holds none, as the page judges it too.
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(0x8000) { 0xFF.toByte() }) }
        val tables = switched() + table("KFLBTS", 0.82, 0x7000)
        assertEquals(0.82, assertNotNull(cell(simulated(tables, bin = bin))), 1e-9)
    }

    @Test
    fun `an ME7 target kept only as AFR is not read as LAMFA`() {
        val afr = table("LAMFA", 12.5, 0x1000, unit = "AFR")
        assertNull(EcuCalibrationSnapshot.fromMapList(listOf(afr), EcuPlatform.ME7, label = "afr").lamfa)
    }

    @RequiresPrivateTestData
    @Test
    fun `the real definition gives Simulate and the page the same table for the stock BIN and every switch`() {
        val (_, definitions) = PrivateTestData.file("example/med17/404E/404E_normal.xdf").inputStream().use { XdfParser.parseToList(it) }
        fun check(bin: File, switch: String, switches: Boolean, key: LambdaTargetKey) {
            val tables = bin.inputStream().use { BinParser.parseToList(it, definitions) }
            val pair = if (switches) CalibrationPlatform.MED17_DS1 else CalibrationPlatform.STOCK
            val page = assertNotNull(EcuModules.forPlatform(EcuPlatform.MED17).workflow.lambdaTarget).resolve(
                CalibrationState(tables = tables, hasMed17Switches = switches, platformPair = PlatformPair(pair, pair)), false
            )
            val shown = assertNotNull(page.tables[key], "the page has no table for $key")
            val read = assertNotNull(simulated(tables, switch, bin).kflbts, "Simulate has no table for $key")
            assertEquals(shown.map.zAxis.map { it.toList() }, read.zAxis.map { it.toList() }, "$key")
            assertEquals(shown.map.xAxis.toList(), read.xAxis.toList(), "$key")
            assertEquals(shown.map.yAxis.toList(), read.yAxis.toList(), "$key")
        }
        check(
            PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"), "Gasoline 0", switches = false,
            key = LambdaTargetKey.Med17Stock(FlapPosition.CLOSED, ValveLift.FIRST)
        )
        val tuned = PrivateTestData.file("example/med17/404E/ots/ots-stage-2-980cc.bin")
        for (fuel in Ds1Fuel.entries) for (sw in 0..9) {
            check(tuned, "${fuel.label} $sw", switches = true, key = LambdaTargetKey.Med17Switch(fuel, sw))
        }
    }
}
