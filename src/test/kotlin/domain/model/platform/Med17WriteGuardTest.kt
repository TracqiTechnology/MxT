package domain.model.platform

import agent.MxTAgentEngine
import data.model.EcuPlatform.MED17
import data.parser.xdf.XdfParser
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.ProjectStore
import domain.math.map.Map3d
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteOutcome
import ecu.api.CalibrationStrategy
import java.io.File
import java.nio.file.Files as NioFiles
import java.nio.file.attribute.FileTime
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import support.GatedDispatchers
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class Med17WriteGuardTest {
    @TempDir
    lateinit var directory: File

    private data class Files(val bin: File, val stock: File, val ds1: File)

    private fun calibration(switchAxes: Boolean, switchCount: Int = 10): Files {
        val native = table("KFZW", 0x100, if (switchAxes) 0x60 else 0x80, 0x70)
        val switches = (0 until switchCount).map { table("Limit Gasoline $it", 0x140 + 8 * it, 0x60, 0x70) }
        val bytes = ByteArray(4096)
        if (switchAxes) byteArrayOf(10, 20, 30).copyInto(bytes, 0x60)
        byteArrayOf(100, 120).copyInto(bytes, 0x70)
        byteArrayOf(10, 20, 30).copyInto(bytes, 0x80)
        byteArrayOf(20, 40, 60, 22, 42, 62).copyInto(bytes, 0x100)
        repeat(switchCount) { i -> byteArrayOf(10, 30, 50, 12, 32, 52).copyInto(bytes, 0x140 + 8 * i) }
        val header = """<XDFFORMAT version="1.50"><XDFHEADER><BASEOFFSET offset="0" subtract="0"/></XDFHEADER>"""
        return Files(
            File(directory, "cal.bin").apply { writeBytes(bytes) },
            File(directory, "native.xdf").apply { writeText("$header$native</XDFFORMAT>") },
            File(directory, "ds1.xdf").apply { writeText("$header$native${switches.joinToString("")}</XDFFORMAT>") },
        )
    }

    @Test
    fun `DS1 BIN with stock XDF respaces the library switch tables on the same axis`() {
        val files = calibration(switchAxes = true)
        TestCarFixture.unconfined().use { fixture ->
            val opened = fixture.openCar(MED17, files.bin, files.stock, profileName = Car.NO_PROFILE, openDraft = true)
            fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = files.ds1.absolutePath))
            val draft = opened.draft!!.binFile
            val state = fixture.awaitCalibrationState { it.platformPair.binary == CalibrationPlatform.MED17_DS1 && it.tables.size == 11 }
            assertEquals("Stock definition · DS1 binary", state.platformPair.mismatchLabel)
            val (native, original) = state.tables.single { it.first.tableName == "KFZW" }
            val changed = Map3d(original).apply {
                xAxis[1] = 25.0
                zAxis[0][1] = 50.0
                zAxis[1][1] = 52.0
            }
            val plan = SharedAxisWritePlanner.planSingleWithSiblings(
                state.definitionsInBin, state.tables, draft, native to changed, original,
                checkBatch = fixture.binWriter::checkBatch,
            )
            val batch = plan.buildBatch()
            assertTrue(plan.listedMapsResampled)
            assertEquals(11, batch.size)
            assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeBatchToDraft(batch))
            val readback = fixture.awaitCalibrationState { !it.isRereadPending && it.tables.any { (_, map) -> map.xAxis.getOrNull(1) == 25.0 } }
            val switch = readback.tables.single { it.first.tableName == "Limit Gasoline 0" }.second
            assertEquals(listOf(10.0, 40.0, 50.0), switch.zAxis[0].toList())
            assertEquals(listOf(12.0, 42.0, 52.0), switch.zAxis[1].toList())
            val expected = files.bin.readBytes().apply {
                this[0x61] = 25
                this[0x101] = 50
                this[0x104] = 52
                repeat(10) { i ->
                    this[0x141 + i * 8] = 40
                    this[0x144 + i * 8] = 42
                }
            }
            assertContentEquals(expected, draft.readBytes())
            assertContentEquals(files.bin.readBytes(), opened.r0Bin!!.readBytes())
        }
    }

    @Test
    fun `stock BIN refuses DS1 targets and permits a native target from the same XDF`() {
        val files = calibration(switchAxes = false)
        TestCarFixture.unconfined().use { fixture ->
            val opened = fixture.openCar(MED17, files.bin, files.ds1, profileName = Car.NO_PROFILE, openDraft = true)
            val state = fixture.calibration.state.value
            assertEquals("DS1 definition · stock binary", state.platformPair.mismatchLabel)
            assertTrue(state.hiddenDs1Tables)
            assertFalse(state.allTableDefinitions.any { it.tableName == "Limit Gasoline 0" })
            val (native, value) = state.tables.single()
            assertEquals("KFZW", native.tableName)
            val (switch, switchMap) = fixture.calibration.readTablesFromBin(
                files.bin, files.ds1.inputStream().use { XdfParser.parseToList(it).second }.filter { it.tableName == "Limit Gasoline 0" },
            ).getOrThrow().single()
            val draft = opened.draft!!.binFile
            val refusal = assertIs<BinWriteOutcome.Error>(fixture.binWriter.writeToDraft(switch, switchMap))
            assertTrue(refusal.message.contains("DS1 switch tables cannot be written to a stock binary"))
            assertContentEquals(files.bin.readBytes(), draft.readBytes())
            val edit = Map3d(value).apply { zAxis[0][0] = 21.0 }
            assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(native, edit))
            assertContentEquals(files.bin.readBytes().apply { this[0x100] = 21 }, draft.readBytes())
            assertEquals(21.0, fixture.tables.single().second.zAxis[0][0])
        }
    }

    @Test
    fun `write guard checks current draft bytes while the reader still shows DS1`() {
        val files = calibration(switchAxes = true)
        val dispatchers = GatedDispatchers(gateDefault = false)
        TestCarFixture(dispatchers = dispatchers).use { fixture ->
            val opened = fixture.openCar(MED17, files.bin, files.ds1, profileName = Car.NO_PROFILE, openDraft = true)
            val draft = opened.draft!!.binFile
            val ready = fixture.awaitCalibrationState {
                it.platformPair.binary == CalibrationPlatform.MED17_DS1 &&
                    TestCarFixture.sameFile(it.mapSource, draft)
            }
            val (definition, values) = ready.tables.single { it.first.tableName == "Limit Gasoline 0" }
            val replacement = draft.readBytes().apply { fill(0, 0x60, 0x63) }
            val modified = draft.lastModified()
            dispatchers.gate.hold()
            try {
                draft.writeBytes(replacement)
                NioFiles.setLastModifiedTime(draft.toPath(), FileTime.fromMillis(modified + 2000))
                fixture.controller.setWorkingBin(draft)
                assertEquals(CalibrationPlatform.MED17_DS1, fixture.calibration.state.value.platformPair.binary)
                val edited = Map3d(values).apply { zAxis[0][0] = 11.0 }
                val refusal = assertIs<BinWriteOutcome.Error>(fixture.binWriter.writeToDraft(definition, edited))
                assertTrue(refusal.message.contains("DS1 switch tables cannot be written to a stock binary"), refusal.message)
                assertContentEquals(replacement, draft.readBytes())
            } finally {
                dispatchers.gate.release()
            }
        }
    }

    @Test
    fun `inconclusive binary follows legacy strategy or the active definition`() {
        val files = calibration(switchAxes = true, switchCount = 1)
        for (strategy in listOf(CalibrationStrategy.OEM, CalibrationStrategy.DS1, null)) {
            TestCarFixture.unconfined().use { fixture ->
                val opened = fixture.openCar(
                    MED17, files.bin, files.ds1, profileName = Car.NO_PROFILE, openDraft = true,
                    setup = CarSetup(calibrationStrategy = strategy),
                )
                val state = fixture.calibration.state.value
                assertEquals(CalibrationPlatform.CANNOT_TELL, state.platformPair.binary)
                val defs = files.ds1.inputStream().use { XdfParser.parseToList(it).second }
                    .filter { it.tableName == "Limit Gasoline 0" }
                val (definition, original) = fixture.calibration.readTablesFromBin(files.bin, defs).getOrThrow().single()
                val edit = Map3d(original).apply { zAxis[0][0] = 11.0 }
                val outcome = fixture.binWriter.writeToDraft(definition, edit)
                val expected = files.bin.readBytes()
                if (strategy == CalibrationStrategy.OEM) {
                    assertIs<BinWriteOutcome.Error>(outcome)
                } else {
                    assertEquals(BinWriteOutcome.Success, outcome)
                    expected[0x140] = 11
                    assertEquals(11.0, fixture.tables.single { it.first.tableName == definition.tableName }.second.zAxis[0][0])
                }
                assertContentEquals(expected, opened.draft!!.binFile.readBytes())
            }
        }
    }

    @Test
    fun `DS1 BIN with stock XDF ignores a wrong DS1 library definition and leaves its bytes untouched`() {
        val header = """<XDFFORMAT version="1.50"><XDFHEADER><BASEOFFSET offset="0" subtract="0"/></XDFHEADER>"""
        val nativeXml = table("KFZW", 0x100, 0x60, 0x70)
        val rightSwitches = (0 until 10).map { table("Limit Gasoline $it", 0x140 + 8 * it, 0x60, 0x70) }
        val wrongSwitches = (0 until 10).map { table("Wrong Switch Gasoline $it", 0x240 + 8 * it, 0x200, 0x70) } +
            table("Wrong Shared Gasoline 0", 0x300, 0x60, 0x70)

        val bytes = ByteArray(4096)
        byteArrayOf(10, 20, 30).copyInto(bytes, 0x60)
        byteArrayOf(100, 120).copyInto(bytes, 0x70)
        byteArrayOf(20, 40, 60, 22, 42, 62).copyInto(bytes, 0x100)
        repeat(10) { i -> byteArrayOf(10, 30, 50, 12, 32, 52).copyInto(bytes, 0x140 + 8 * i) }
        repeat(10) { i -> byteArrayOf(70, 80, 90, 72, 82, 92).copyInto(bytes, 0x240 + 8 * i) }
        byteArrayOf(14, 34, 54, 16, 36, 56).copyInto(bytes, 0x300)

        val bin = File(directory, "ds1-with-wrong-lib.bin").apply { writeBytes(bytes) }
        val stockXdf = File(directory, "stock-only.xdf").apply { writeText("$header$nativeXml</XDFFORMAT>") }
        val rightDs1Xdf = File(directory, "right-ds1.xdf").apply { writeText("$header$nativeXml${rightSwitches.joinToString("")}</XDFFORMAT>") }
        val wrongDs1Xdf = File(directory, "wrong-ds1.xdf").apply { writeText("$header$nativeXml${wrongSwitches.joinToString("")}</XDFFORMAT>") }

        TestCarFixture.unconfined().use { fixture ->
            val opened = fixture.openCar(MED17, bin, stockXdf, profileName = Car.NO_PROFILE, openDraft = true)
            fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = wrongDs1Xdf.absolutePath))
            fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = rightDs1Xdf.absolutePath))
            val draft = opened.draft!!.binFile
            val state = fixture.awaitCalibrationState {
                it.platformPair.binary == CalibrationPlatform.MED17_DS1 &&
                    it.tables.any { (def, _) -> def.tableName == "Limit Gasoline 0" }
            }
            assertEquals("Stock definition · DS1 binary", state.platformPair.mismatchLabel)
            val expectedNames = setOf("KFZW") + (0 until 10).map { "Limit Gasoline $it" }
            assertEquals(expectedNames, state.tables.map { it.first.tableName }.toSet())

            val (native, original) = state.tables.single { it.first.tableName == "KFZW" }
            val changed = Map3d(original).apply {
                xAxis[1] = 25.0
                zAxis[0][1] = 50.0
                zAxis[1][1] = 52.0
            }
            val plan = SharedAxisWritePlanner.planSingleWithSiblings(
                state.definitionsInBin, state.tables, draft, native to changed, original,
                checkBatch = fixture.binWriter::checkBatch,
            )
            val batch = plan.buildBatch()
            assertTrue(plan.listedMapsResampled)
            assertEquals(11, batch.size)
            assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeBatchToDraft(batch))
            val expected = bytes.copyOf().apply {
                this[0x61] = 25
                this[0x101] = 50
                this[0x104] = 52
                repeat(10) { i ->
                    this[0x141 + i * 8] = 40
                    this[0x144 + i * 8] = 42
                }
            }
            assertContentEquals(expected, draft.readBytes())
            assertContentEquals(bytes, opened.r0Bin!!.readBytes())
        }
    }

    @Test
    fun `write boundary drops stale library switch tables when draft bytes stop matching them`() {
        val header = """<XDFFORMAT version="1.50"><XDFHEADER><BASEOFFSET offset="0" subtract="0"/></XDFHEADER>"""
        val nativeXml = table("KFZW", 0x100, 0x60, 0x70)
        val ds1ASwitches = listOf(table("Limit Gasoline 0", 0x140, 0x60, 0x70)) +
            (1..10).map { table("Limit Gasoline $it", 0x140 + 8 * it, 0x90, 0x70) }
        val ds1BSwitches = (0 until 10).map { table("Other Gasoline $it", 0x240 + 8 * it, 0xA0, 0x70) }

        val bytes = ByteArray(4096)
        byteArrayOf(10, 20, 30).copyInto(bytes, 0x60)
        byteArrayOf(100, 120).copyInto(bytes, 0x70)
        byteArrayOf(10, 20, 30).copyInto(bytes, 0x90)
        byteArrayOf(10, 20, 30).copyInto(bytes, 0xA0)
        byteArrayOf(20, 40, 60, 22, 42, 62).copyInto(bytes, 0x100)
        repeat(11) { i -> byteArrayOf(10, 30, 50, 12, 32, 52).copyInto(bytes, 0x140 + 8 * i) }
        repeat(10) { i -> byteArrayOf(14, 34, 54, 16, 36, 56).copyInto(bytes, 0x240 + 8 * i) }

        val bin = File(directory, "ds1-dual-lib.bin").apply { writeBytes(bytes) }
        val stockXdf = File(directory, "stock-boundary.xdf").apply { writeText("$header$nativeXml</XDFFORMAT>") }
        val ds1AXdf = File(directory, "ds1-a.xdf").apply { writeText("$header$nativeXml${ds1ASwitches.joinToString("")}</XDFFORMAT>") }
        val ds1BXdf = File(directory, "ds1-b.xdf").apply { writeText("$header$nativeXml${ds1BSwitches.joinToString("")}</XDFFORMAT>") }

        val dispatchers = GatedDispatchers(gateDefault = false)
        TestCarFixture(dispatchers = dispatchers).use { fixture ->
            val opened = fixture.openCar(MED17, bin, stockXdf, profileName = Car.NO_PROFILE, openDraft = true)
            fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = ds1AXdf.absolutePath))
            fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = ds1BXdf.absolutePath))
            val draft = opened.draft!!.binFile
            val ready = fixture.awaitCalibrationState {
                it.platformPair.binary == CalibrationPlatform.MED17_DS1 &&
                    TestCarFixture.sameFile(it.mapSource, draft) &&
                    it.tables.any { (def, _) -> def.tableName == "Limit Gasoline 0" } &&
                    it.tables.any { (def, _) -> def.tableName == "Other Gasoline 0" }
            }
            val (kfzw, original) = ready.tables.single { it.first.tableName == "KFZW" }
            val replacement = draft.readBytes().apply { fill(0, 0x90, 0x93) }
            val modified = draft.lastModified()
            dispatchers.gate.hold()
            try {
                draft.writeBytes(replacement)
                NioFiles.setLastModifiedTime(draft.toPath(), FileTime.fromMillis(modified + 2000))
                fixture.controller.setWorkingBin(draft)
                assertTrue(fixture.calibration.state.value.tables.any { (def, _) -> def.tableName == "Limit Gasoline 0" })

                val changed = Map3d(original).apply {
                    xAxis[1] = 25.0
                    zAxis[0][1] = 50.0
                    zAxis[1][1] = 52.0
                }
                val stale = ready.tables.single { it.first.tableName == "Limit Gasoline 0" }
                val refusal = assertIs<BinWriteOutcome.Error>(fixture.binWriter.writeBatchToDraft(listOf(kfzw to changed, stale)))
                assertTrue(refusal.message.contains("does not fit this BIN"), refusal.message)
                assertContentEquals(replacement, draft.readBytes())
                assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(kfzw, changed))
                val expected = replacement.copyOf().apply {
                    this[0x61] = 25
                    this[0x101] = 50
                    this[0x104] = 52
                }
                assertContentEquals(expected, draft.readBytes())
            } finally {
                dispatchers.gate.release()
            }
        }
    }

    @Test
    fun `agent keeps a stock slice on stock and loads only matching DS1 library tables`() {
        val header = """<XDFFORMAT version="1.50"><XDFHEADER><BASEOFFSET offset="0" subtract="0"/></XDFHEADER>"""
        val nativeXml = table("KFZW", 0x100, 0x60, 0x70)
        val rightSwitches = (0 until 10).map { table("Limit Gasoline $it", 0x140 + 8 * it, 0x60, 0x70) }
        val wrongSwitches = (0 until 10).map { table("Wrong Switch Gasoline $it", 0x240 + 8 * it, 0x200, 0x70) } +
            table("Wrong Shared Gasoline 0", 0x300, 0x60, 0x70)

        val stockXdf = File(directory, "agent-stock.xdf").apply { writeText("$header$nativeXml</XDFFORMAT>") }
        val rightDs1Xdf = File(directory, "agent-right-ds1.xdf").apply { writeText("$header$nativeXml${rightSwitches.joinToString("")}</XDFFORMAT>") }
        val wrongDs1Xdf = File(directory, "agent-wrong-ds1.xdf").apply { writeText("$header$nativeXml${wrongSwitches.joinToString("")}</XDFFORMAT>") }

        // Part 1: 512 KB stock calibration slice (inside MED17_CAL_SLICE_BYTES) with stock XDF active and a DS1 XDF in the library.
        val stockSliceBytes = ByteArray(512 * 1024).apply {
            byteArrayOf(10, 20, 30).copyInto(this, 0x60)
            byteArrayOf(100, 120).copyInto(this, 0x70)
            byteArrayOf(20, 40, 60, 22, 42, 62).copyInto(this, 0x100)
            repeat(10) { i -> fill(0xFF.toByte(), 0x140 + 8 * i, 0x146 + 8 * i) }
        }
        val stockSlice = File(directory, "stock-slice.bin").apply { writeBytes(stockSliceBytes) }

        // Part 2: 512 KB DS1 calibration slice with both right and wrong DS1 XDFs in the library.
        val ds1SliceBytes = ByteArray(512 * 1024).apply {
            byteArrayOf(10, 20, 30).copyInto(this, 0x60)
            byteArrayOf(100, 120).copyInto(this, 0x70)
            byteArrayOf(20, 40, 60, 22, 42, 62).copyInto(this, 0x100)
            repeat(10) { i -> byteArrayOf(10, 30, 50, 12, 32, 52).copyInto(this, 0x140 + 8 * i) }
            repeat(10) { i -> byteArrayOf(70, 80, 90, 72, 82, 92).copyInto(this, 0x240 + 8 * i) }
            byteArrayOf(14, 34, 54, 16, 36, 56).copyInto(this, 0x300)
        }
        val ds1Slice = File(directory, "ds1-slice.bin").apply { writeBytes(ds1SliceBytes) }

        val storeRoot = File(directory, "agent-store")
        val store = ProjectStore(storeRoot)
        val customer = store.addCustomer("Shop")

        val stockCar = store.createCar(
            customer.id, "Stock Slice", MED17, stockSlice, CarDefinitions(xdf = stockXdf.absolutePath),
            profileName = Car.NO_PROFILE, partNumber = null,
        )
        store.addDefinition(stockCar.id, CarDefinitions(xdf = rightDs1Xdf.absolutePath))

        val ds1Car = store.createCar(
            customer.id, "DS1 Slice", MED17, ds1Slice, CarDefinitions(xdf = stockXdf.absolutePath),
            profileName = Car.NO_PROFILE, partNumber = null,
        )
        store.addDefinition(ds1Car.id, CarDefinitions(xdf = wrongDs1Xdf.absolutePath))
        store.addDefinition(ds1Car.id, CarDefinitions(xdf = rightDs1Xdf.absolutePath))

        MxTAgentEngine(storeRoot = storeRoot).use { engine ->
            val stockOpen = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", stockCar.id)
                put("revision", 0)
            })
            assertTrue(stockOpen["ok"]!!.jsonPrimitive.boolean, "$stockOpen")
            assertEquals(CalibrationPlatform.STOCK, engine.binaryPlatform)
            assertEquals(listOf("KFZW"), engine.mapList.map { it.first.tableName })

            val ds1Open = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", ds1Car.id)
                put("revision", 0)
            })
            assertTrue(ds1Open["ok"]!!.jsonPrimitive.boolean, "$ds1Open")
            assertEquals(CalibrationPlatform.MED17_DS1, engine.binaryPlatform)
            val expectedNames = setOf("KFZW") + (0 until 10).map { "Limit Gasoline $it" }
            assertEquals(expectedNames, engine.mapList.map { it.first.tableName }.toSet())
        }
    }

    private fun table(title: String, z: Int, x: Int, y: Int) = """
        <XDFTABLE><title>$title</title>
          <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x${x.toString(16)}" mmedelementsizebits="8"/>
            <indexcount>3</indexcount><embedinfo type="1"/><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
          <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x${y.toString(16)}" mmedelementsizebits="8"/>
            <indexcount>2</indexcount><embedinfo type="1"/><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
          <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x${z.toString(16)}" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="3"/>
            <MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
        </XDFTABLE>
    """.trimIndent()
}
