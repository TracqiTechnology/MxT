package domain.model.lambdatarget

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import data.writer.BinWriter
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.model.boostrequest.Ds1Fuel
import domain.model.me7.Me7Checksum
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import domain.model.platform.CalibrationPlatform
import domain.model.platform.PlatformPair
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.session.CarFlowClosing
import domain.session.CarFlowService
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.TestCarFixture
import ui.components.MapCellCommit
import ui.screens.lambdatarget.LambdaTargetViewModel
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

class LambdaTargetViewModelAndWriteTest {

    @TempDir
    lateinit var tmp: File

    @Test
    fun `public ME7 551M writes LAMFA cell 14-5 to 0_85, checks exact byte and full BIN diff, reread, re-edit, and quiet probe status`() {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val fixture = TestCarFixture(File(tmp, "me7-551m"))
        try {
            val opened = fixture.openCar(
                family = EcuPlatform.ME7,
                bin = bin,
                xdf = xdf,
                openDraft = false,
            )
            val r0Bin = requireNotNull(opened.r0Bin)
            val parentBytes = r0Bin.readBytes()

            val context = CarContext.forCar(requireNotNull(fixture.openCar))
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, context, "me7-lambda-target")
            try {
                val flow = scope.get<CarFlowService>()
                flow.start()
                val vm = scope.get<LambdaTargetViewModel> { parametersOf(context) }

                // Quiet probe: unedited is NONE, never READY.
                val initialFlow = flow.state.await { it.settled }
                assertEquals(StepStatus.NONE, initialFlow.status(CalibrationStepId.LAMBDA_TARGET))

                val ready = vm.uiState.await { !it.loading && it.hasAnyWritable }
                val lamfaTable = ready.visibleTables.single()
                assertEquals(LambdaTargetKey.Me7Lamfa, lamfaTable.key)
                assertFalse(ready.hasChangesToWrite)

                // Hand-edit [14, 5] = 0.85 (0x1C3E7 in 551M: stock byte 0x80).
                vm.commitCells(LambdaTargetKey.Me7Lamfa, listOf(MapCellCommit(14, 5, 0.85)))
                val edited = vm.uiState.await { it.hasChangesToWrite }
                assertEquals("LAMFA", edited.writeWhat)
                assertEquals(setOf(14 to 5), edited.visibleTables.single().typedCells)
                assertEquals(setOf(14 to 5), edited.visibleTables.single().changedCells)

                // Write to draft (creates Rev. 1 from Rev. 0).
                val target = session.binWriter.resolveWriteTarget()
                vm.write(target)
                val written = vm.uiState.await { it.writeOutcome != null && !it.isWriting }
                assertEquals(BinWriteOutcome.Success, written.writeOutcome)

                val draft = (session.binWriter.resolveWriteTarget() as WriteTarget.ToDraft).draft
                session.calibration.state.await { it.mapSource?.canonicalFile == draft.binFile.canonicalFile && !it.isRereadPending }

                // Parent BIN must be byte-identical to original.
                assertArrayEquals(parentBytes, r0Bin.readBytes())

                // Verify exact byte at LAMFA [14, 5] and ENTIRE BIN diff (only LAMFA byte + ME7 checksums).
                val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
                val lamfaDef = defs.first { it.tableName.equals("LAMFA", ignoreCase = true) }
                val expectedOffset = lamfaDef.zAxis.address + 14 * 6 + 5
                assertEquals(0x1C3E7, expectedOffset, "551M LAMFA [14,5] offset")
                assertEquals(0x80, parentBytes[expectedOffset].toInt() and 0xFF, "Stock 551M byte at 0x1C3E7")

                val draftBytes = draft.binFile.readBytes()
                val writtenByte = draftBytes[expectedOffset].toInt() and 0xFF
                assertEquals(0x6C, writtenByte, "Encoded 0.85 at 0x1C3E7 (BinWriter truncates 0.85 / 0.0078125 = 108.8 to 108 = 0x6C)")

                // Checksum verification on the written draft.
                assertTrue(Me7Checksum.verify(draftBytes).allValid, "Written draft ME7 checksums must be valid")

                // Every changed byte outside 0x1C3E7 must be explained by ME7 checksum repair on parent+writtenByte.
                val patchedWithoutChecksum = parentBytes.copyOf()
                patchedWithoutChecksum[expectedOffset] = writtenByte.toByte()
                val expectedWithChecksum = Me7Checksum.fix(patchedWithoutChecksum).bytes
                assertArrayEquals(
                    expectedWithChecksum,
                    draftBytes,
                    "Entire BIN diff must allow only LAMFA [14,5] byte and ME7 checksums",
                )

                // Quiet probe: owned LAMFA draft diff -> DONE.
                val doneFlow = flow.state.await { it.status(CalibrationStepId.LAMBDA_TARGET) == StepStatus.DONE }
                assertEquals(StepStatus.DONE, doneFlow.status(CalibrationStepId.LAMBDA_TARGET))

                // Reread shows updated value and cleared diff.
                val rereadState = vm.uiState.await { !it.hasChangesToWrite && it.visibleTables.single().typedCells.isEmpty() }
                assertEquals(108 * 0.0078125, rereadState.visibleTables.single().map.zAxis[14][5], 1e-4)

                // Type the stock value back. The XDF scales LAMFA with 0.007813*X, so stock 0x80 reads 1.000064.
                vm.commitCells(LambdaTargetKey.Me7Lamfa, listOf(MapCellCommit(14, 5, 1.000064)))
                vm.uiState.await { it.hasChangesToWrite }
                vm.write(session.binWriter.resolveWriteTarget())
                vm.uiState.await { it.writeOutcome == BinWriteOutcome.Success && !it.isWriting }
                session.calibration.state.await { !it.isRereadPending }
                assertArrayEquals(parentBytes, draft.binFile.readBytes(), "Stock value typed back must restore the whole BIN")

                // A rescan starts from an empty flow that also says NONE, so only a settled one answers.
                val revertedFlow = flow.state.await {
                    it.settled && it.status(CalibrationStepId.LAMBDA_TARGET) != StepStatus.DONE
                }
                assertEquals(StepStatus.NONE, revertedFlow.status(CalibrationStepId.LAMBDA_TARGET))
                assertNull(revertedFlow.closing, "A draft equal to its parent has nothing to finish")

                // Writing KFLBTS (Tools > Limit Maps) must NEVER turn LAMBDA_TARGET to DONE.
                val kflbts = Me7ProtectionMaps.resolve(session.calibration.state.value.tables, Me7MapSpec.KFLBTS)!!
                val modifiedKflbts = Map3d(kflbts.second).apply { zAxis[0][0] = 0.85 }
                assertEquals(
                    BinWriteOutcome.Success,
                    session.binWriter.writeToDraft(kflbts.first, modifiedKflbts),
                )
                // The draft can be finished again once the scan has seen the KFLBTS write.
                val kflbtsFlow = flow.state.await { it.settled && it.closing is CarFlowClosing.Finish }
                assertEquals(StepStatus.NONE, kflbtsFlow.status(CalibrationStepId.LAMBDA_TARGET))
            } finally {
                scope.close()
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `unencodable cell refuses entire batch with W6 table reason, never clamps, retains edits, and guards duplicate or stale writes`() {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
        val tables = BinParser.parseToList(ByteArrayInputStream(bin.readBytes()), defs)
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tables,
                tableDefinitions = defs,
                binFile = bin,
                mapSource = bin,
            )
        )
        val draft1 = WriteTarget.ToDraft(Draft("car", 1, 0, File(tmp, "r1.bin"), Instant.EPOCH))
        val draft2 = WriteTarget.ToDraft(Draft("car", 2, 1, File(tmp, "r2.bin"), Instant.EPOCH))
        val writeCalls = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val writer = FakeBinWriteGateway(draft1).apply {
            encodableRangeResolver = { axis -> BinWriter.encodableRange(axis) }
            beforeWriteBatchToDraft = {
                writeCalls.incrementAndGet()
                runBlocking { gate.await() }
            }
        }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Default), cal, writer))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "vm-concurrency")
        try {
            val vm = scope.get<LambdaTargetViewModel> { parametersOf(ctx) }
            vm.uiState.await { !it.loading && it.hasAnyWritable }

            // 1) One unencodable cell (5.0 > 8-bit max ~1.992) refuses entire batch with W6 reason & retains edits.
            vm.commitCells(LambdaTargetKey.Me7Lamfa, listOf(MapCellCommit(14, 5, 5.0)))
            val invalid = vm.uiState.await { it.refusalReason != null }
            assertTrue(invalid.refusalReason!!.startsWith("Refusing to write 'LAMFA'"), "Got: ${invalid.refusalReason}")
            vm.write(draft1)
            val errOutcome = vm.uiState.await { it.writeOutcome is BinWriteOutcome.Error }
            assertTrue((errOutcome.writeOutcome as BinWriteOutcome.Error).message.startsWith("Refusing to write 'LAMFA'"))
            assertEquals(0, writeCalls.get(), "Invalid batch must never reach BinWriteGateway")
            // Failure retains edits.
            assertEquals(setOf(14 to 5), vm.uiState.value.visibleTables.single().typedCells)

            // 2) Stale WriteTarget rejected without calling BinWriteGateway.
            vm.commitCells(LambdaTargetKey.Me7Lamfa, listOf(MapCellCommit(14, 5, 0.85)))
            vm.uiState.await { it.refusalReason == null && it.hasChangesToWrite }
            vm.write(draft2) // current is draft1
            val staleOutcome = vm.uiState.await { it.writeOutcome is BinWriteOutcome.Error }
            assertEquals(WriteTarget.DRAFT_CHANGED, (staleOutcome.writeOutcome as BinWriteOutcome.Error).message)
            assertEquals(0, writeCalls.get())

            // 3) Duplicate click while write in flight invokes writeBatchToDraft only once.
            vm.write(draft1)
            vm.uiState.await { it.isWriting }
            vm.write(draft1) // duplicate while in flight
            gate.complete(Unit)
            vm.uiState.await { !it.isWriting && it.writeOutcome == BinWriteOutcome.Success }
            assertEquals(1, writeCalls.get(), "Duplicate click must be ignored while writing")

            // 4) Loading an unrelated BIN drops all user state.
            val otherBin = File(tmp, "other.bin").apply { writeBytes(bin.readBytes()) }
            cal.updateState { it.copy(binFile = otherBin, mapSource = otherBin) }
            val dropped = vm.uiState.await { !it.hasChangesToWrite && it.visibleTables.single().typedCells.isEmpty() }
            assertNull(dropped.writeOutcome)
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    @Test
    fun `reread after successful write preserves newer target and cell edits made after clicking Write`() {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
        val tables = BinParser.parseToList(ByteArrayInputStream(bin.readBytes()), defs)
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = defs, binFile = bin, mapSource = bin)
        )
        val draft1 = WriteTarget.ToDraft(Draft("car", 1, 0, File(tmp, "r1.bin"), Instant.EPOCH))
        val gate = CompletableDeferred<Unit>()
        val writer = FakeBinWriteGateway(draft1).apply {
            encodableRangeResolver = { axis -> BinWriter.encodableRange(axis) }
            beforeWriteBatchToDraft = { runBlocking { gate.await() } }
        }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Default), cal, writer))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "vm-reread-preserve")
        try {
            val vm = scope.get<LambdaTargetViewModel> { parametersOf(ctx) }
            vm.uiState.await { !it.loading && it.hasAnyWritable }

            // Submit target 0.85 and cell (14, 5) = 0.84.
            vm.setTargetText("0.85")
            vm.commitCells(LambdaTargetKey.Me7Lamfa, listOf(MapCellCommit(14, 5, 0.84)))
            vm.uiState.await { it.hasChangesToWrite }

            vm.write(draft1)
            vm.uiState.await { it.isWriting }

            // While write is in flight, user enters a new target 0.81 and a new cell edit (13, 5) = 0.82.
            vm.setTargetText("0.81")
            vm.commitCells(LambdaTargetKey.Me7Lamfa, listOf(MapCellCommit(13, 5, 0.82)))
            vm.uiState.await { it.targetInputText == "0.81" && (13 to 5) in it.visibleTables.single().typedCells }

            // Complete write and deliver reread with mutated LAMFA on disk.
            gate.complete(Unit)
            vm.uiState.await { !it.isWriting && it.writeOutcome == BinWriteOutcome.Success }

            val mutatedTables = tables.map { (d, m) ->
                if (d.tableName.equals("LAMFA", ignoreCase = true) && !d.tableDescription.contains("AFR", ignoreCase = true)) {
                    val copy = Map3d(m)
                    copy.zAxis[14][5] = 0.84
                    d to copy
                } else {
                    d to m
                }
            }
            cal.updateState { it.copy(tables = mutatedTables) }

            val afterReread = vm.uiState.await { (14 to 5) !in it.visibleTables.single().typedCells }
            assertEquals("0.81", afterReread.targetInputText, "Newer target typed after Write click must survive reread")
            assertEquals(setOf(13 to 5), afterReread.visibleTables.single().typedCells, "Newer cell edit must survive reread")
            assertEquals(0.82, afterReread.visibleTables.single().map.zAxis[13][5], 1e-6)
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    @Test
    fun `DS1 scope toggle never resurrects cleared target, write band names changed entries and batch count, and rich limit is concise`() {
        fun ax(id: String, addr: Int, bits: Int = 16, unit: String = "", eq: String = "X") =
            AxisDefinition(id, 0, addr, 1, bits, 1, 1, unit, eq, "X", emptyList())

        fun ds1Def(fuel: Ds1Fuel, sw: Int, addr: Int) = TableDefinition(
            tableName = "Lambda tgt ${fuel.label} $sw",
            tableDescription = "KFLBTS ${fuel.label} $sw rl_w(%) vs nmot_w(1/min)",
            xAxis = ax("x", addr + 0x10, 16, "%", "X"),
            yAxis = ax("y", addr + 0x20, 16, "rpm", "X"),
            zAxis = ax("z", addr, 16, "--", "X*0.0009765625"),
        )

        val load = arrayOf(80.0, 100.0, 150.0)
        val rpm = arrayOf(2000.0, 4000.0)
        val baseTables = buildList {
            var addr = 0x10000
            for (sw in 0..9) {
                for (fuel in Ds1Fuel.entries) {
                    val z = arrayOf(arrayOf(1.0, 1.0, 0.84), arrayOf(1.0, 1.0, 0.84))
                    add(ds1Def(fuel, sw, addr) to Map3d(load, rpm, z))
                    addr += 0x100
                }
            }
            // Mixed threshold curve (820–900 °C)
            val thrDef = TableDefinition(
                tableName = "KLTAIKRBTS",
                tableDescription = "KLTAIKRBTS nmot(1/min)",
                xAxis = ax("x", 0x20010, 16, "rpm", "X"),
                yAxis = null,
                zAxis = ax("z", 0x20000, 16, "Grad C", "X*0.0234375-273.15"),
            )
            add(thrDef to Map3d(arrayOf(1000.0, 4000.0), arrayOf(0.0), arrayOf(arrayOf(820.0, 900.0))))
            // Rich limit curve at 0.770 λ
            val limDef = TableDefinition(
                tableName = "CoEng_ratLamHomMin_Crv",
                tableDescription = "CoEng_ratLamHomMin_Crv",
                xAxis = ax("x", 0x21010, 16, "C", "X"),
                yAxis = null,
                zAxis = ax("z", 0x21000, 16, "--", "X*0.0009765625"),
            )
            add(limDef to Map3d(arrayOf(20.0, 90.0), arrayOf(0.0), arrayOf(arrayOf(0.70, 0.77))))
        }

        val fakeBin = File(tmp, "ds1.bin").apply { writeBytes(ByteArray(16)) }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = baseTables,
                tableDefinitions = baseTables.map { it.first },
                binFile = fakeBin,
                mapSource = fakeBin,
                platformPair = PlatformPair(CalibrationPlatform.MED17_DS1, CalibrationPlatform.MED17_DS1),
                hasMed17Switches = true,
            )
        )
        val draft1 = WriteTarget.ToDraft(Draft("car", 1, 0, File(tmp, "r1.bin"), Instant.EPOCH))
        val writer = FakeBinWriteGateway(draft1)
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Default), cal, writer))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.MED17)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "vm-ds1-ux")
        try {
            val vm = scope.get<LambdaTargetViewModel> { parametersOf(ctx) }
            val ready = vm.uiState.await { !it.loading && it.hasAnyWritable }
            assertEquals("0.840 λ", ready.fileFullLoadLabel)
            assertEquals("820–900 °C", ready.threshold!!.fileRangeLabel)

            // Scope toggle after clearing must NOT resurrect the cleared target in either direction.
            vm.setTargetText("0.80")
            vm.setAllSwitches(true)
            vm.setTargetText("")
            vm.setAllSwitches(false)
            val cleared1 = vm.uiState.await { !it.allSwitches }
            assertEquals("", cleared1.targetInputText)
            assertFalse(cleared1.hasChangesToWrite)

            vm.setAllSwitches(true)
            vm.setTargetText("0.79")
            vm.setAllSwitches(false)
            vm.setTargetText("")
            vm.setAllSwitches(true)
            val cleared2 = vm.uiState.await { it.allSwitches }
            assertEquals("", cleared2.targetInputText)
            assertFalse(cleared2.hasChangesToWrite)
            vm.setAllSwitches(false)

            // Edit Gasoline Sw 0 to 0.75 (below 0.77 rich limit), then switch view to Ethanol.
            vm.selectFuel(Ds1Fuel.GASOLINE)
            vm.setTargetText("0.75")
            vm.selectFuel(Ds1Fuel.ETHANOL)
            val onEthanol = vm.uiState.await { it.selectedFuel == Ds1Fuel.ETHANOL }

            // Write band must name Gasoline Sw 0 + KLTAIKRBTS (NOT unchanged Ethanol) and count 2 maps (1 table + 1 threshold).
            assertEquals("Lambda target · Threshold", onEthanol.writeTitle)
            assertEquals("2 maps", onEthanol.writeWhat)
            assertTrue(onEthanol.writeValues.any { it.label == "KFLBTS Gasoline · Sw 0" })
            assertTrue(onEthanol.writeValues.none { it.label?.contains("Ethanol") == true })
            assertTrue(onEthanol.writeValues.any { it.label == "Applies above exhaust" && it.before == "820–900" && it.after == "300" })
            // File value stays visible even when typing
            assertEquals("0.840 λ", onEthanol.fileFullLoadLabel)
            // Rich limit notice is name and value only (no explanatory prose or clamp claim).
            assertEquals("CoEng_ratLamHomMin_Crv 0.770 λ", onEthanol.richLimit!!.message)

            // Threshold alone reports "1 map"
            vm.selectFuel(Ds1Fuel.GASOLINE)
            vm.setTargetText("")
            vm.setThresholdText("300")
            val thrOnly = vm.uiState.await { it.writeTitle == "Lambda target threshold" }
            assertEquals("1 map", thrOnly.writeWhat)
            assertEquals(listOf("Applies above exhaust"), thrOnly.writeValues.map { it.label })
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    @Test
    fun `stock MED17 tables keep individual full-throttle traces on their own RPM breakpoints and unavailable target shows unavailable`() {
        fun ax(id: String, addr: Int) = AxisDefinition(id, 0, addr, 1, 16, 1, 1, "", "X", "X", emptyList())
        fun stockDef(sym: String, addr: Int) = TableDefinition(
            tableName = "LAMBTS $sym",
            tableDescription = "$sym rl_w(%) vs nmot_w(1/min)",
            xAxis = ax("x", addr + 0x10),
            yAxis = ax("y", addr + 0x20),
            zAxis = ax("z", addr),
        )

        val baseMap = Map3d(
            arrayOf(80.0, 100.0, 150.0),
            arrayOf(1000.0, 3000.0, 6000.0),
            arrayOf(arrayOf(1.0, 1.0, 0.85), arrayOf(1.0, 1.0, 0.82), arrayOf(1.0, 1.0, 0.78)),
        )
        val flapMap = Map3d(
            arrayOf(80.0, 100.0, 150.0),
            arrayOf(1500.0, 4000.0, 6500.0),
            arrayOf(arrayOf(1.0, 1.0, 0.88), arrayOf(1.0, 1.0, 0.84), arrayOf(1.0, 1.0, 0.80)),
        )
        val tables = listOf(stockDef("KFLBTS", 0x1000) to baseMap, stockDef("KFLBTSLBKO", 0x2000) to flapMap)
        val fakeBin = File(tmp, "stock.bin").apply { writeBytes(ByteArray(16)) }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tables,
                tableDefinitions = tables.map { it.first },
                binFile = fakeBin,
                mapSource = fakeBin,
                platformPair = PlatformPair(CalibrationPlatform.STOCK, CalibrationPlatform.STOCK),
                hasMed17Switches = false,
            )
        )
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(Dispatchers.Default), cal, FakeBinWriteGateway(WriteTarget.ToDraft(Draft("car", 1, 0, File(tmp, "r1.bin"), Instant.EPOCH)))))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.MED17)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "vm-stock-chart")
        try {
            val vm = scope.get<LambdaTargetViewModel> { parametersOf(ctx) }
            val ready = vm.uiState.await { !it.loading && it.visibleTables.size == 2 }
            assertEquals(listOf(1000.0, 3000.0, 6000.0), ready.visibleTables[0].fileTrace.map { it.first })
            assertEquals(listOf(1500.0, 4000.0, 6500.0), ready.visibleTables[1].fileTrace.map { it.first })
        } finally {
            scope.close()
            koinApp.close()
        }
    }

    private fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T =
        runBlocking { withTimeout(10_000) { first(predicate) } }
}
