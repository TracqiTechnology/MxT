package di

import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.DraftCar
import domain.model.me7.Me7Checksum
import domain.port.BinWriteOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.screens.fueltrim.FuelTrimViewModel
import ui.screens.krkte.KrkteViewModel
import ui.screens.torquetiming.TorqueTimingViewModel
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import ui.screens.vemodel.VeModelViewModel
import ui.screens.ldrpid.LdrpidViewModel

/**
 * Issue #449: a write names the target its question was asked about. When the draft changes
 * while the question is open — either replaced from another parent with the same revision number
 * and file path, or finished and followed by a new draft — confirming the question writes nothing
 * and reports the draft-changed refusal.
 *
 * Hand-derived expected bytes on 551M (`8D0907551M-20190711.xdf` + `8D0907551M-0002.bin`):
 * - KRKTE at `0x1C2BC`, 16-bit u16 LSB first, `0.000111 * X`:
 *   stock `xxd -s 0x1c2bc -l 2` = `70 03` (0x0370 = 880 = 0.09768 ms/%).
 *   For 550.0 cc/min (defaults: airDensity=1.2929, disp=2.6976, cyl=6, gasDensity=0.7, afr=14.7):
 *   KRKTE = (1.2929 * (2.6976/6)) / (100 * 14.7 * (550 * 0.7 / 60000)) = 0.061626063 ms/%
 *   raw = round(0.061626063 / 0.000111) = 555 = 0x022B -> LSB bytes `2B 02`.
 * - KFMIOP RPM axis element 12 at `0x12B1C`, 16-bit u16 LSB first, `0.25 * X`:
 *   stock `xxd -s 0x12b1c -l 2` = `20 4E` (20000 = 5000 rpm);
 *   edited 5200 rpm = 20800 = 0x5140 -> LSB bytes `40 51`.
 */
class WriteQuestionTargetTest {

    companion object {
        private const val DRAFT_CHANGED =
            "The draft changed while the question was open. Nothing was written."

        private val ME7_BIN = File("example/me7/bin/8D0907551M-0002.bin")
        private val ME7_XDF = File("example/me7/xdf/8D0907551M-20190711.xdf")

        private const val KRKTE_OFFSET = 0x1C2BCL
        private val KRKTE_STOCK_BYTES = byteArrayOf(0x70, 0x03)
        // MBox 2.7 L / 6, air 1.2929, fuel density 0.7, AFR 14.7 and 550 cc/min yield
        // approximately 0.06168 ms/%. The XDF resolution is 0.000111, so the raw word rounds to 556 (0x022C).
        private val KRKTE_550CC_BYTES = byteArrayOf(0x2C, 0x02)

        private const val KFMIOP_RPM12_OFFSET = 0x12B1CL
        private val KFMIOP_RPM12_STOCK_BYTES = byteArrayOf(0x20, 0x4E)
        private val KFMIOP_RPM12_5200_BYTES = byteArrayOf(0x40, 0x51)
    }

    private fun readBytesAt(file: File, offset: Long, count: Int): ByteArray =
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            ByteArray(count).also { raf.readFully(it) }
        }

    private fun copyPublicMe7(tmp: File): Pair<File, File> {
        assertTrue(ME7_BIN.isFile, "ME7 stock BIN not found: ${ME7_BIN.absolutePath}")
        assertTrue(ME7_XDF.isFile, "ME7 XDF not found: ${ME7_XDF.absolutePath}")
        val bin = ME7_BIN.copyTo(File(tmp, "551m_stock.bin"), overwrite = true)
        val xdf = ME7_XDF.copyTo(File(tmp, "551m.xdf"), overwrite = true)
        return bin to xdf
    }

    // ── KRKTE (single map) ────────────────────────────────────────────────

    @Test
    fun `KRKTE yes refuses when draft is discarded and recreated from another parent with same number and file`(
        @TempDir tmp: File,
    ) {
        val (bin, xdf) = copyPublicMe7(tmp)
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = true)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
            val r0Bytes = fixture.store.revisionBin(opened.car.id, 0).readBytes()

            // Finish Rev. 1, then open draft Rev. 2 from Rev. 1
            fixture.drafts.finish(car, "Rev 1")
            val rev2From1 = fixture.openDraft()
            assertEquals(2, rev2From1.number)
            assertEquals(1, rev2From1.parent)

            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "krkte-case1")
            val vm = scope.get<KrkteViewModel> { parametersOf(ctx) }
            try {
                vm.updateFuelInjectorSize("550.0")
                vm.requestSingleWrite()
                assertNotNull(vm.uiState.value.pendingWrite)

                // Replace Rev. 2 from Rev. 1 with Rev. 2 from Rev. 0 (same number, same draft/R2.bin)
                fixture.drafts.discard(car)
                val rev2From0 = fixture.openDraft(fromParent = 0)
                assertEquals(2, rev2From0.number)
                assertEquals(0, rev2From0.parent)
                assertEquals(rev2From1.binFile, rev2From0.binFile)

                val outcome = vm.confirmWrite()
                assertEquals(BinWriteOutcome.Error(DRAFT_CHANGED), outcome)
                assertEquals(BinWriteOutcome.Error(DRAFT_CHANGED), vm.uiState.value.writeOutcome)
                assertContentEquals(r0Bytes, rev2From0.binFile.readBytes())
                assertContentEquals(KRKTE_STOCK_BYTES, readBytesAt(rev2From0.binFile, KRKTE_OFFSET, 2))
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `KRKTE yes refuses when draft is finished and a new draft is opened`(@TempDir tmp: File) {
        val (bin, xdf) = copyPublicMe7(tmp)
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = true)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))

            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "krkte-case2")
            val vm = scope.get<KrkteViewModel> { parametersOf(ctx) }
            try {
                vm.updateFuelInjectorSize("550.0")
                vm.requestSingleWrite()
                assertNotNull(vm.uiState.value.pendingWrite)

                fixture.drafts.finish(car, "Rev 1")
                val rev1Bytes = fixture.store.revisionBin(opened.car.id, 1).readBytes()
                val rev2 = fixture.openDraft()
                assertEquals(2, rev2.number)

                val outcome = vm.confirmWrite()
                assertEquals(BinWriteOutcome.Error(DRAFT_CHANGED), outcome)
                assertEquals(BinWriteOutcome.Error(DRAFT_CHANGED), vm.uiState.value.writeOutcome)
                assertContentEquals(rev1Bytes, rev2.binFile.readBytes())
                assertContentEquals(rev1Bytes, fixture.store.revisionBin(opened.car.id, 1).readBytes())
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `KRKTE control writes hand-derived bytes when draft is unchanged`(@TempDir tmp: File) {
        val (bin, xdf) = copyPublicMe7(tmp)
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = true)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val draftBin = opened.draft!!.binFile
            assertContentEquals(KRKTE_STOCK_BYTES, readBytesAt(draftBin, KRKTE_OFFSET, 2))

            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "krkte-ctrl")
            val vm = scope.get<KrkteViewModel> { parametersOf(ctx) }
            try {
                vm.updateFuelInjectorSize("550.0")
                vm.requestSingleWrite()
                assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
                assertContentEquals(KRKTE_550CC_BYTES, readBytesAt(draftBin, KRKTE_OFFSET, 2))
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `KRKTE writes KVB at operating flow in the same draft batch`(@TempDir tmp: File) {
        val (bin, xdf) = copyPublicMe7(tmp)
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = true)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val draft = opened.draft!!.binFile
            val stock = draft.readBytes()

            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "krkte-kvb")
            val vm = scope.get<KrkteViewModel> { parametersOf(ctx) }
            try {
                // sqrt(4 / 2.56) = 1.25; 468 rated gives exactly 585 at the rail.
                vm.updateFuelInjectorSize("468")
                vm.updateRatedPressureBar("2.56")
                vm.updateOperatingPressureBar("4")
                vm.setUsePressureAdjustment(true)
                vm.updateOffsetPercent(0.1f)
                vm.requestSingleWrite()
                assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
                // KVB is an unsigned byte at 0x1A4D7 with 3.046875 cm³/min per count.
                assertEquals(192, readBytesAt(draft, 0x1A4D7, 1).single().toUByte().toInt())
                // 585 cc/min gives 522.43 counts, with the +0.1% KRKTE offset 522.95: 523 = 0x020B.
                assertContentEquals(byteArrayOf(0x0B, 0x02), readBytesAt(draft, KRKTE_OFFSET, 2))
                val written = draft.readBytes()
                val checksumSlots = Me7Checksum.checksumByteRanges(stock)
                assertTrue(Me7Checksum.verify(written).allValid)
                val calibrationDiff = stock.indices.filter { address ->
                    stock[address] != written[address] && checksumSlots.none { address in it }
                }
                assertEquals(listOf(0x1A4D7, 0x1C2BC, 0x1C2BD), calibrationDiff)
                fixture.awaitCalibrationState { it.readCommit > 0 && !it.isRereadPending }
                assertTrue(!vm.hasChangeToWrite(vm.uiState.value))
                vm.requestSingleWrite()
                vm.confirmWrite()
                assertContentEquals(written, draft.readBytes())
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    // ── Torque & Timing (batch) ───────────────────────────────────────────

    private fun editKfmiopRpm12To5200(vm: TorqueTimingViewModel) {
        val kfmiop = requireNotNull(vm.kfmiop) { "Expected KFMIOP child VM" }
        val output = requireNotNull(kfmiop.uiState.value.normalizedKfmiop) { "Expected normalized KFMIOP" }
        val editedY = output.yAxis.copyOf()
        assertEquals(5000.0, editedY[12], 1e-6)
        editedY[12] = 5200.0
        kfmiop.updateEditedYAxis(arrayOf(editedY))
    }

    @Test
    fun `Torque and Timing yes refuses when draft is replaced from another parent with same number and file`(
        @TempDir tmp: File,
    ) {
        val (bin, xdf) = copyPublicMe7(tmp)
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = true)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
            val r0Bytes = fixture.store.revisionBin(opened.car.id, 0).readBytes()

            fixture.drafts.finish(car, "Rev 1")
            val rev2From1 = fixture.openDraft()
            assertEquals(2, rev2From1.number)
            assertEquals(1, rev2From1.parent)

            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "tt-case1")
            val vm = scope.get<TorqueTimingViewModel> { parametersOf(ctx) }
            try {
                editKfmiopRpm12To5200(vm)
                vm.requestWrite()
                assertNotNull(vm.uiState.value.pendingWrite)

                fixture.drafts.discard(car)
                val rev2From0 = fixture.openDraft(fromParent = 0)
                assertEquals(2, rev2From0.number)
                assertEquals(0, rev2From0.parent)
                assertEquals(rev2From1.binFile, rev2From0.binFile)

                val outcome = vm.confirmWrite()
                assertEquals(BinWriteOutcome.Error(DRAFT_CHANGED), outcome)
                assertEquals(BinWriteOutcome.Error(DRAFT_CHANGED), vm.uiState.value.writeOutcome)
                assertContentEquals(r0Bytes, rev2From0.binFile.readBytes())
                assertContentEquals(KFMIOP_RPM12_STOCK_BYTES, readBytesAt(rev2From0.binFile, KFMIOP_RPM12_OFFSET, 2))
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `Torque and Timing yes refuses when draft is finished and a new draft is opened`(@TempDir tmp: File) {
        val (bin, xdf) = copyPublicMe7(tmp)
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = true)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))

            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "tt-case2")
            val vm = scope.get<TorqueTimingViewModel> { parametersOf(ctx) }
            try {
                editKfmiopRpm12To5200(vm)
                vm.requestWrite()
                assertNotNull(vm.uiState.value.pendingWrite)

                fixture.drafts.finish(car, "Rev 1")
                val rev1Bytes = fixture.store.revisionBin(opened.car.id, 1).readBytes()
                val rev2 = fixture.openDraft()
                assertEquals(2, rev2.number)

                val outcome = vm.confirmWrite()
                assertEquals(BinWriteOutcome.Error(DRAFT_CHANGED), outcome)
                assertEquals(BinWriteOutcome.Error(DRAFT_CHANGED), vm.uiState.value.writeOutcome)
                assertContentEquals(rev1Bytes, rev2.binFile.readBytes())
                assertContentEquals(rev1Bytes, fixture.store.revisionBin(opened.car.id, 1).readBytes())
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `Torque and Timing control writes hand-derived bytes when draft is unchanged`(@TempDir tmp: File) {
        val (bin, xdf) = copyPublicMe7(tmp)
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = true)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val draftBin = opened.draft!!.binFile
            assertContentEquals(KFMIOP_RPM12_STOCK_BYTES, readBytesAt(draftBin, KFMIOP_RPM12_OFFSET, 2))

            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "tt-ctrl")
            val vm = scope.get<TorqueTimingViewModel> { parametersOf(ctx) }
            try {
                editKfmiopRpm12To5200(vm)
                vm.requestWrite()
                assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
                assertContentEquals(KFMIOP_RPM12_5200_BYTES, readBytesAt(draftBin, KFMIOP_RPM12_OFFSET, 2))
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    // ── Fuel Trim (MED17, private data) ───────────────────────────────────

    private fun prepareMed17FuelTrim(
        fixture: TestCarFixture,
        carId: String,
        e5Log: File,
        scopeId: String,
        logRevision: Int,
    ): Pair<org.koin.core.scope.Scope, FuelTrimViewModel> {
        val ctx = CarContext.forPlatform(EcuPlatform.MED17)
        val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, scopeId)
        val vm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }
        vm.syncToolContext(
            carId = carId,
            logSignature = "404e-e5-r$logRevision",
            logFiles = listOf(e5Log),
            logRevisions = setOf(logRevision),
            hasLogs = true,
            writeTarget = fixture.binWriter.resolveWriteTarget(),
        )
        vm.loadFiles(listOf(e5Log))
        vm.updateTrimThresholdText("1.0")
        assertTrue(vm.applySettingsFromInputs())
        assertNotNull(vm.uiState.value.diagnosticResult, "Fuel Trim proposal must be built")
        return scope to vm
    }

    @Test
    @RequiresPrivateTestData
    fun `Fuel Trim refuses when draft is replaced from another parent with same number and file`(@TempDir tmp: File) {
        val stock404E = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
            .copyTo(File(tmp, "404e_stock.bin"), overwrite = true)
        val xdf404E = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
            .copyTo(File(tmp, "404e.xdf"), overwrite = true)
        val e5Log = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")

        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = stock404E,
                xdf = xdf404E,
                profileName = "Audi RS3 / TTRS 2.5 TFSI (DAZA) — MED17.1.62",
                openDraft = true,
            )
            val car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
            val r0Bytes = fixture.store.revisionBin(opened.car.id, 0).readBytes()

            fixture.drafts.finish(car, "Rev 1")
            val rev2From1 = fixture.openDraft()
            assertEquals(2, rev2From1.number)
            assertEquals(1, rev2From1.parent)

            val (scope, vm) = prepareMed17FuelTrim(fixture, opened.car.id, e5Log, "ft-case1", logRevision = 1)
            try {
                // Replace Rev. 2 from Rev. 1 with Rev. 2 from Rev. 0 (same number and file path)
                fixture.drafts.discard(car)
                val rev2From0 = fixture.openDraft(fromParent = 0)
                assertEquals(2, rev2From0.number)
                assertEquals(0, rev2From0.parent)
                assertEquals(rev2From1.binFile, rev2From0.binFile)

                vm.executeBulkApply()
                assertEquals(BinWriteOutcome.Error(DRAFT_CHANGED), vm.uiState.value.writeOutcome)
                assertContentEquals(r0Bytes, rev2From0.binFile.readBytes())
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `Fuel Trim refuses when draft is finished and a new draft is opened`(@TempDir tmp: File) {
        val stock404E = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
            .copyTo(File(tmp, "404e_stock.bin"), overwrite = true)
        val xdf404E = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
            .copyTo(File(tmp, "404e.xdf"), overwrite = true)
        val e5Log = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")

        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = stock404E,
                xdf = xdf404E,
                profileName = "Audi RS3 / TTRS 2.5 TFSI (DAZA) — MED17.1.62",
                openDraft = true,
            )
            val car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))

            val (scope, vm) = prepareMed17FuelTrim(fixture, opened.car.id, e5Log, "ft-case2", logRevision = 0)
            try {
                fixture.drafts.finish(car, "Rev 1")
                val rev1Bytes = fixture.store.revisionBin(opened.car.id, 1).readBytes()
                val rev2 = fixture.openDraft()
                assertEquals(2, rev2.number)

                vm.executeBulkApply()
                assertEquals(BinWriteOutcome.Error(DRAFT_CHANGED), vm.uiState.value.writeOutcome)
                assertContentEquals(rev1Bytes, rev2.binFile.readBytes())
                assertContentEquals(rev1Bytes, fixture.store.revisionBin(opened.car.id, 1).readBytes())
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `Fuel Trim control writes when draft is unchanged`(@TempDir tmp: File) {
        val stock404E = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
            .copyTo(File(tmp, "404e_stock.bin"), overwrite = true)
        val xdf404E = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
            .copyTo(File(tmp, "404e.xdf"), overwrite = true)
        val e5Log = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")

        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = stock404E,
                xdf = xdf404E,
                profileName = "Audi RS3 / TTRS 2.5 TFSI (DAZA) — MED17.1.62",
                openDraft = true,
            )
            val draftBin = opened.draft!!.binFile
            val beforeBytes = draftBin.readBytes()

            val (scope, vm) = prepareMed17FuelTrim(fixture, opened.car.id, e5Log, "ft-ctrl", logRevision = 0)
            try {
                vm.executeBulkApply()
                assertIs<BinWriteOutcome.Success>(vm.uiState.value.writeOutcome)
                assertTrue(!beforeBytes.contentEquals(draftBin.readBytes()), "Draft BIN must be updated")
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    // ── VE Model and Boost Control ─────────────────────────────────────────

    /**
     * Asks a page to write from a public WOT log, finishes the draft and opens the next one, and answers yes: neither
     * revision changes, or it is discarded and opened again. Before that, saying no writes nothing into the draft asked about.
     */
    private fun <VM : Any> assertPageWritesOnlyItsOwnDraft(
        tmp: File,
        viewModel: (org.koin.core.scope.Scope, CarContext) -> VM,
        read: (VM, File) -> Unit,
        ask: (VM) -> Unit,
        asked: (VM) -> Boolean,
        no: (VM) -> Unit,
        yes: (VM) -> BinWriteOutcome?,
        close: (VM) -> Unit,
    ) {
        val (bin, xdf) = copyPublicMe7(tmp)
        val log = File("example/me7/logs/me7/log_typical_20180722_131032.csv")
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = false)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
            val draft = fixture.openDraft()
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "page-question")
            val vm = viewModel(scope, ctx)
            try {
                read(vm, log)
                val before = draft.binFile.readBytes()
                ask(vm)
                assertTrue(asked(vm), "the page asks before it writes")
                no(vm)
                assertTrue(!asked(vm), "no leaves no question")
                assertContentEquals(before, draft.binFile.readBytes(), "no writes nothing")

                ask(vm)
                assertTrue(asked(vm), "the page asks again")
                // Discarded and opened again: the same number from the same parent is still another draft.
                fixture.drafts.discard(car)
                val again = fixture.openDraft()
                assertEquals(draft.number, again.number)
                assertEquals(draft.parent, again.parent)
                val recreated = again.binFile.readBytes()
                val answer = yes(vm)
                assertTrue(answer == null || answer == BinWriteOutcome.Error(DRAFT_CHANGED), "$answer")
                assertContentEquals(recreated, again.binFile.readBytes(), "the draft opened again")

                read(vm, log)
                ask(vm)
                assertTrue(asked(vm), "the page asks about the draft opened again")
                fixture.drafts.finish(car, "Rev 1")
                val finished = fixture.store.revisionBin(opened.car.id, 1)
                val untouched = finished.readBytes()
                val next = fixture.openDraft()
                assertEquals(2, next.number)

                // A page that dropped its question when the draft changed answers nothing; one that kept it refuses.
                val outcome = yes(vm)
                assertTrue(outcome == null || outcome == BinWriteOutcome.Error(DRAFT_CHANGED), "$outcome")
                assertContentEquals(untouched, next.binFile.readBytes(), "Rev. 2")
                assertContentEquals(untouched, finished.readBytes(), "Rev. 1")
            } finally {
                close(vm)
                scope.close()
            }
        }
    }

    @Test
    fun `VE Model writes nothing on no, or on a yes to a draft that was replaced`(@TempDir tmp: File) =
        assertPageWritesOnlyItsOwnDraft<VeModelViewModel>(
            tmp,
            viewModel = { scope, ctx -> scope.get { parametersOf(ctx) } },
            read = { vm, log -> vm.onToolLogsChanged("sig", listOf(log), "1 log", hasLogs = true) },
            ask = { it.requestWrite() },
            asked = { it.uiState.value.pendingWrite != null },
            no = { it.dismissWrite() },
            yes = { it.confirmWrite() },
            close = { it.close() },
        )

    @Test
    fun `Boost Control writes nothing on no, or on a yes to a draft that was replaced`(@TempDir tmp: File) =
        assertPageWritesOnlyItsOwnDraft<LdrpidViewModel>(
            tmp,
            viewModel = { scope, ctx -> scope.get { parametersOf(ctx) } },
            read = { vm, log -> vm.onToolLogsChanged("sig", listOf(log), "1 log", hasLogs = true) },
            ask = { it.requestWrite() },
            asked = { it.uiState.value.pendingWrite != null },
            no = { it.dismissWrite() },
            yes = { it.confirmWrite() },
            close = { it.close() },
        )
}
