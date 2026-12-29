package ui.screens.kfvpdksd

import agent.MxTAgentEngine
import data.model.EcuPlatform
import data.project.CarContext
import data.project.ProjectStore
import data.project.draft.DraftCar
import di.MxTKoin
import di.TestDispatcherProvider
import domain.port.BinWriteOutcome
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import replay.SweepOracles
import support.TestCarFixture
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Throttle Handoff on a real car store: the public 551M BIN and XDF with its public logs.
 *
 * The addresses are the XDF's: ratio axis 0x12B42, KFVPDKSD 0x1546A, KFVPDKSE 0x1558A, each map 12 rpm rows by
 * 12 ratios of unsigned 16-bit words. A count is 2/65536 of a ratio; the ratio axis stores 0.000061 per count.
 */
class ThrottleHandoffStoreTest {

    private companion object {
        const val X_AXIS = 0x12B42
        const val KFVPDKSD = 0x1546A
        const val KFVPDKSE = 0x1558A
        const val THROTTLED = 31129
        const val OPEN = 32768
        val BIN = File("example/me7/bin/8D0907551M-0002.bin")
        val XDF = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val LOGS = File("example/me7/logs/me7").listFiles()!!.filter { it.extension == "csv" }.sortedBy { it.name }

        /**
         * The highest pvdks_w / pus_w the logs hold per rpm row (mean of the top 5 % above 80 degrees plate), from a
         * separate reading of the CSVs. No full-throttle sample at 800 or 1000 rpm.
         */
        val HELD = listOf(0.0, 0.0, 1.0617, 1.1402, 1.1635, 1.2387, 1.5286, 2.2079, 3.1895, 3.8118, 3.86354532, 3.825)

        /** The file's ratio axis. */
        val STOCK_X = listOf(17203, 17859, 18678, 19169, 19661, 20480, 20972, 21627, 22282, 22938, 24576, 26214)

        /** The file's axis stretched to end at the highest held ratio, its first breakpoint kept. */
        val NEW_X: List<Double> = HELD.max().let { top ->
            val first = STOCK_X.first() * 0.000061
            val last = STOCK_X.last() * 0.000061
            STOCK_X.map { first + (it * 0.000061 - first) / (last - first) * (top - first) }
        }
    }

    private fun Array<Array<Double>>.asMap(like: Map3d) = Map3d(like.xAxis, like.yAxis, this)

    private fun words(file: File, address: Int, count: Int): List<Int> {
        val buffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return List(count) { buffer.getShort(address + it * 2).toInt() and 0xFFFF }
    }

    private fun rows(file: File, address: Int) = words(file, address, 144).chunked(12)

    private fun dispatchers() = TestDispatcherProvider(Dispatchers.Unconfined)

    private fun TestCarFixture.vm(id: String): KfvpdksdViewModel {
        val context = CarContext.forCar(assertNotNull(openCar))
        val (scope, _) = MxTKoin.openCarScope(koin, context, id)
        return scope.get<KfvpdksdViewModel> { parametersOf(context) }
    }

    private fun open(root: File, openDraft: Boolean = false): TestCarFixture {
        val fixture = TestCarFixture(root = root, dispatchers = dispatchers(), deleteRootOnClose = false)
        fixture.openCar(EcuPlatform.ME7, bin = BIN, xdf = XDF, openDraft = openDraft)
        fixture.selectMaps()
        return fixture
    }

    private fun TestCarFixture.selectMaps() {
        val definition = defs.first { it.tableName == "KFVPDKSD" }
        calibration.selectMap(CalibrationMapSlot.KFVPDKSD, definition)
    }

    /** The car in [root] opened again, as after a restart. */
    private fun reopen(root: File): TestCarFixture {
        val fixture = TestCarFixture(root = root, dispatchers = dispatchers(), deleteRootOnClose = false)
        val car = fixture.store.cars.value.single()
        fixture.controller.openCustomer(car.customerId)
        fixture.controller.openCar(car.id)
        runBlocking { withTimeout(60_000) { fixture.calibration.state.first { it.tables.isNotEmpty() } } }
        return fixture
    }

    private fun KfvpdksdViewModel.load() = runBlocking {
        loadLogFiles(LOGS, "Rev. 0")
        withTimeout(60_000) { uiState.first { !it.isLoading && it.hasResult && !it.binReading } }
    }

    private fun KfvpdksdViewModel.write(): BinWriteOutcome {
        requestWrite()
        assertNotNull(uiState.value.pendingWrite, uiState.value.writeBlockedReason)
        return assertNotNull(confirmWrite())
    }

    private fun TestCarFixture.draftCar(): DraftCar {
        val car = assertNotNull(openCar)
        return DraftCar(car.id, store.carDir(car.id))
    }

    private fun TestCarFixture.awaitDraftParsed() = runBlocking {
        val draft = assertNotNull(drafts.draftOf(draftCar())).binFile.canonicalFile
        withTimeout(60_000) {
            calibration.state.first { !it.isReading && it.mapSource?.canonicalFile == draft && it.tables.isNotEmpty() }
        }
    }

    @Test
    fun `one write holds both maps and the ratio axis, and changes only their bytes`(@TempDir directory: Path) {
        open(directory.toFile(), openDraft = true).use { fixture ->
            val draft = assertNotNull(fixture.drafts.draftOf(fixture.draftCar())).binFile
            val before = draft.readBytes()
            val vm = fixture.vm("handoff-write")
            vm.load()
            assertEquals(listOf("KFVPDKSD", "KFVPDKSE"), vm.uiState.value.changedMaps)
            assertEquals(BinWriteOutcome.Success, vm.write())

            val axis = words(draft, X_AXIS, 12)
            assertEquals(STOCK_X.first(), axis.first())
            // The writer stores the nearest count.
            NEW_X.forEachIndexed { i, ratio -> assertEquals(Math.rint(ratio / 0.000061).toInt(), axis[i], "breakpoint $i") }

            val steady = rows(draft, KFVPDKSE)
            val dynamic = rows(draft, KFVPDKSD)
            for (row in 2 until 12) {
                // Throttled up to the held ratio, open above it.
                val firstOpen = (1 until 12).firstOrNull { NEW_X[it] > HELD[row] } ?: 12
                assertEquals(List(12) { if (it < firstOpen) THROTTLED else OPEN }, steady[row], "KFVPDKSE row $row")
                // The dynamic map never lets go later.
                for (column in 0 until 12) assertTrue(dynamic[row][column] >= steady[row][column], "row $row, column $column")
            }
            // At 1500 rpm the boost is not there within 0.5 s: the plate lets go earlier than the steady map's.
            assertTrue(dynamic.indices.any { dynamic[it] != steady[it] })
            // The lowest rpm row stays below PSPVDKUG, assumed 0.95 (31130), in both maps.
            assertTrue(steady[0].all { it <= THROTTLED } && dynamic[0].all { it <= THROTTLED }, "${steady[0]} ${dynamic[0]}")

            val after = draft.readBytes()
            val written = listOf(X_AXIS until X_AXIS + 24, KFVPDKSD until KFVPDKSD + 288, KFVPDKSE until KFVPDKSE + 288)
            // The ME7 checksums the writer keeps are left out, and have to verify.
            val elsewhere = SweepOracles.nonChecksumChangedOffsets(before, after).filter { i -> written.none { i in it } }
            assertEquals(emptyList(), elsewhere.take(20), "bytes outside the two maps and their ratio axis")

            // Nothing changed since: nothing to write, also with the logs read again.
            fixture.awaitDraftParsed()
            vm.load()
            assertEquals(emptyList(), vm.uiState.value.changedMaps)
            assertEquals(false, vm.uiState.value.canWrite)
            vm.close()
        }
    }

    @Test
    fun `a longer window moves only the dynamic map`(@TempDir directory: Path) {
        open(directory.toFile(), openDraft = true).use { fixture ->
            val vm = fixture.vm("handoff-window")
            vm.load()
            val soon = vm.uiState.value
            assertEquals("0.5", soon.windowText)
            vm.updateWindow("2.5")
            val later = vm.uiState.value
            assertContentEquals(soon.steadyMap!!.zAxis.map { it.toList() }.toTypedArray(), later.steadyMap!!.zAxis.map { it.toList() }.toTypedArray())
            assertTrue(soon.outputMap!!.zAxis.indices.any { !soon.outputMap!!.zAxis[it].contentEquals(later.outputMap!!.zAxis[it]) })

            // Outside 0.1 to 3.0 s the field is invalid and the last valid window stands.
            vm.updateWindow("9")
            assertTrue(vm.uiState.value.isWindowInvalid)
            assertEquals(2.5, vm.uiState.value.windowSeconds)
            vm.close()
        }
    }

    @Test
    fun `a written window is the finished revision's and the parent keeps its own`(@TempDir directory: Path) {
        val root = directory.toFile()
        open(root).use { fixture ->
            assertNull(fixture.settings.loadHandoffWindowSeconds())
            val vm = fixture.vm("handoff-finish")
            vm.load()
            vm.updateWindow("0.8")
            assertEquals(BinWriteOutcome.Success, vm.write())
            assertEquals(0.8, fixture.settings.loadHandoffWindowSeconds())
            fixture.drafts.finish(fixture.draftCar(), "Handoff")
            vm.close()
        }
        reopen(root).use { fixture ->
            val revisions = fixture.store.cars.value.single().revisions.associateBy { it.number }
            assertEquals(0.8, revisions.getValue(1).handoffWindowSeconds)
            assertNull(revisions.getValue(0).handoffWindowSeconds)
            assertEquals(0.8, fixture.settings.loadHandoffWindowSeconds())
            val vm = fixture.vm("handoff-reopened")
            assertEquals("0.8", vm.uiState.value.windowText)
            vm.close()
        }
    }

    /** Logs without pssol_w hold no tip-in, so no window moves a cell: a new one is only kept, and only in a draft. */
    @Test
    fun `a window that moves no cell is kept in a draft and never changes a finished revision`(@TempDir directory: Path) {
        val root = directory.toFile()
        val plain = File(root, "plain").apply { mkdirs() }
        val logs = LOGS.map { log -> File(plain, log.name).apply { writeText(withoutRequest(log)) } }
        fun KfvpdksdViewModel.loadPlain() = runBlocking {
            loadLogFiles(logs, "Rev. 0")
            withTimeout(60_000) { uiState.first { !it.isLoading && it.hasResult && !it.binReading } }
        }
        open(root.resolve("store"), openDraft = true).use { fixture ->
            val draft = assertNotNull(fixture.drafts.draftOf(fixture.draftCar())).binFile
            val vm = fixture.vm("handoff-window-only")
            vm.loadPlain()
            assertEquals(BinWriteOutcome.Success, vm.write())
            fixture.awaitDraftParsed()
            vm.loadPlain()
            assertEquals(false, vm.uiState.value.canWrite)

            val bytes = draft.readBytes()
            vm.updateWindow("0.8")
            assertEquals(emptyList(), vm.uiState.value.changedMaps)
            vm.requestWrite()
            val question = assertNotNull(vm.uiState.value.pendingWrite)
            assertTrue("KFVPDK" !in question.title + question.baseText, "${question.title} ${question.baseText}")
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            assertEquals(0.8, fixture.settings.loadHandoffWindowSeconds())
            assertContentEquals(bytes, draft.readBytes())

            fixture.drafts.finish(fixture.draftCar(), "Handoff")
            vm.close()
        }
        reopen(root.resolve("store")).use { fixture ->
            fixture.selectMaps()
            val vm = fixture.vm("handoff-window-finished")
            vm.loadPlain()
            vm.updateWindow("2.0")
            assertEquals(emptyList(), vm.uiState.value.changedMaps)
            assertEquals(false, vm.uiState.value.canWrite)
            fixture.settings.saveHandoffWindowSeconds(2.0)
            assertEquals(0.8, fixture.store.cars.value.single().revisions.first { it.number == 1 }.handoffWindowSeconds)
            // The next draft starts from this revision, with its window and not with what the last draft left.
            fixture.store.updateCar(fixture.draftCar().id) { it.copy(draftHandoffWindowSeconds = null) }
            fixture.drafts.create(fixture.draftCar())
            fixture.drafts.open(fixture.draftCar())
            fixture.awaitDraftParsed()
            assertEquals(0.8, fixture.settings.loadHandoffWindowSeconds())
            vm.close()
        }
    }

    /** [log] without its pssol_w column. */
    private fun withoutRequest(log: File): String {
        val lines = log.readLines(Charsets.ISO_8859_1)
        // Some of the public logs never had the column.
        val column = lines.firstNotNullOfOrNull { line -> line.split(',').map { it.trim() }.indexOf("pssol_w").takeIf { it >= 0 } }
            ?: return lines.joinToString("\n")
        return lines.joinToString("\n") { line ->
            val cells = line.split(',')
            if (cells.size > column) cells.filterIndexed { i, _ -> i != column }.joinToString(",") else line
        }
    }

    @Test
    fun `a typed steady cell is the one written, and reset brings the suggestion back`(@TempDir directory: Path) {
        open(directory.toFile(), openDraft = true).use { fixture ->
            val draft = assertNotNull(fixture.drafts.draftOf(fixture.draftCar())).binFile
            val vm = fixture.vm("handoff-typed-steady")
            vm.load()
            val suggested = vm.uiState.value.steadyMap!!
            // Row 3000 rpm and below is not the lowest: its last ratio is open. Type it closed.
            fun typed() = suggested.zAxis.map { it.copyOf() }.toTypedArray().also { it[5][11] = 95.0 }.asMap(suggested)
            vm.editSteadyMap(typed())
            vm.resetSteadyEdits()
            assertContentEquals(suggested.zAxis[5], vm.uiState.value.steadyMap!!.zAxis[5])
            // A typed cell of the lowest row that reaches PSPVDKUG is counted, not refused.
            vm.editSteadyMap(suggested.zAxis.map { it.copyOf() }.toTypedArray().also { it[0][0] = 100.0 }.asMap(suggested))
            assertEquals("Lowest rpm row reaches PSPVDKUG: 1", vm.uiState.value.lowestRowNote)
            vm.editSteadyMap(typed())
            assertNull(vm.uiState.value.lowestRowNote)
            assertEquals(BinWriteOutcome.Success, vm.write())

            // The XDF reads a cell as 0.003053 % per count: 95 is 31116.9 counts, stored as the nearest.
            assertEquals(31117, rows(draft, KFVPDKSE)[5][11])
            assertEquals(OPEN, rows(draft, KFVPDKSD)[5][11])
            vm.close()
        }
    }

    /** The steady map has no window: typing one recalculates the dynamic map only. */
    @Test
    fun `a typed steady cell stays while the window is typed`(@TempDir directory: Path) {
        open(directory.toFile(), openDraft = true).use { fixture ->
            val draft = assertNotNull(fixture.drafts.draftOf(fixture.draftCar())).binFile
            val vm = fixture.vm("handoff-typed-window")
            vm.load()
            val suggested = vm.uiState.value.steadyMap!!
            vm.editSteadyMap(suggested.zAxis.map { it.copyOf() }.toTypedArray().also { it[5][11] = 95.0 }.asMap(suggested))
            val dynamic = vm.uiState.value.outputMap!!
            vm.editCalculatedMap(dynamic.zAxis.map { it.copyOf() }.toTypedArray().also { it[5][11] = 96.0 }.asMap(dynamic))

            // An emptied field moves no window, so both typed cells stay.
            vm.updateWindow("")
            assertEquals(95.0, vm.uiState.value.steadyMap!!.zAxis[5][11])
            assertEquals(96.0, vm.uiState.value.outputMap!!.zAxis[5][11])

            vm.updateWindow("2.5")
            assertEquals(95.0, vm.uiState.value.steadyMap!!.zAxis[5][11])
            assertTrue(vm.uiState.value.isSteadyEdited)
            // The dynamic map is calculated anew for the new window.
            assertTrue(!vm.uiState.value.isOutputEdited)

            assertEquals(BinWriteOutcome.Success, vm.write())
            assertEquals(31117, rows(draft, KFVPDKSE)[5][11])
            vm.close()
        }
    }

    /**
     * A third map on the ratio axis is resampled by the write, so the band names it. Here WDKPMXN, a sloped curve of
     * 12 bytes at 0x10AC5, is given that axis in a copy of the definition.
     */
    @Test
    fun `the band names every map the write changes`(@TempDir directory: Path) {
        val xdf = directory.resolve("shared.xdf").toFile()
        val source = XDF.readText(Charsets.ISO_8859_1)
        val axis = source.indexOf("<title>WDKPMXN</title>").also { assertTrue(it > 0) }
        val from = source.indexOf("<EMBEDDEDDATA", axis)
        val to = source.indexOf("/>", from)
        assertTrue("0x10AB9" in source.substring(from, to), source.substring(from, to))
        val equation = source.indexOf("<MATH equation=\"", to)
        val equationEnd = source.indexOf('"', equation + "<MATH equation=\"".length)
        xdf.writeText(
            source.substring(0, from) +
                """<EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x12B42" mmedelementsizebits="16" mmedmajorstridebits="16" """ +
                source.substring(to, equation) + """<MATH equation="0.000061 * X""" + source.substring(equationEnd),
            Charsets.ISO_8859_1,
        )
        val fixture = TestCarFixture(root = directory.resolve("store").toFile(), dispatchers = dispatchers(), deleteRootOnClose = false)
        fixture.openCar(EcuPlatform.ME7, bin = BIN, xdf = xdf, openDraft = true)
        fixture.selectMaps()
        fixture.use {
            val draft = assertNotNull(it.drafts.draftOf(it.draftCar())).binFile
            val before = draft.readBytes()
            val vm = it.vm("handoff-third-map")
            vm.load()
            assertEquals(listOf("KFVPDKSD", "KFVPDKSE", "WDKPMXN"), vm.uiState.value.changedMaps)
            assertEquals(BinWriteOutcome.Success, vm.write())

            val after = draft.readBytes()
            val curve = 0x10AC5 until 0x10AC5 + 12
            assertTrue(curve.any { i -> before[i] != after[i] }, "WDKPMXN was not resampled")
            val written = listOf(curve, X_AXIS until X_AXIS + 24, KFVPDKSD until KFVPDKSD + 288, KFVPDKSE until KFVPDKSE + 288)
            val elsewhere = SweepOracles.nonChecksumChangedOffsets(before, after).filter { i -> written.none { i in it } }
            assertEquals(emptyList(), elsewhere.take(20))
            vm.close()
        }
    }

    /** These definitions do not name PSPVDKUG: the one typed for the car limits the agent as it does the page (#293). */
    @Test
    fun `the agent keeps both lowest rows below the car's typed PSPVDKUG`(@TempDir directory: Path) {
        val root = directory.toFile()
        val car = open(root).use { fixture ->
            fixture.settings.saveManualPspvdkug("0.88")
            assertNotNull(fixture.openCar)
        }
        MxTAgentEngine(root).use { engine ->
            fun call(tool: String, args: JsonObjectBuilder.() -> Unit): JsonObject =
                engine.callTool(tool, buildJsonObject(args)).also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$tool: $it") }
            call("mxt_project") { put("action", "open_car"); put("car_name", car.name) }
            val draft = File(call("mxt_project") { put("action", "create_draft") }["draft_bin"]!!.jsonPrimitive.content)
            call("mxt_logs") { put("action", "load"); putJsonArray("paths") { LOGS.forEach { add(it.absolutePath) } } }
            call("mxt_calibrate_me7") { put("calculator", "kfvpdksd"); put("apply_to_draft", true) }

            // 0.88 is 28836 counts, and a throttled cell stays one below.
            for (address in listOf(KFVPDKSD, KFVPDKSE)) {
                assertEquals(List(12) { 28835 }, rows(draft, address)[0], "map at 0x${address.toString(16)}")
            }
        }
    }

    @Test
    fun `the agent refuses a typed PSPVDKUG that is no pressure ratio below 1`(@TempDir directory: Path) {
        val root = directory.toFile()
        val car = open(root).use { fixture ->
            fixture.settings.saveManualPspvdkug("1.2")
            assertNotNull(fixture.openCar)
        }
        MxTAgentEngine(root).use { engine ->
            fun call(tool: String, args: JsonObjectBuilder.() -> Unit): JsonObject =
                engine.callTool(tool, buildJsonObject(args))
            call("mxt_project") { put("action", "open_car"); put("car_name", car.name) }
            val draft = File(call("mxt_project") { put("action", "create_draft") }["draft_bin"]!!.jsonPrimitive.content)
            val before = draft.readBytes()
            call("mxt_logs") { put("action", "load"); putJsonArray("paths") { LOGS.forEach { add(it.absolutePath) } } }
            val refused = call("mxt_calibrate_me7") { put("calculator", "kfvpdksd"); put("apply_to_draft", true) }

            assertEquals(false, refused["ok"]!!.jsonPrimitive.boolean, "$refused")
            assertTrue("PSPVDKUG" in refused.toString(), "$refused")
            assertContentEquals(before, draft.readBytes())
        }
    }

    @Test
    fun `the agent writes each map to its own table and keeps its window`(@TempDir directory: Path) {
        val root = directory.toFile()
        val car = open(root).use { assertNotNull(it.openCar) }
        MxTAgentEngine(root).use { engine ->
            fun call(tool: String, args: JsonObjectBuilder.() -> Unit): JsonObject =
                engine.callTool(tool, buildJsonObject(args)).also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$tool: $it") }
            fun calculate(window: Double?) = call("mxt_calibrate_me7") {
                put("calculator", "kfvpdksd")
                put("apply_to_draft", true)
                window?.let { put("window_s", it) }
            }
            call("mxt_project") { put("action", "open_car"); put("car_name", car.name) }
            val draft = File(call("mxt_project") { put("action", "create_draft") }["draft_bin"]!!.jsonPrimitive.content)
            call("mxt_logs") { put("action", "load"); putJsonArray("paths") { LOGS.forEach { add(it.absolutePath) } } }
            calculate(0.8)

            val steady = rows(draft, KFVPDKSE)
            val dynamic = rows(draft, KFVPDKSD)
            for (row in 2 until 12) {
                val firstOpen = (1 until 12).firstOrNull { NEW_X[it] > HELD[row] } ?: 12
                assertEquals(List(12) { if (it < firstOpen) THROTTLED else OPEN }, steady[row], "KFVPDKSE row $row")
            }
            assertTrue(dynamic != steady)
            assertEquals(0.8, ProjectStore(root).cars.value.single().draftHandoffWindowSeconds)

            // Without window_s the file's own window is used, and nothing moves.
            val again = calculate(null)
            assertEquals(0.8, again["window_s"]!!.jsonPrimitive.double)
            assertEquals(0, again["changed_maps"]!!.jsonArray.size)
        }
    }

    @Test
    fun `a refused write keeps no window`(@TempDir directory: Path) {
        open(directory.toFile(), openDraft = true).use { fixture ->
            val draft = assertNotNull(fixture.drafts.draftOf(fixture.draftCar())).binFile
            val vm = fixture.vm("handoff-refused")
            vm.load()
            vm.updateWindow("0.8")
            vm.requestWrite()
            assertNotNull(vm.uiState.value.pendingWrite)
            draft.writeBytes(ByteArray(16))
            assertTrue(vm.confirmWrite() is BinWriteOutcome.Error)
            assertNull(fixture.settings.loadHandoffWindowSeconds())
            vm.close()
        }
    }

    @Test
    fun `a discarded draft takes its window with it`(@TempDir directory: Path) {
        val root = directory.toFile()
        open(root).use { fixture ->
            val vm = fixture.vm("handoff-discard")
            vm.load()
            vm.updateWindow("0.8")
            assertEquals(BinWriteOutcome.Success, vm.write())
            fixture.drafts.discard(fixture.draftCar())
            vm.close()
        }
        reopen(root).use { fixture ->
            assertNull(fixture.settings.loadHandoffWindowSeconds())
            fixture.drafts.create(fixture.draftCar())
            fixture.drafts.open(fixture.draftCar())
            fixture.awaitDraftParsed()
            assertNull(fixture.settings.loadHandoffWindowSeconds())
            fixture.selectMaps()
            val vm = fixture.vm("handoff-next-draft")
            assertEquals("0.5", vm.uiState.value.windowText)
            vm.close()
        }
    }
}
