package ui.screens.drivetrain

import data.adapter.WriteCommitObservable
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.DraftCar
import data.project.draft.WriteTarget
import di.MxTKoin
import domain.model.drivetrain.AsrMode
import domain.port.BinWriteOutcome
import domain.session.CarSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.core.scope.Scope
import replay.SweepOracles
import support.TestCarFixture
import ui.screens.enginespeed.SettingsViewModel
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Drivetrain ViewModels over a real car store: draft entries, tyre metadata, log scaling, and ancestor restore. */
class DrivetrainViewModelTest {

    @TempDir
    lateinit var root: File

    private val stockBytes = File("example/me7/bin/8D0907551M-0002.bin").readBytes()
    private val xdf2017Source = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")

    private class CarHandle(
        val fixture: TestCarFixture,
        val scope: Scope,
        val context: CarContext,
        val draftCar: DraftCar,
        val picked: File,
    ) {
        val session = scope.get<CarSession> { parametersOf(context) }
        fun speedLimit() = scope.get<SpeedLimitViewModel> { parametersOf(context) }
        fun wheelsGears() = scope.get<WheelsGearsViewModel> { parametersOf(context) }
        fun traction() = scope.get<TractionViewModel> { parametersOf(context) }
        fun draft() = assertNotNull(fixture.drafts.draftOf(draftCar))
        fun draftChanges() = fixture.drafts.changedMaps(
            draftCar,
            fixture.calibration.state.value.allTableDefinitions,
        ).orEmpty()
    }

    private fun withCar(
        bytes: ByteArray = stockBytes,
        xdfSource: File = xdf2017Source,
        storeDir: File = File(root, "store"),
        block: CarHandle.() -> Unit,
    ) {
        val picked = File(root, "picked-${System.nanoTime()}.bin").apply { writeBytes(bytes) }
        val xdf = xdfSource.copyTo(File(root, "def-${System.nanoTime()}.xdf"))
        TestCarFixture.unconfined(storeDir).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = picked, xdf = xdf)
            fixture.controller.openRevision(0)
            val r0 = assertNotNull(opened.r0Bin)
            fixture.awaitCalibrationState { it.mapSource == r0 && it.tables.isNotEmpty() }
            val context = CarContext.forCar(assertNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context, "drivetrain")
            try {
                CarHandle(
                    fixture,
                    scope,
                    context,
                    DraftCar(opened.car.id, fixture.store.carDir(opened.car.id)),
                    picked,
                ).block()
                assertContentEquals(bytes, r0.readBytes(), "Rev. 0 is never written")
                assertContentEquals(bytes, picked.readBytes(), "The picked file is never written")
            } finally {
                scope.close()
            }
        }
    }

    private fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T =
        runBlocking { withTimeout(20_000) { first(predicate) } }

    private fun <E : Any, V : Any> SettingsViewModel<E, V>.ready() =
        state.await { !it.loading && !it.busy && it.view != null }

    private fun <E : Any, V : Any> CarHandle.write(
        page: SettingsViewModel<E, V>,
        trigger: (WriteTarget) -> Unit = page::write,
    ) {
        val commits = session.binWriter.commitCount.value
        val asked = page.state.await { it.canWrite && !it.busy }.target
        trigger(asked)
        val done = page.state.await { it.outcome != null && !it.busy }
        assertEquals(BinWriteOutcome.Success, done.outcome)
        assertEquals(commits + 1, session.binWriter.commitCount.value)
        session.calibration.state.await { it.mapSource == draft().binFile && !it.isRereadPending }
        page.state.await { !it.loading && !it.busy && it.changes.isEmpty() }
    }

    private fun changes(before: ByteArray, after: ByteArray) =
        SweepOracles.nonChecksumChangedOffsets(before, after)
            .associateWith { "%02X".format(after[it].toInt() and 0xFF) }

    private fun expect(before: ByteArray, vararg regions: Pair<Int, String>) = regions.flatMap { (offset, hex) ->
        hex.split(" ").mapIndexed { index, byte -> offset + index to byte }
    }.filter { (offset, byte) -> before[offset].toInt() and 0xFF != byte.toInt(16) }.toMap()

    @Test
    fun `Speed Limit Off writes FF FF, names one draft entry, and refuses invalid or stale writes`() = withCar {
        val page = speedLimit()
        page.ready()
        assertNull(fixture.drafts.draftOf(draftCar))

        page.enabled(false)
        assertEquals(listOf("VMAXNB"), page.state.await { it.changes.isNotEmpty() }.changes)
        write(page)

        assertEquals(expect(stockBytes, 0x1E4C4 to "FF FF"), changes(stockBytes, draft().binFile.readBytes()))
        assertEquals(listOf("Speed limit: VMAXNB"), draftChanges())
        assertFalse(page.state.value.view!!.plan.on)

        // Turning back On and typing 280 writes FE 8B (round(280 / 0.007813) = 35838)
        page.enabled(true)
        page.speed(280.0)
        write(page)
        assertEquals(expect(stockBytes, 0x1E4C4 to "FE 8B"), changes(stockBytes, draft().binFile.readBytes()))

        // Unencodable value is refused and retains edit without writing
        val beforeBad = draft().binFile.readBytes()
        page.speed(999.0)
        val refused = page.state.await { it.reason != null }
        assertTrue("VMAXNB" in refused.reason!!)
        assertFalse(refused.canWrite)
        assertEquals(999.0, refused.edits.speedKmh)
        assertContentEquals(beforeBad, draft().binFile.readBytes())
    }

    @Test
    fun `Wheels tyre metadata remembers baseline without writing, promotes on AIMVM readback, survives discard and reopen, and isolates cars`() {
        val storeDir = File(root, "tyre-store")
        var carId = ""
        withCar(storeDir = storeDir) {
            carId = context.carId!!
            val page = wheelsGears()
            page.ready()

            // Explicit baseline remembered in car.json without writing a BIN!
            page.fileTyre("225/45 R17")
            assertNull(fixture.drafts.draftOf(draftCar))
            assertEquals("225/45 R17", session.settings.hardware.value.fileTyreByAimvm["4.131"])

            // Fitted tyre scales AIMVM, writes AB 0F, and promotes "4.011" -> "245/40 R18" on readback!
            page.fittedTyre("245/40 R18")
            assertEquals(listOf("AIMVM"), page.state.await { it.changes.isNotEmpty() }.changes)
            write(page, trigger = page::submitWrite)

            assertEquals(expect(stockBytes, 0x12A56 to "AB 0F"), changes(stockBytes, draft().binFile.readBytes()))
            assertEquals(listOf("Wheels & gears: AIMVM"), draftChanges())
            assertEquals("225/45 R17", session.settings.hardware.value.fileTyreByAimvm["4.131"])
            assertEquals("245/40 R18", session.settings.hardware.value.fileTyreByAimvm["4.011"])
            assertEquals("245/40 R18", page.state.value.view!!.plan.fileTyreText)

            // Discarding the draft returns to Rev. 0 (4.131) -> baseline "225/45 R17" is restored!
            fixture.drafts.discard(draftCar)
            fixture.controller.openRevision(0)
            session.calibration.state.await { it.mapSource == fixture.store.revisionBin(carId, 0) && !it.isRereadPending }
            page.state.await { !it.loading && it.view?.plan?.fileAimvm == 4.131 }
            assertEquals("225/45 R17", page.state.value.view!!.plan.fileTyreText)

            // Second car is completely isolated (no tyre carried over from car 1).
            val otherBin = File(root, "other.bin").apply { writeBytes(stockBytes) }
            val other = fixture.openCar(family = EcuPlatform.ME7, bin = otherBin, xdf = xdf2017Source, carName = "Other S4")
            assertTrue(other.car.setup.hardware.fileTyreByAimvm.isEmpty())
        }

        // Reopen store from disk: saved baseline persists!
        TestCarFixture.unconfined(storeDir, deleteRootOnClose = false).use { reopened ->
            val car = assertNotNull(reopened.store.cars.value.firstOrNull { it.id == carId })
            assertEquals("225/45 R17", car.setup.hardware.fileTyreByAimvm["4.131"])
            // Strip fileTyreByAimvm from car.json cleanly (preserving valid JSON) to prove legacy cars open cleanly.
            val carJson = File(reopened.store.carDir(carId), "car.json")
            val stripped = carJson.readText()
                .replace(Regex(""",\s*"fileTyreByAimvm"\s*:\s*\{[^}]*\}"""), "")
                .replace(Regex(""""fileTyreByAimvm"\s*:\s*\{[^}]*\}\s*,?"""), "")
            carJson.writeText(stripped)
        }
        TestCarFixture.unconfined(storeDir, deleteRootOnClose = false).use { legacyStore ->
            val legacy = assertNotNull(legacyStore.store.cars.value.firstOrNull { it.id == carId })
            assertTrue(legacy.setup.hardware.fileTyreByAimvm.isEmpty())
        }
    }

    @Test
    fun `the fitted tyre is kept when the page reads the new draft before the first write is counted`() = withCar {
        val page = wheelsGears()
        page.ready()
        page.fileTyre("225/45 R17")
        page.fittedTyre("245/40 R18")
        page.state.await { it.changes.isNotEmpty() }

        val counted = session.binWriter.commitCount.value
        var readBeforeCounted = false
        (session.binWriter as WriteCommitObservable).addWriteCommitListener {
            page.state.await { it.target is WriteTarget.ToDraft && !it.loading }
            readBeforeCounted = session.binWriter.commitCount.value == counted
        }
        write(page, trigger = page::submitWrite)

        assertTrue(readBeforeCounted, "the page read the draft while its first write was not counted yet")
        assertEquals("245/40 R18", session.settings.hardware.value.fileTyreByAimvm["4.011"])
        assertEquals("245/40 R18", page.state.value.view!!.plan.fileTyreText)

        // So the next tyre needs only its own size: 245/40 R18 back to 225/45 R17.
        page.fittedTyre("225/45 R17")
        assertEquals(listOf("AIMVM"), page.state.await { it.changes.isNotEmpty() }.changes)
    }

    @Test
    fun `Wheels reports failed metadata save separately without repeating or undoing the committed BIN write`() = withCar {
        val page = wheelsGears()
        page.ready()
        page.fileTyre("225/45 R17")
        page.fittedTyre("245/40 R18")

        // Make car directory read-only right after BIN write? Make car.json read-only so updateHardware fails!
        // Note: Draft BIN lives under drafts/, while car.json is inside carDir.
        val carDir = fixture.store.carDir(context.carId!!)
        val carJson = File(carDir, "car.json")
        // Create draft first so draft creation doesn't need to touch car.json during BIN write.
        fixture.openDraft()
        session.calibration.state.await { it.mapSource == draft().binFile && !it.isRereadPending }
        page.ready()
        page.fittedTyre("245/40 R18")
        val asked = page.state.await { it.canWrite && !it.busy }.target
        val commitsBefore = session.binWriter.commitCount.value

        // Block car.json replacement portably (macOS/Linux/Windows) with a non-empty directory at car.json.
        val savedCarJson = carJson.readBytes()
        assertTrue(carJson.delete())
        assertTrue(carJson.mkdirs())
        File(carJson, "keep").writeText("x")
        try {
            page.submitWrite(asked)
            val done = page.state.await { it.outcome != null && !it.busy }
            assertEquals(BinWriteOutcome.Success, done.outcome)
            assertEquals(commitsBefore + 1, session.binWriter.commitCount.value)
            session.calibration.state.await { it.mapSource == draft().binFile && !it.isRereadPending }
            page.state.await { !it.loading && it.view?.metadataError != null }

            assertNotNull(page.state.value.view?.metadataError)
            assertEquals(expect(stockBytes, 0x12A56 to "AB 0F"), changes(stockBytes, draft().binFile.readBytes()))
            assertEquals(commitsBefore + 1, session.binWriter.commitCount.value, "Must not repeat BIN write")
        } finally {
            carJson.deleteRecursively()
            carJson.writeBytes(savedCarJson)
        }
    }

    @Test
    fun `Wheels loads real ME7 log via LogSessionRepository and counts unreadable logs and unassigned history`() = withCar {
        val page = wheelsGears()
        page.ready()
        val realLog = File("example/me7/logs/me7/log_typical_20180722_131032.csv")
        val brokenLog = File(root, "missing.csv")
        val carId = context.carId!!

        val stored = listOf(
            StoredLog(carId, RevisionLogStore.UNASSIGNED_REVISION, realLog, LogOrigin.IMPORTED, realLog.name, null, "sha1", LogFacts(LogKind.ME7LOGGER_CSV)),
            StoredLog(carId, 0, brokenLog, LogOrigin.IMPORTED, brokenLog.name, null, "sha2", LogFacts(LogKind.ME7LOGGER_CSV)),
        )
        page.setLogs("sig-1", stored)
        val loaded = page.state.await { !it.loading && it.view != null && !it.view!!.logsLoading && it.view!!.plan.detection.endpointCount == 5344 }
        assertEquals(1, loaded.view!!.logErrorCount)
        assertEquals(1, loaded.view!!.unscaledHistoryCount)
        assertEquals(132.035, loaded.view!!.plan.detection.logged[0]!!, 0.001)
    }

    @Test
    fun `a gear threshold write keeps the fitted tyre typed before the file's tyre is known`() = withCar {
        val page = wheelsGears()
        page.ready()
        page.fittedTyre("245/40 R18")
        page.threshold("NVQUOT1O", 200.0)
        assertEquals(listOf("NVQUOT1O"), page.state.await { it.changes.isNotEmpty() }.changes)
        write(page, trigger = page::submitWrite)

        assertEquals("245/40 R18", page.state.value.view!!.plan.fittedTyreText)
        assertTrue(session.settings.hardware.value.fileTyreByAimvm.isEmpty())

        // The file's tyre completes the pair: 225/45 R17 over 245/40 R18 is 4.131 -> 4.011 (0x0FAB).
        val before = draft().binFile.readBytes()
        page.fileTyre("225/45 R17")
        assertEquals(listOf("AIMVM"), page.state.await { it.changes.isNotEmpty() }.changes)
        write(page, trigger = page::submitWrite)
        assertEquals(expect(before, 0x12A56 to "AB 0F"), changes(before, draft().binFile.readBytes()))
    }

    @Test
    fun `logs that finish loading after a write leave its outcome shown`() = withCar {
        val page = wheelsGears()
        page.ready()
        val realLog = File("example/me7/logs/me7/log_typical_20180722_131032.csv")
        assertTrue(realLog.isFile, "Missing example log $realLog")
        fun loadLogs(signature: String) = run {
            page.setLogs(
                signature,
                listOf(StoredLog(context.carId!!, 0, realLog, LogOrigin.IMPORTED, realLog.name, null, "sha1", LogFacts(LogKind.ME7LOGGER_CSV))),
            )
            page.state.await { it.view?.logsLoading == false && it.view!!.plan.detection.endpointCount == 5344 }
        }

        // Refused: the write was asked for a draft that is not the one open now.
        page.threshold("NVQUOT1O", 200.0)
        page.state.await { it.canWrite && !it.busy }
        page.submitWrite(WriteTarget.Refused("The draft shown before"))
        val refusal = BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED)
        assertEquals<BinWriteOutcome?>(refusal, page.state.value.outcome)
        assertEquals<BinWriteOutcome?>(refusal, loadLogs("after-refusal").outcome)
        assertNull(fixture.drafts.draftOf(draftCar))

        page.resetThresholds()
        page.threshold("NVQUOT1O", 200.0)
        write(page, trigger = page::submitWrite)
        assertEquals<BinWriteOutcome?>(BinWriteOutcome.Success, loadLogs("after-write").outcome)
    }

    @Test
    fun `logs that move the gear bands after a write take its success off the band`() = withCar {
        val page = wheelsGears()
        page.ready()
        page.threshold("NVQUOT1O", 200.0)
        write(page, trigger = page::submitWrite)
        assertEquals<BinWriteOutcome?>(BinWriteOutcome.Success, page.state.value.outcome)

        // Six steady quotients. The third, 54, lies above the 50 at which the file's third gear band ends.
        val log = File(root, "third-gear-outside.csv").apply {
            var time = 0
            val rows = listOf(130, 72, 54, 36, 29, 24).flatMap { quotient ->
                List(25) { "${time++ / 20.0},${quotient * 60},60" } + "${time++ / 20.0},800,0"
            }
            writeText("TimeStamp,nmot,vfzg_w\n" + rows.joinToString("\n") + "\n")
        }
        page.setLogs(
            "imported-after-the-write",
            listOf(StoredLog(context.carId!!, 0, log, LogOrigin.IMPORTED, log.name, null, "sha1", LogFacts(LogKind.ME7LOGGER_CSV))),
        )
        val proposed = page.state.await { it.canWrite && it.view?.logsLoading == false }
        assertTrue(proposed.changes.any { it.startsWith("NVQUOT") }, proposed.changes.toString())
        assertNull(proposed.outcome, "The new thresholds are not written yet")
    }

    @Test
    fun `Wheels scales mixed compatible revisions on pulses and counts incompatible or unassigned history`() {
        // Add synthetic CWGGVFZG = 0x00 (pulses) to the 20170411 XDF at 0x1F000 (which is 0x00 or zeroed in BIN copy).
        val bytes = stockBytes.copyOf().apply { this[0x1F000] = 0x00 }
        val xdfWithCw = File(root, "xdf-cwggvfzg.xdf").apply {
            writeText(
                xdf2017Source.readText(Charsets.ISO_8859_1).replaceFirst(
                    "<XDFCONSTANT",
                    """<XDFCONSTANT uniqueid="0x99"><title>CWGGVFZG</title><EMBEDDEDDATA mmedaddress="0x1F000" mmedelementsizebits="8" /><MATH equation="X"><VAR id="X" /></MATH></XDFCONSTANT><XDFCONSTANT""",
                ),
                Charsets.ISO_8859_1,
            )
        }
        withCar(bytes = bytes, xdfSource = xdfWithCw) {
            val page = wheelsGears()
            page.ready()

            // Create Rev. 1 with AIMVM = 4.011 (225/45 R17 -> 245/40 R18), then finish Rev. 1.
            page.fileTyre("225/45 R17")
            page.fittedTyre("245/40 R18")
            write(page, trigger = page::submitWrite)
            fixture.drafts.finish(draftCar, "245/40 R18")
            fixture.controller.openRevision(1)
            val r1Bin = fixture.store.revisionBin(context.carId!!, 1)
            session.calibration.state.await { it.mapSource == r1Bin && !it.isRereadPending }

            // Write two synthetic logs: Rev. 0 (AIMVM=4.131, quotient=50 -> scaled to 4.011 -> 50*4.011/4.131 = 48.5476)
            // and Rev. 1 (AIMVM=4.011, quotient=35 -> scaled by 1.0 -> 35.0), plus an unassigned log (quotient=28 -> fallback 4.011 -> 28.0).
            fun csvLog(name: String, q: Double): File = File(root, name).apply {
                val header = "TimeStamp,nmot,vfzg_w\n"
                val rows = (1..30).joinToString("\n") { i -> "${i * 0.05},${q * 40.0},40.0" }
                writeText(header + rows + "\n")
            }
            val carId = context.carId!!
            val logR0 = csvLog("r0.csv", 50.0)
            val logR1 = csvLog("r1.csv", 35.0)
            val logUnassigned = csvLog("unassigned.csv", 28.0)
            val stored = listOf(
                StoredLog(carId, 0, logR0, LogOrigin.IMPORTED, logR0.name, null, "s0", LogFacts(LogKind.ME7LOGGER_CSV)),
                StoredLog(carId, 1, logR1, LogOrigin.IMPORTED, logR1.name, null, "s1", LogFacts(LogKind.ME7LOGGER_CSV)),
                StoredLog(carId, RevisionLogStore.UNASSIGNED_REVISION, logUnassigned, LogOrigin.IMPORTED, logUnassigned.name, null, "su", LogFacts(LogKind.ME7LOGGER_CSV)),
            )

            val page2 = wheelsGears()
            page2.ready()
            page2.setLogs("mixed-revs", stored)
            val loaded = page2.state.await { !it.loading && it.view != null && !it.view!!.logsLoading && it.view!!.plan.detection.endpointCount == 75 }
            assertEquals(1, loaded.view!!.unscaledHistoryCount, "Unassigned log must count as fallback history")
            assertEquals(50.0 * 4.011 / 4.131, loaded.view!!.plan.detection.logged[2]!!, 0.01)
            assertEquals(35.0, loaded.view!!.plan.detection.logged[3]!!, 0.01)
            assertEquals(28.0, loaded.view!!.plan.detection.logged[4]!!, 0.01)
        }
    }

    @Test
    fun `Traction restores topped KLDMASRL and braking constants from newest valid ancestor skipping topped and damaged revisions`() = withCar {
        val page = traction()
        page.ready()

        // Rev. 1: turn on Ignition only and Left-foot braking, then finish Rev. 1
        page.asr(AsrMode.IGNITION_ONLY)
        page.leftFootBraking(true)
        write(page)
        assertEquals(
            expect(stockBytes, 0x11585 to "06", 0x1158E to "FF FF FF FF FF", 0x109D3 to "FF", 0x109EB to "FF"),
            changes(stockBytes, draft().binFile.readBytes()),
        )
        assertEquals(listOf("Traction: CWMSRCAN, KLDMASRL, NWPMBBR, VWPMBBR"), draftChanges())

        fixture.drafts.finish(draftCar, "Ignition only + LFB")
        fixture.controller.openRevision(1)
        val r1Bin = fixture.store.revisionBin(context.carId!!, 1)
        session.calibration.state.await { it.mapSource == r1Bin && !it.isRereadPending }

        // Rev. 2: toggle MSR off while still Ignition only + LFB (so Rev. 2 is ALSO topped!), finish Rev. 2
        val page2 = traction()
        page2.ready()
        page2.msr(false)
        write(page2)
        fixture.drafts.finish(draftCar, "MSR off")
        fixture.controller.openRevision(2)
        val r2Bin = fixture.store.revisionBin(context.carId!!, 2)
        session.calibration.state.await { it.mapSource == r2Bin && !it.isRereadPending }

        // Corrupt Rev. 1 BIN so ancestor walker must skip both Rev. 2 (still topped) and Rev. 1 (damaged) -> finds Rev. 0!
        r1Bin.setWritable(true)
        r1Bin.writeBytes(ByteArray(16))

        val page3 = traction()
        page3.ready()
        assertEquals(AsrMode.IGNITION_ONLY, page3.state.value.view!!.plan.file.asr)
        assertTrue(page3.state.value.view!!.plan.file.leftFootBraking)
        assertEquals(0, page3.state.value.view!!.restore.kldmasrlFrom)
        assertEquals(0, page3.state.value.view!!.restore.nwpmbbrFrom)
        assertEquals(0, page3.state.value.view!!.restore.vwpmbbrFrom)

        page3.asr(AsrMode.ON)
        page3.leftFootBraking(false)
        write(page3)
        // KLDMASRL, NWPMBBR, VWPMBBR are stock again; only CWMSRCAN keeps MSR off (0x03)!
        assertEquals(expect(stockBytes, 0x11585 to "03"), changes(stockBytes, draft().binFile.readBytes()))
    }

    @Test
    fun `Traction restores each curve from its nearest compatible untopped ancestor`() = withCar {
        val carId = context.carId!!
        fun open(number: Int) {
            fixture.controller.openRevision(number)
            val file = fixture.store.revisionBin(carId, number)
            session.calibration.state.await { it.mapSource == file && !it.isRereadPending }
        }

        val first = traction()
        first.ready()
        first.asr(AsrMode.IGNITION_ONLY)
        write(first)
        fixture.drafts.finish(draftCar, "Ignition only")
        open(1)

        val second = traction()
        second.ready()
        second.msr(false)
        write(second)
        fixture.drafts.finish(draftCar, "MSR off")
        open(2)

        val third = traction()
        third.ready()
        third.msr(true)
        write(third)

        // Model an external edit to the draft before it becomes the next read-only revision.
        val externallyEdited = draft().binFile
        externallyEdited.writeBytes(externallyEdited.readBytes().apply { fill(0xFF.toByte(), 0x19C14, 0x19C18) })
        fixture.drafts.finish(draftCar, "Imported Off")

        // Rev. 1's newer NASNOTKL has the stock axis. Rev. 2's untopped curve has a different axis.
        // Both still have topped KLDMASRL, which has to come separately from Rev. 0.
        val r1 = fixture.store.revisionBin(carId, 1)
        assertTrue(r1.setWritable(true))
        r1.writeBytes(r1.readBytes().apply { byteArrayOf(0x41, 0x7D, 0x18, 0x17).copyInto(this, 0x19C14) })
        val r2 = fixture.store.revisionBin(carId, 2)
        assertTrue(r2.setWritable(true))
        r2.writeBytes(r2.readBytes().apply { this[0x19C10] = (this[0x19C10] + 1).toByte() })
        val r3 = fixture.store.revisionBin(carId, 3)
        open(3)

        val page = traction()
        val view = page.ready().view!!
        assertEquals(AsrMode.OFF, view.plan.file.asr)
        assertEquals(1, view.restore.nasnotklFrom)
        assertEquals(0, view.restore.kldmasrlFrom)
        val before = r3.readBytes()
        page.asr(AsrMode.ON)
        write(page)
        assertEquals(
            expect(before, 0x11585 to "02", 0x1158E to "00 00 00 00 00", 0x19C14 to "41 7D 18 17"),
            changes(before, draft().binFile.readBytes()),
        )
        assertEquals(AsrMode.ON, page.state.value.view!!.plan.file.asr)
    }

    @Test
    fun `Traction with existing ASR Off requires complete manual curves and stores encodable NASNOTKL rpm`() {
        val offStock = stockBytes.copyOf().apply {
            this[0x11585] = 0x06.toByte()
            fill(0xFF.toByte(), 0x1158E, 0x11593)
            fill(0xFF.toByte(), 0x19C14, 0x19C18)
        }
        withCar(bytes = offStock) {
            val page = traction()
            page.ready()
            assertEquals(AsrMode.OFF, page.state.value.view!!.plan.file.asr)

            page.asr(AsrMode.ON)
            val missing = page.state.await { it.reason != null }
            val missingPlan = missing.view!!.plan
            assertEquals(listOf("KLDMASRL", "NASNOTKL"), missingPlan.missingRestores)
            assertTrue(missingPlan.needsManualKldmasrl && missingPlan.needsManualNasnotkl)
            assertTrue(missingPlan.values.isEmpty())
            assertFalse(missing.canWrite)

            page.kldmasrl((0..4).associateWith { 0.0 })
            page.nasnotkl(mapOf(0 to 2600.0, 1 to 5000.0, 2 to 960.0))
            val partial = page.state.await {
                it.view?.plan?.missingRestores == listOf("NASNOTKL") && it.edits.nasnotkl.size == 3
            }
            assertFalse(partial.canWrite)
            assertTrue(partial.view!!.plan.values.isEmpty())
            assertNull(fixture.drafts.draftOf(draftCar))

            page.nasnotkl(mapOf(3 to 10240.0))
            val invalid = page.state.await {
                it.reason?.contains("NASNOTKL:") == true && it.edits.nasnotkl[3] == 10240.0
            }
            assertFalse(invalid.canWrite)
            assertNull(fixture.drafts.draftOf(draftCar))

            page.nasnotkl(mapOf(3 to 920.0))
            val complete = page.state.await { it.edits.nasnotkl[3] == 920.0 && (it.canWrite || it.reason?.contains("2550 rpm limit") == true) }
            assertNull(complete.reason)
            write(page)
            assertEquals(
                expect(offStock, 0x11585 to "02", 0x1158E to "00 00 00 00 00", 0x19C14 to "41 7D 18 17"),
                changes(offStock, draft().binFile.readBytes()),
            )
            assertEquals(AsrMode.ON, page.state.value.view!!.plan.file.asr)
        }
    }

    @Test
    fun `ASR Off picked while turning ASR On stays pending after the On write`() {
        val offStock = stockBytes.copyOf().apply {
            this[0x11585] = 0x06.toByte()
            fill(0xFF.toByte(), 0x1158E, 0x11593)
            fill(0xFF.toByte(), 0x19C14, 0x19C18)
        }
        withCar(bytes = offStock) {
            val page = traction()
            page.ready()
            page.asr(AsrMode.ON)
            page.kldmasrl((0..4).associateWith { 0.0 })
            page.nasnotkl(mapOf(0 to 2520.0, 1 to 1040.0, 2 to 960.0, 3 to 920.0))
            val ready = page.state.await { it.canWrite }
            val commits = session.binWriter.commitCount.value

            val clicker = CoroutineScope(Dispatchers.Unconfined).launch {
                page.state.first { it.busy }
                page.asr(AsrMode.OFF)
            }
            page.write(ready.target)
            session.calibration.state.await {
                val written = fixture.drafts.draftOf(draftCar)?.binFile
                written != null && it.mapSource == written && !it.isRereadPending
            }
            val reread = page.state.await { !it.busy && !it.loading && it.view?.plan?.file?.asr == AsrMode.ON }
            clicker.cancel()

            assertEquals(commits + 1, session.binWriter.commitCount.value)
            assertEquals(AsrMode.ON, reread.view!!.plan.file.asr)
            assertEquals(AsrMode.OFF, reread.view!!.plan.asr)
            val validated = page.state.await { it.canWrite || it.reason != null }
            assertNull(validated.reason)
            assertTrue(validated.canWrite)
            assertEquals(listOf("CWMSRCAN", "KLDMASRL", "NASNOTKL"), validated.changes)
            assertEquals(
                expect(offStock, 0x11585 to "02", 0x1158E to "00 00 00 00 00", 0x19C14 to "3F 1A 18 17"),
                changes(offStock, draft().binFile.readBytes()),
            )
        }
    }

    @Test
    fun `reread drops unavailable Ignition only`() {
        val ignitionStock = stockBytes.copyOf().apply { this[0x11585] = 0x06.toByte() }
        val title = "<title>KLDMASRL</title>"
        val definition = xdf2017Source.readText(Charsets.ISO_8859_1)
        assertEquals(2, definition.split(title).size)
        val withoutCurve = File(root, "no-kldmasrl.xdf").apply {
            writeText(definition.replace(title, "<title>UNUSED</title>"), Charsets.ISO_8859_1)
        }
        withCar(bytes = ignitionStock, xdfSource = withoutCurve) {
            val page = traction()
            assertEquals(AsrMode.IGNITION_ONLY, page.ready().view!!.plan.file.asr)
            page.asr(AsrMode.ON)
            val ready = page.state.await { it.canWrite }
            val commits = session.binWriter.commitCount.value

            val clicker = CoroutineScope(Dispatchers.Unconfined).launch {
                page.state.first { it.busy }
                page.asr(AsrMode.IGNITION_ONLY)
            }
            page.write(ready.target)
            session.calibration.state.await {
                val written = fixture.drafts.draftOf(draftCar)?.binFile
                written != null && it.mapSource == written && !it.isRereadPending
            }
            val reread = page.state.await {
                !it.busy && !it.loading && it.view?.plan?.file?.asr == AsrMode.ON && it.changes.isEmpty()
            }
            clicker.cancel()

            assertEquals(commits + 1, session.binWriter.commitCount.value)
            assertEquals(AsrMode.ON, reread.view!!.plan.asr)
            assertNull(reread.edits.asr)
            assertTrue(reread.changes.isEmpty())
            assertNull(reread.reason)
            assertFalse(reread.canWrite)
            assertEquals(mapOf(0x11585 to "02"), changes(ignitionStock, draft().binFile.readBytes()))
        }
    }
}
