package di

import data.model.EcuPlatform
import data.project.CarContext
import data.project.CarDefinitions
import data.project.CarSetup
import ecu.api.CalibrationStrategy
import domain.model.range.RangeAxes
import domain.model.range.RangeWritePlanner
import domain.model.sharedaxis.AxisFamily
import domain.model.sharedaxis.AxisMapSource
import domain.port.BinWriteOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The families of a MED17 car on the app's own wiring: the stock definition in use, a DS1 definition in the library.
 * KFZW is at 0x200 and the DS1 table at 0x400, both 2 rows of 8 little-endian 16-bit cells on the load axis at
 * 0x100. In one BIN two slots follow KFZW, the second a copy of it.
 */
class AxisFamilyWiringTest {
    @TempDir
    lateinit var tmp: File

    private val oneToEight = listOf(10, 20, 30, 40, 50, 60, 70, 80)
    private val stretched = listOf(10, 20, 30, 40, 60, 80, 90, 100)
    private val ignition = listOf(0, 2, 4, 6, 8, 10, 12, 14)
    private val between = listOf(1, 3, 5, 7, 9, 11, 13, 15)
    private val ignitionAfter = listOf(0, 2, 4, 6, 10, 14, 16, 18)
    private val betweenAfter = listOf(1, 3, 5, 7, 11, 15, 17, 19)

    private val stockName = "KFZW"
    private val switchName = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1"

    private fun table(name: String, address: Int) = """
        <XDFTABLE uniqueid="0x${address.toString(16)}"><title>$name</title><description>$name</description>
        <XDFAXIS id="x" uniqueid="0x0"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x100" mmedelementsizebits="16" mmedcolcount="8"/><indexcount>8</indexcount><units>%</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
        <XDFAXIS id="y" uniqueid="0x0"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x120" mmedelementsizebits="16" mmedrowcount="2"/><indexcount>2</indexcount><units>rpm</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
        <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x${address.toString(16)}" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="8"/><units>Grad KW</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
        </XDFTABLE>
    """.trimIndent()

    private fun xdf(file: String, vararg tables: String) = File(tmp, file).apply {
        writeText("<XDFFORMAT version=\"1.60\">${tables.joinToString("")}</XDFFORMAT>")
    }

    private fun ByteArray.put(address: Int, values: List<Int>) = values.forEachIndexed { i, value ->
        this[address + 2 * i] = (value and 0xFF).toByte()
        this[address + 2 * i + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun ByteArray.values(address: Int, size: Int): List<Int> = List(size) { i ->
        (this[address + 2 * i + 1].toInt() shl 8) or (this[address + 2 * i].toInt() and 0xFF)
    }

    private fun bin(copies: Boolean) = ByteArray(0x1000) { ((it * 31 + 17) and 0x7F).toByte() }.apply {
        put(0x100, oneToEight)
        put(0x120, listOf(1000, 2000))
        put(0x200, ignition + ignition)
        put(0x400, between + between)
        if (copies) {
            put(0x220, between + between)
            put(0x240, ignition + ignition)
        }
    }

    private class Written(val family: AxisFamily, val before: ByteArray, val after: ByteArray)

    /** Stretches the load axis of an ignition row and writes it to the draft. */
    private fun stretch(strategy: CalibrationStrategy, copies: Boolean): Written {
        val bin = File(tmp, "stock.bin").apply { writeBytes(bin(copies)) }
        val stock = xdf("stock.xdf", table(stockName, 0x200))
        val ds1 = xdf("ds1.xdf", table(stockName, 0x200), table(switchName, 0x400))
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17, bin = bin, xdf = stock, openDraft = true,
                setup = CarSetup(calibrationStrategy = strategy),
            )
            fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = ds1.absolutePath))
            val state = fixture.awaitCalibrationState { state ->
                val kfzw = state.tableDefinitions.firstOrNull { it.tableName == stockName }
                kfzw != null && state.axisFamilies.on(kfzw.xAxis!!).let { it.maps.size + it.leftOut.size > 1 + if (copies) 2 else 0 }
            }
            val car = requireNotNull(fixture.openCar)
            val spec = requireNotNull(CarContext.forCar(car).module.workflow.range)
            val axis = RangeAxes.find(spec, state.tableDefinitions, state.tables, state.axisFamilies)
                .single { it.id == "ignition-load" }
            val plan = RangeWritePlanner.plan(
                listOf(axis),
                mapOf(axis.id to mapOf(axis.storages.single().key to stretched.map { it.toDouble() })),
                state,
                fixture.binWriter,
            )
            assertNull(plan.refusal)
            val draft = requireNotNull(opened.draft).binFile
            val before = draft.readBytes()
            assertIs<BinWriteOutcome.Success>(fixture.binWriter.writeBatchToDraft(plan.batch))
            val family = state.axisFamilies.on(state.tableDefinitions.single { it.tableName == stockName }.xAxis!!)
            return Written(family, before, draft.readBytes())
        }
    }

    private fun Written.addresses() = family.maps.map { it.definition.zAxis.address }.sorted()

    /** Every changed byte is in the axis or in one of [maps]. */
    private fun Written.assertOnlyChanged(vararg maps: Int) {
        val owned = listOf(0x100 until 0x110) + maps.map { it until it + 0x20 }
        assertEquals(emptyList(), before.indices.filter { at -> before[at] != after[at] && owned.none { at in it } }.take(5))
    }

    @Test
    fun `a car set to OEM moves the maps in use and names the DS1 tables as left out`() {
        val written = stretch(CalibrationStrategy.OEM, copies = false)

        assertEquals(listOf(0x200), written.addresses())
        assertEquals(1, written.family.mapCount)
        assertTrue(written.family.leftOut.single().reason.contains("OEM Bosch"), "${written.family.leftOut}")
        assertEquals(stretched, written.after.values(0x100, 8))
        assertEquals(ignitionAfter + ignitionAfter, written.after.values(0x200, 16))
        assertContentEquals(written.before.copyOfRange(0x400, 0x420), written.after.copyOfRange(0x400, 0x420))
        written.assertOnlyChanged(0x200)
    }

    @Test
    fun `the same car set to DS1 re-spaces the DS1 tables too`() {
        val written = stretch(CalibrationStrategy.DS1, copies = false)

        assertEquals(listOf(0x200, 0x400), written.addresses())
        assertEquals(betweenAfter + betweenAfter, written.after.values(0x400, 16))
        assertEquals(ignitionAfter + ignitionAfter, written.after.values(0x200, 16))
        written.assertOnlyChanged(0x200, 0x400)
    }

    /** Such a car cannot be written, but what goes with the axis is what it shows, as the agent counts it. */
    @Test
    fun `a car set to OEM with the DS1 definition in use counts only the maps it shows`() {
        val bin = File(tmp, "stock.bin").apply { writeBytes(bin(copies = false)) }
        val ds1 = xdf("ds1.xdf", table(stockName, 0x200), table(switchName, 0x400))
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            fixture.openCar(
                family = EcuPlatform.MED17, bin = bin, xdf = ds1, openDraft = true,
                setup = CarSetup(calibrationStrategy = CalibrationStrategy.OEM),
            )
            val state = fixture.awaitCalibrationState { state ->
                state.excludedDefinitions.isNotEmpty() && state.tableDefinitions.any { it.tableName == stockName }
            }

            val family = state.axisFamilies.on(state.tableDefinitions.single { it.tableName == stockName }.xAxis!!)

            assertEquals(listOf(0x200), family.maps.map { it.definition.zAxis.address })
        }
    }

    @Test
    fun `a car set to OEM leaves a found copy alone and names it`() {
        val written = stretch(CalibrationStrategy.OEM, copies = true)

        assertEquals(listOf(0x200), written.addresses())
        assertTrue(written.family.leftOut.count { it.id == null } == 2, "${written.family.leftOut}")
        assertContentEquals(written.before.copyOfRange(0x220, 0x260), written.after.copyOfRange(0x220, 0x260))
        written.assertOnlyChanged(0x200)
    }

    @Test
    fun `a car set to DS1 moves the found copies`() {
        val written = stretch(CalibrationStrategy.DS1, copies = true)

        assertEquals(listOf(0x200, 0x220, 0x240, 0x400), written.addresses())
        assertEquals(2, written.family.maps.count { it.source is AxisMapSource.FoundCopy })
        assertEquals(betweenAfter + betweenAfter, written.after.values(0x220, 16))
        assertEquals(ignitionAfter + ignitionAfter, written.after.values(0x240, 16))
        written.assertOnlyChanged(0x200, 0x220, 0x240, 0x400)
    }

    @Test
    fun `switching calibration strategy on an open car rebuilds axis families without re-reading the file`() {
        val binFile = File(tmp, "switch-ds1.bin").apply { writeBytes(bin(copies = false)) }
        val ds1 = xdf("switch-ds1.xdf", table(stockName, 0x200), table(switchName, 0x400))
        TestCarFixture.unconfined(File(tmp, "store-ds1-to-oem")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17, bin = binFile, xdf = ds1, openDraft = true,
                setup = CarSetup(calibrationStrategy = CalibrationStrategy.DS1),
            )
            val ds1State = fixture.awaitCalibrationState { state ->
                state.tableDefinitions.any { it.tableName == switchName }
            }
            val xAxis = ds1State.tableDefinitions.single { it.tableName == stockName }.xAxis!!
            assertEquals(
                listOf(0x200, 0x400),
                ds1State.axisFamilies.on(xAxis).maps.map { it.definition.zAxis.address }.sorted(),
            )

            fixture.controller.setCalibrationStrategy(opened.car.id, CalibrationStrategy.OEM)
            val oemState = fixture.awaitCalibrationState { state -> state.excludedDefinitions.isNotEmpty() }
            assertEquals(listOf(0x200), oemState.axisFamilies.on(xAxis).maps.map { it.definition.zAxis.address })
        }

        val copyBin = File(tmp, "switch-oem.bin").apply { writeBytes(bin(copies = true)) }
        val stock = xdf("switch-stock.xdf", table(stockName, 0x200))
        TestCarFixture.unconfined(File(tmp, "store-oem-to-ds1")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17, bin = copyBin, xdf = stock, openDraft = true,
                setup = CarSetup(calibrationStrategy = CalibrationStrategy.OEM),
            )
            fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = ds1.absolutePath))
            val oemState = fixture.awaitCalibrationState { state ->
                val kfzw = state.tableDefinitions.firstOrNull { it.tableName == stockName }
                kfzw != null && state.axisFamilies.on(kfzw.xAxis!!).leftOut.size == 3
            }
            val xAxis = oemState.tableDefinitions.single { it.tableName == stockName }.xAxis!!
            assertEquals(listOf(0x200), oemState.axisFamilies.on(xAxis).maps.map { it.definition.zAxis.address })

            fixture.controller.setCalibrationStrategy(opened.car.id, CalibrationStrategy.DS1)
            val switched = fixture.calibration.state.value
            assertEquals(
                listOf(0x200, 0x220, 0x240, 0x400),
                switched.axisFamilies.on(xAxis).maps.map { it.definition.zAxis.address }.sorted(),
            )

            val car = requireNotNull(fixture.openCar)
            val spec = requireNotNull(CarContext.forCar(car).module.workflow.range)
            val axis = RangeAxes.find(spec, switched.tableDefinitions, switched.tables, switched.axisFamilies)
                .single { it.id == "ignition-load" }
            val plan = RangeWritePlanner.plan(
                listOf(axis),
                mapOf(axis.id to mapOf(axis.storages.single().key to stretched.map { it.toDouble() })),
                switched,
                fixture.binWriter,
            )
            assertNull(plan.refusal)
            assertIs<BinWriteOutcome.Success>(fixture.binWriter.writeBatchToDraft(plan.batch))
            val after = requireNotNull(opened.draft).binFile.readBytes()
            assertEquals(ignitionAfter + ignitionAfter, after.values(0x200, 16))
            assertEquals(betweenAfter + betweenAfter, after.values(0x220, 16))
            assertEquals(ignitionAfter + ignitionAfter, after.values(0x240, 16))
            assertEquals(betweenAfter + betweenAfter, after.values(0x400, 16))
        }
    }
}
