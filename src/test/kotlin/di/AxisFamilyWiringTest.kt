package di

import data.model.EcuPlatform
import data.project.CarContext
import data.project.CarDefinitions
import data.project.CarSetup
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import ecu.api.CalibrationStrategy
import domain.model.range.RangeAxes
import domain.model.range.planSharedAxisRows
import domain.model.sharedaxis.AxisFamilies
import domain.model.sharedaxis.AxisFamily
import domain.model.sharedaxis.AxisMapSource
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.session.FlowLog
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import domain.model.axisrescaler.RescalerAxis
import domain.model.axisrescaler.RescalerWrite
import domain.port.CalibrationState
import ui.screens.axisrescaler.AxisRescalerViewModel
import ui.screens.torquetiming.TorqueTimingPill
import ui.screens.torquetiming.TorqueTimingViewModel

/**
 * The families of a MED17 car on the app's own wiring: the stock definition in use, a DS1 definition in the library.
 * KFZW is at 0x200 and the DS1 tables from 0x400 on, all 2 rows of 8 little-endian 16-bit cells on the load axis at
 * 0x100. In some BINs two slots follow KFZW, the second a copy of it.
 *
 * One DS1 table is too few to tell a BIN's platform, so the car's stored setting decides. Ten are enough: a BIN is
 * DS1 where they hold maps, and stock where they are erased.
 */
class AxisFamilyWiringTest {
    @TempDir
    lateinit var tmp: File

    private val oneToEight = listOf(10, 20, 30, 40, 50, 60, 70, 80)
    private val stretched = listOf(10, 20, 30, 40, 60, 80, 90, 100)
    private val ignition = listOf(0, 2, 4, 6, 8, 10, 12, 14)
    private val between = listOf(1, 3, 5, 7, 9, 11, 13, 15)
    private val ignitionAfter = listOf(0, 2, 4, 6, 10, 14, 16, 18)
    private val heldPastTop = listOf(0, 2, 4, 6, 10, 14, 14, 14)
    private val betweenAfter = listOf(1, 3, 5, 7, 11, 15, 17, 19)

    private val stockName = "KFZW"
    private val nativeName = "KFZWOP"
    private val switchTables = List(10) { 0x400 + 0x20 * it }

    private fun switchName(index: Int) = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline $index"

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

    /** The first [tables] of [switchTables] hold maps where the BIN is [ds1], and are erased where it is not. */
    private fun bin(copies: Boolean, tables: Int = 1, ds1: Boolean = true) = ByteArray(0x1000) { ((it * 31 + 17) and 0x7F).toByte() }.apply {
        put(0x100, oneToEight)
        put(0x120, listOf(1000, 2000))
        put(0x200, ignition + ignition)
        switchTables.take(tables).forEach { if (ds1) put(it, between + between) else fill(0xFF.toByte(), it, it + 0x20) }
        put(0x700, between + between)
        if (copies) {
            put(0x220, between + between)
            put(0x240, ignition + ignition)
        }
    }

    private class Written(val family: AxisFamily, val before: ByteArray, val after: ByteArray)

    /** The DS1 definition: KFZW and the first [tables] of [switchTables], and a stock map of its own with all of them. */
    private fun ds1Definition(tables: Int) = xdf(
        "ds1.xdf", table(stockName, 0x200),
        *Array(tables) { table(switchName(it), switchTables[it]) },
        if (tables == switchTables.size) table(nativeName, 0x700) else "",
    )

    /** A BIN no definition of the car can tell the platform of: [strategy], the car's stored setting, decides. */
    private fun stretch(strategy: CalibrationStrategy, copies: Boolean, ds1InUse: Boolean = false): Written = stretch(
        bin(copies), ds1Definition(1), CarSetup(calibrationStrategy = strategy), maps = if (copies) 4 else 2,
        ds1InUse = ds1InUse,
    )

    /** A BIN whose DS1 tables tell its platform, on a car whose stored setting is the other one. */
    private fun stretch(ds1: Boolean, write: (TestCarFixture, CalibrationState) -> Unit = ::writeSharedLoadAxis): Written = stretch(
        bin(copies = true, switchTables.size, ds1), ds1Definition(switchTables.size),
        CarSetup(calibrationStrategy = if (ds1) CalibrationStrategy.OEM else CalibrationStrategy.DS1), maps = 14,
        write = write,
    )

    /** Stretches the load axis of an ignition row and writes it to the draft, once [maps] of its family are known. */
    private fun stretch(
        bytes: ByteArray, ds1: File, setup: CarSetup, maps: Int, first: File? = null, ds1InUse: Boolean = false,
        write: (TestCarFixture, CalibrationState) -> Unit = ::writeSharedLoadAxis,
    ): Written {
        val bin = File(tmp, "stock.bin").apply { writeBytes(bytes) }
        val stock = xdf("stock.xdf", table(stockName, 0x200))
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17, bin = bin, xdf = if (ds1InUse) ds1 else stock, openDraft = true,
                setup = setup,
            )
            listOfNotNull(first, ds1.takeUnless { ds1InUse }).forEach {
                fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = it.absolutePath))
            }
            val state = fixture.awaitCalibrationState { state ->
                val kfzw = state.tableDefinitions.firstOrNull { it.tableName == stockName }
                kfzw != null && state.axisFamilies.on(kfzw.xAxis!!).let { it.maps.size + it.leftOut.size + it.leftAsIs.size >= maps }
            }
            val draft = requireNotNull(opened.draft).binFile
            val before = draft.readBytes()
            write(fixture, state)
            val family = state.axisFamilies.on(state.tableDefinitions.single { it.tableName == stockName }.xAxis!!)
            return Written(family, before, draft.readBytes())
        }
    }

    private fun writeSharedLoadAxis(fixture: TestCarFixture, state: CalibrationState) {
        val car = requireNotNull(fixture.openCar)
        val spec = requireNotNull(CarContext.forCar(car).module.workflow.range)
        val axis = RangeAxes.find(spec, state.tableDefinitions, state.tables, state.axisFamilies)
            .single { it.id == "ignition-load" }
        val plan = planSharedAxisRows(
            listOf(axis),
            mapOf(axis.id to mapOf(axis.storages.single().key to stretched.map { it.toDouble() })),
            state,
            fixture.binWriter,
        )
        fixture.binWriter.checkBatch(requireNotNull(state.binFile), plan.buildBatch())
        assertIs<BinWriteOutcome.Success>(fixture.binWriter.writeBatchToDraft(plan.buildBatch()))
    }

    /** The same load axis put on KFZW by the Axis Rescaler and written from there; [notes] takes what its band says. */
    private fun rescalerWrite(notes: MutableList<String>): (TestCarFixture, CalibrationState) -> Unit = { fixture, state ->
        val context = CarContext.forCar(requireNotNull(fixture.openCar))
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, context, keyPrefix = "test-rescaler")
        val viewModel = AxisRescalerViewModel(session)
        try {
            viewModel.pick(state.tables.single { it.first.tableName == stockName }.first)
            viewModel.edit { rescaler -> rescaler.withNewAxis(RescalerAxis.X, stretched.map { it.toDouble() }) }
            val ready = runBlocking {
                withTimeout(30_000) { viewModel.uiState.first { it.currentWrite is RescalerWrite.Ready } }
            }
            notes += (ready.currentWrite as RescalerWrite.Ready).notes
            viewModel.write(fixture.binWriter.resolveWriteTarget())
            val done = runBlocking { withTimeout(30_000) { viewModel.uiState.first { it.outcome != null } } }
            assertEquals(BinWriteOutcome.Success, done.outcome)
        } finally {
            viewModel.close()
            scope.close()
        }
    }

    @Test
    fun `removing Torque and Timing must not make Motronic KFMDOPT writable in Axis Rescaler`() {
        val definitionFile = xdf("motronic.xdf", table("KFMDOPT", 0x200), table("KFZWOPT", 0x700))
        val stock = File(tmp, "motronic.bin").apply { writeBytes(bin(copies = false)) }
        TestCarFixture.unconfined(File(tmp, "motronic-store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.MOTRONIC, bin = stock, xdf = definitionFile, openDraft = true)
            val calibration = fixture.awaitCalibrationState { it.tables.size == 2 }
            fixture.selectMap(CalibrationMapSlot.KFZWOP, calibration.tables.single { it.first.tableName == "KFZWOPT" }.first)
            val (scope, session) = MxTKoin.openCarScope(
                fixture.koin, CarContext.forCar(requireNotNull(fixture.openCar)), keyPrefix = "test-motronic",
            )
            val draft = requireNotNull(opened.draft).binFile
            val before = draft.readBytes()
            try {
                for (name in listOf("KFMDOPT", "KFZWOPT")) {
                    AxisRescalerViewModel(session).use { model ->
                        model.pick(calibration.tables.single { (def, _) -> def.tableName == name }.first)
                        model.edit { it.withNewAxis(RescalerAxis.X, stretched.map(Int::toDouble)) }
                        val settled = runBlocking {
                            withTimeout(30_000) { model.uiState.first { it.currentWrite != null } }
                        }
                        model.write(fixture.binWriter.resolveWriteTarget())
                        if (settled.currentWrite is RescalerWrite.Ready) {
                            val outcome = runBlocking {
                                withTimeout(30_000) { model.uiState.first { it.outcome != null } }.outcome
                            }
                            val changed = before.zip(draft.readBytes()).count { (a, b) -> a != b }
                            error("Axis Rescaler offered $name: $outcome, $changed changed bytes")
                        }
                        assertEquals(RescalerWrite.Refused("MxT does not write $name on Motronic"), settled.currentWrite)
                    }
                }
                assertContentEquals(before, draft.readBytes())
            } finally {
                scope.close()
            }
        }
    }

    @Test
    fun `Motronic Axis Rescaler still writes KFZW and re-spaces KFMDOPT on its shared axis`() {
        val definitionFile = xdf("motronic-shared.xdf", table("KFZW", 0x200), table("KFMDOPT", 0x700))
        val stock = File(tmp, "motronic.bin").apply { writeBytes(bin(copies = false)) }
        TestCarFixture.unconfined(File(tmp, "motronic-store")).use { fixture ->
            val opened = fixture.openCar(EcuPlatform.MOTRONIC, stock, definitionFile, openDraft = true)
            val calibration = fixture.awaitCalibrationState { it.tables.size == 2 }
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(opened.car), keyPrefix = "test-motronic-shared")
            val draft = requireNotNull(opened.draft).binFile
            val before = draft.readBytes()
            try {
                AxisRescalerViewModel(session).use { model ->
                    model.pick(calibration.tables.single { (def, _) -> def.tableName == "KFZW" }.first)
                    model.edit { it.withNewAxis(RescalerAxis.X, stretched.map(Int::toDouble)) }
                    val ready = runBlocking {
                        withTimeout(30_000) { model.uiState.first { it.currentWrite != null && it.currentWrite != RescalerWrite.Nothing } }
                    }
                    assertIs<RescalerWrite.Ready>(ready.currentWrite)
                    model.write(fixture.binWriter.resolveWriteTarget())
                    val done = runBlocking { withTimeout(30_000) { model.uiState.first { it.outcome != null } } }
                    assertEquals(BinWriteOutcome.Success, done.outcome)
                }
                val after = draft.readBytes()
                assertEquals(stretched, after.values(0x100, 8))
                assertEquals(heldPastTop + heldPastTop, after.values(0x200, 16))
                val followerHoldingAtTop = listOf(1, 3, 5, 7, 11, 15, 15, 15)
                assertEquals(followerHoldingAtTop + followerHoldingAtTop, after.values(0x700, 16))
                val allowed = (0x100 until 0x110) + (0x200 until 0x220) + (0x700 until 0x720)
                assertTrue(before.indices.all { it in allowed || before[it] == after[it] })
            } finally {
                scope.close()
            }
        }
    }

    @Test
    fun `ME7 Axis Rescaler still hands KFMIOP off to Torque and Timing`() {
        val definitionFile = xdf("me7.xdf", table("KFMIOP", 0x200))
        val stock = File(tmp, "me7.bin").apply { writeBytes(bin(copies = false)) }
        TestCarFixture.unconfined(File(tmp, "me7-store")).use { fixture ->
            val opened = fixture.openCar(EcuPlatform.ME7, stock, definitionFile, openDraft = true)
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(opened.car), keyPrefix = "test-me7")
            try {
                AxisRescalerViewModel(session).use { model ->
                    model.pick(fixture.tables.single().first)
                    model.edit { it.withNewAxis(RescalerAxis.X, stretched.map(Int::toDouble)) }
                    val result = runBlocking {
                        withTimeout(30_000) { model.uiState.first { it.currentWrite != null } }
                    }
                    assertEquals(RescalerWrite.OpenTorqueTiming, result.currentWrite)
                }
            } finally {
                scope.close()
            }
        }
    }

    private fun Written.addresses() = family.maps.map { it.definition.zAxis.address }.sorted()

    /** Every changed byte is in the axis or in one of [maps]. */
    private fun Written.assertOnlyChanged(vararg maps: Int) {
        val owned = listOf(0x100 until 0x110) + maps.map { it until it + 0x20 }
        assertEquals(emptyList(), before.indices.filter { at -> before[at] != after[at] && owned.none { at in it } }.take(5))
    }

    @Test
    fun `a car stored as OEM moves the maps in use and names the DS1 tables as left out`() {
        val written = stretch(CalibrationStrategy.OEM, copies = false)

        assertEquals(listOf(0x200), written.addresses())
        assertEquals(1, written.family.mapCount)
        assertTrue(written.family.leftOut.single().reason.contains("stock binary"), "${written.family.leftOut}")
        assertEquals(stretched, written.after.values(0x100, 8))
        assertEquals(ignitionAfter + ignitionAfter, written.after.values(0x200, 16))
        assertContentEquals(written.before.copyOfRange(0x400, 0x420), written.after.copyOfRange(0x400, 0x420))
        written.assertOnlyChanged(0x200)
    }

    @Test
    fun `a car stored as DS1 with the DS1 definition in use re-spaces the DS1 tables too`() {
        val written = stretch(CalibrationStrategy.DS1, copies = false, ds1InUse = true)

        assertEquals(listOf(0x200, 0x400), written.addresses())
        assertEquals(betweenAfter + betweenAfter, written.after.values(0x400, 16))
        assertEquals(ignitionAfter + ignitionAfter, written.after.values(0x200, 16))
        written.assertOnlyChanged(0x200, 0x400)
    }

    @Test
    fun `a new axis family takes the library ignition map and preserves its floor`() {
        val familyAddress = switchTables.first()
        val stock = File(tmp, "range-stock.bin").apply {
            writeBytes(bin(copies = false).apply {
                val degrees = listOf(0, -2, -4, -6, -8, -10, -20, -24)
                put(familyAddress, degrees + degrees) // half a degree per count; last two are -10° and -12°
            })
        }
        val native = xdf("range-stock.xdf", table(stockName, 0x200))
        val signedIgnition = table("Library ignition", familyAddress)
            .replace("<XDFAXIS id=\"z\"><EMBEDDEDDATA mmedtypeflags=\"0x02\"",
                "<XDFAXIS id=\"z\"><EMBEDDEDDATA mmedtypeflags=\"0x03\"")
            .replace("<units>Grad KW</units><MATH equation=\"X\">",
                "<units>Grad KW</units><MATH equation=\"0.5 * X\">")
        val library = xdf("range-library.xdf", table(stockName, 0x200), signedIgnition)

        TestCarFixture.unconfined(File(tmp, "range-store")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17, bin = stock, xdf = native, openDraft = true,
                setup = CarSetup(calibrationStrategy = CalibrationStrategy.OEM),
            )
            val draftBin = requireNotNull(opened.draft).binFile
            val before = draftBin.readBytes()
            val active = fixture.awaitCalibrationState { it.tables.any { (def, _) -> def.tableName == stockName } }
            val spec = requireNotNull(CarContext.forCar(requireNotNull(fixture.openCar)).module.workflow.range)
            fun plan(state: CalibrationState) = run {
                val axis = RangeAxes.find(spec, state.definitionsInBin, state.tables, state.axisFamilies)
                    .single { it.id == "ignition-load" }
                val storage = axis.storages.single()
                val values = listOf(10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 80.0, 100.0)
                planSharedAxisRows(listOf(axis), mapOf(axis.id to mapOf(storage.key to values)), state, fixture.binWriter)
            }
            assertTrue(plan(active).buildBatch().none { it.first.zAxis.address == familyAddress })

            fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = library.absolutePath))
            val snapshot = fixture.awaitCalibrationState { state ->
                state.tables.firstOrNull { it.first.tableName == stockName }?.first?.xAxis?.let { axis ->
                    state.axisFamilies.on(axis).maps.any { it.definition.zAxis.address == familyAddress }
                } == true
            }
            val batch = plan(snapshot).buildBatch()
            fixture.binWriter.checkBatch(draftBin, batch)
            val proposed = assertNotNull(batch.firstOrNull { it.first.zAxis.address == familyAddress }?.second)
            assertEquals(100.0, proposed.xAxis.last())
            // Continuing -10° at 70% and -12° at 80% gives -16° at 100%; ignition stops at -13.5°.
            assertEquals(-13.5, proposed.zAxis.first().last())
            assertContentEquals(before, draftBin.readBytes())
        }
    }

    /** The DS1 tables come from the car's DS1 definition, whether the pages show them or not, and count once. */
    @Test
    fun `a DS1 BIN with the stock definition in use moves the DS1 tables, each once`() {
        val written = stretch(ds1 = true) { fixture, state ->
            assertEquals("stock.xdf", state.xdfSource?.name)
            assertTrue(state.xdfDefinitions.none { it.zAxis.address in switchTables }, "the active XDF omits the DS1 tables")
            val anchor = state.tables.single { it.first.tableName == stockName }.first
            fixture.calibration.selectMap(CalibrationMapSlot.KFZW, anchor)
            val context = CarContext.forCar(requireNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context, keyPrefix = "test-torque-page")
            try {
                val page = scope.get<TorqueTimingViewModel> { parametersOf(context) }
                page.selectPill(TorqueTimingPill.KFZW)
                page.updateActiveLoadAxis(arrayOf(stretched.map(Int::toDouble).toTypedArray()))
                assertEquals(true, page.uiState.value.med17?.ignition)
                assertEquals(14, page.uiState.value.med17?.axes?.rows?.ignitionCount)
                page.requestWrite()
                val batch = assertNotNull(page.uiState.value.pendingWrite).plan.buildBatch()
                assertEquals(14, batch.size)
                assertEquals(14, batch.map { it.first.zAxis.address }.distinct().size)
                assertEquals(BinWriteOutcome.Success, page.confirmWrite())
            } finally {
                scope.close()
            }
        }

        assertEquals((listOf(0x200, 0x220, 0x240, 0x700) + switchTables).sorted(), written.addresses())
        assertEquals(14, written.family.mapCount)
        assertEquals(emptyList(), written.family.leftOut)
        val listedBy = written.family.maps.associate { map ->
            map.definition.zAxis.address to (map.source as? AxisMapSource.Definition)?.id
        }
        assertEquals(null, listedBy.getValue(0x200))
        assertEquals(1, (switchTables + 0x700).map { assertNotNull(listedBy.getValue(it), "$listedBy") }.distinct().size)
        for (table in switchTables) assertEquals(betweenAfter + betweenAfter, written.after.values(table, 16))
        assertEquals(betweenAfter + betweenAfter, written.after.values(0x700, 16))
        assertEquals(ignitionAfter + ignitionAfter, written.after.values(0x200, 16))
        assertEquals(ignitionAfter + ignitionAfter, written.after.values(0x240, 16))
        written.assertOnlyChanged(0x200, 0x220, 0x240, 0x700, *switchTables.toIntArray())
    }

    /** Its tables lie elsewhere, on the same axis: one over the slots of KFZW's copies, ten where the BIN is erased. */
    @Test
    fun `a DS1 definition for another DS1 file adds none of its tables and hides no copies`() {
        val elsewhere = List(10) { 0x800 + 0x20 * it }
        val bytes = bin(copies = true, switchTables.size).apply { elsewhere.forEach { fill(0xFF.toByte(), it, it + 0x20) } }
        val other = xdf(
            "other-ds1.xdf", table(stockName, 0x200), table(switchName(0), 0x220),
            *Array(elsewhere.size) { table(switchName(it), elsewhere[it]) },
        )
        val written = stretch(bytes, ds1Definition(switchTables.size), CarSetup(), maps = 15, first = other)

        assertEquals((listOf(0x200, 0x220, 0x240, 0x700) + switchTables).sorted(), written.addresses())
        assertEquals(2, written.family.maps.count { it.source is AxisMapSource.FoundCopy })
        assertEquals("its DS1 tables do not read as DS1 in this BIN", written.family.leftOut.single().reason)
        assertEquals(betweenAfter + betweenAfter, written.after.values(0x220, 16))
        assertEquals(ignitionAfter + ignitionAfter, written.after.values(0x240, 16))
        written.assertOnlyChanged(0x200, 0x220, 0x240, 0x700, *switchTables.toIntArray())
    }

    @Test
    fun `a stock BIN moves every stock map on the axis and leaves the DS1 tables alone`() {
        val written = stretch(ds1 = false)

        assertEquals(listOf(0x200, 0x220, 0x240, 0x700), written.addresses())
        assertEquals(switchTables.size, written.family.leftOut.count { "stock binary" in it.reason }, "${written.family.leftOut}")
        assertEquals(betweenAfter + betweenAfter, written.after.values(0x220, 16))
        assertEquals(ignitionAfter + ignitionAfter, written.after.values(0x240, 16))
        assertEquals(betweenAfter + betweenAfter, written.after.values(0x700, 16))
        written.assertOnlyChanged(0x200, 0x220, 0x240, 0x700)
    }

    /** Four tables are too few to tell a DS1 file from one the definition does not fit, though all read as maps. */
    @Test
    fun `tables the BIN cannot judge are left as they are and counted`() {
        val bytes = bin(copies = false, tables = 4)

        val written = stretch(bytes, ds1Definition(4), CarSetup(calibrationStrategy = CalibrationStrategy.DS1), maps = 2)

        assertEquals(listOf(0x200), written.addresses())
        assertEquals(listOf("ds1.xdf: 4 tables left as they are"), written.family.leftAsIs.map { it.line })
        for (table in switchTables.take(4)) {
            assertContentEquals(bytes.copyOfRange(table, table + 0x20), written.after.copyOfRange(table, table + 0x20))
        }
        written.assertOnlyChanged(0x200)
    }

    @Test
    fun `tables of a definition that does not fit the BIN are not counted`() {
        val bytes = bin(copies = false, tables = 4, ds1 = false)

        val written = stretch(bytes, ds1Definition(4), CarSetup(calibrationStrategy = CalibrationStrategy.DS1), maps = 2)

        assertEquals(emptyList(), written.family.leftAsIs)
        assertEquals("its DS1 tables do not read as DS1 in this BIN", written.family.leftOut.single().reason)
        written.assertOnlyChanged(0x200)
    }

    /** The Axis Rescaler's KFZW write names the tables it leaves and still writes. */
    @Test
    fun `the Rescaler names the tables the BIN cannot judge and writes KFZW`() {
        val bytes = bin(copies = false, tables = 4)
        val notes = mutableListOf<String>()

        val written = stretch(
            bytes, ds1Definition(4), CarSetup(calibrationStrategy = CalibrationStrategy.DS1), maps = 2,
            write = rescalerWrite(notes),
        )

        assertEquals(listOf("ds1.xdf: 4 tables left as they are"), notes)
        assertEquals(stretched, written.after.values(0x100, 8))
        // The map written from the Rescaler holds its last value past the old top.
        assertEquals(heldPastTop + heldPastTop, written.after.values(0x200, 16))
        written.assertOnlyChanged(0x200)
    }

    @Test
    fun `the Rescaler names no tables where the definition does not fit the BIN`() {
        val bytes = bin(copies = false, tables = 4, ds1 = false)
        val notes = mutableListOf<String>()

        val written = stretch(
            bytes, ds1Definition(4), CarSetup(calibrationStrategy = CalibrationStrategy.DS1), maps = 2,
            write = rescalerWrite(notes),
        )

        assertEquals(emptyList(), notes)
        assertEquals(heldPastTop + heldPastTop, written.after.values(0x200, 16))
        written.assertOnlyChanged(0x200)
    }

    private fun assertRefused(fixture: TestCarFixture, vararg writes: Pair<TableDefinition, Map3d>) {
        val refused = assertIs<BinWriteOutcome.Error>(fixture.binWriter.writeBatchToDraft(writes.toList()))
        assertTrue("active definitions" in refused.message, refused.message)
    }

    /** 0x220 is on the axis too, but no definition lists it and it is no copy: no family has it. */
    @Test
    fun `a stock BIN takes an unlisted map only with a listed map whose axis family has it`() {
        val bin = File(tmp, "stock.bin").apply { writeBytes(bin(copies = false, switchTables.size, ds1 = false)) }
        val stock = xdf("stock.xdf", table(stockName, 0x200))
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.MED17, bin = bin, xdf = stock, openDraft = true)
            fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = ds1Definition(switchTables.size).absolutePath))
            val state = fixture.awaitCalibrationState { state ->
                state.tableDefinitions.firstOrNull { it.tableName == stockName }
                    ?.let { state.axisFamilies.on(it.xAxis!!).mapCount == 2 } == true
            }
            val outside = state.axisFamilies.on(state.tableDefinitions.single().xAxis!!).maps
                .single { it.definition.tableName == nativeName }
            val draft = requireNotNull(opened.draft).binFile

            val (listed, values) = state.tables.single { it.first.tableName == stockName }
            val stranger = outside.definition.copy(
                tableName = "KFZW2", zAxis = outside.definition.zAxis.copy(address = 0x220),
            )

            assertRefused(fixture, outside.definition to outside.map)
            assertRefused(fixture, stranger to outside.map)
            assertRefused(fixture, listed to values, stranger to outside.map)

            assertContentEquals(bin.readBytes(), draft.readBytes())
        }
    }

    /** What goes with the axis is what the car shows, as the agent counts it. */
    @Test
    fun `a car stored as OEM with the DS1 definition in use counts only the maps it shows`() {
        val bin = File(tmp, "stock.bin").apply { writeBytes(bin(copies = false)) }
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            fixture.openCar(
                family = EcuPlatform.MED17, bin = bin, xdf = ds1Definition(1), openDraft = true,
                setup = CarSetup(calibrationStrategy = CalibrationStrategy.OEM),
            )
            val state = fixture.awaitCalibrationState { state ->
                state.hiddenDs1Tables && state.tableDefinitions.any { it.tableName == stockName }
            }

            val family = state.axisFamilies.on(state.tableDefinitions.single { it.tableName == stockName }.xAxis!!)

            assertEquals(listOf(0x200), family.maps.map { it.definition.zAxis.address })
        }
    }

    @Test
    fun `a car stored as OEM moves the found copies, which are stock maps`() {
        val written = stretch(CalibrationStrategy.OEM, copies = true)

        assertEquals(listOf(0x200, 0x220, 0x240), written.addresses())
        assertEquals(betweenAfter + betweenAfter, written.after.values(0x220, 16))
        assertEquals(ignitionAfter + ignitionAfter, written.after.values(0x240, 16))
        written.assertOnlyChanged(0x200, 0x220, 0x240)
    }

    /** Nothing shows that the DS1 tables of another definition are this BIN's, and the write guard refuses them. */
    @Test
    fun `a car stored as DS1 names the DS1 tables of another definition as left as they are where the BIN does not tell`() {
        val written = stretch(CalibrationStrategy.DS1, copies = true)

        assertEquals(listOf(0x200, 0x220, 0x240), written.addresses())
        assertEquals(listOf("ds1.xdf: 1 table left as it is"), written.family.leftAsIs.map { it.line })
        assertEquals(emptyList(), written.family.leftOut)
        written.assertOnlyChanged(0x200, 0x220, 0x240)
    }

    @Test
    fun `a car stored as DS1 moves the found copies`() {
        val written = stretch(CalibrationStrategy.DS1, copies = true, ds1InUse = true)

        assertEquals(listOf(0x200, 0x220, 0x240, 0x400), written.addresses())
        assertEquals(2, written.family.maps.count { it.source is AxisMapSource.FoundCopy })
        assertEquals(betweenAfter + betweenAfter, written.after.values(0x220, 16))
        assertEquals(ignitionAfter + ignitionAfter, written.after.values(0x240, 16))
        written.assertOnlyChanged(0x200, 0x220, 0x240, 0x400)
    }

    /** A BIN that does not tell its platform follows the car's stored setting. */
    @Test
    fun `switching the stored setting on an open car rebuilds the axis families`() {
        val binFile = File(tmp, "switch-ds1.bin").apply { writeBytes(bin(copies = false)) }
        val ds1 = xdf("switch-ds1.xdf", table(stockName, 0x200), table(switchName(0), 0x400))
        TestCarFixture.unconfined(File(tmp, "store-ds1-to-oem")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17, bin = binFile, xdf = ds1, openDraft = true,
                setup = CarSetup(calibrationStrategy = CalibrationStrategy.DS1),
            )
            val ds1State = fixture.awaitCalibrationState { state ->
                state.tableDefinitions.any { it.tableName == switchName(0) }
            }
            val xAxis = ds1State.tableDefinitions.single { it.tableName == stockName }.xAxis!!
            assertEquals(
                listOf(0x200, 0x400),
                ds1State.axisFamilies.on(xAxis).maps.map { it.definition.zAxis.address }.sorted(),
            )

            fixture.controller.setCalibrationStrategy(opened.car.id, CalibrationStrategy.OEM)
            val oemState = fixture.awaitCalibrationState { state -> state.hiddenDs1Tables }
            assertEquals(listOf(0x200), oemState.axisFamilies.on(xAxis).maps.map { it.definition.zAxis.address })
        }

        val copyBin = File(tmp, "switch-oem.bin").apply { writeBytes(bin(copies = true)) }
        TestCarFixture.unconfined(File(tmp, "store-oem-to-ds1")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17, bin = copyBin, xdf = ds1, openDraft = true,
                setup = CarSetup(calibrationStrategy = CalibrationStrategy.OEM),
            )
            val oemState = fixture.awaitCalibrationState { state ->
                state.hiddenDs1Tables && state.tableDefinitions.any { it.tableName == stockName }
            }
            val xAxis = oemState.tableDefinitions.single { it.tableName == stockName }.xAxis!!
            assertEquals(
                listOf(0x200, 0x220, 0x240),
                oemState.axisFamilies.on(xAxis).maps.map { it.definition.zAxis.address }.sorted(),
            )

            fixture.controller.setCalibrationStrategy(opened.car.id, CalibrationStrategy.DS1)
            val switched = fixture.awaitCalibrationState { !it.hiddenDs1Tables }
            assertEquals(
                listOf(0x200, 0x220, 0x240, 0x400),
                switched.axisFamilies.on(xAxis).maps.map { it.definition.zAxis.address }.sorted(),
            )

            val car = requireNotNull(fixture.openCar)
            val spec = requireNotNull(CarContext.forCar(car).module.workflow.range)
            val axis = RangeAxes.find(spec, switched.tableDefinitions, switched.tables, switched.axisFamilies)
                .single { it.id == "ignition-load" }
            val plan = planSharedAxisRows(
                listOf(axis),
                mapOf(axis.id to mapOf(axis.storages.single().key to stretched.map { it.toDouble() })),
                switched,
                fixture.binWriter,
            )
            fixture.binWriter.checkBatch(requireNotNull(switched.binFile), plan.buildBatch())
            assertIs<BinWriteOutcome.Success>(fixture.binWriter.writeBatchToDraft(plan.buildBatch()))
            val after = requireNotNull(opened.draft).binFile.readBytes()
            assertEquals(ignitionAfter + ignitionAfter, after.values(0x200, 16))
            assertEquals(betweenAfter + betweenAfter, after.values(0x220, 16))
            assertEquals(ignitionAfter + ignitionAfter, after.values(0x240, 16))
            assertEquals(betweenAfter + betweenAfter, after.values(0x400, 16))
        }
    }
}
