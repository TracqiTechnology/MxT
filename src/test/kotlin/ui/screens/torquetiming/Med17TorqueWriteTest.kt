package ui.screens.torquetiming

import agent.MxTAgentEngine
import data.model.EcuPlatform
import data.project.CarContext
import di.MxTKoin
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import ui.screens.torquetiming.pedal.PedalViewModel
import domain.model.range.RangeQuantity
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.session.CarFlowService
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import replay.BinPair
import replay.BinSweepPairs
import replay.RawXdf
import replay.RealCars
import replay.SweepOracles
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.screens.torquetiming.med17.Med17TorqueTick
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RequiresPrivateTestData
class Med17TorqueWriteTest {
    private val cases = BinSweepPairs.all.filter { it.platform == "MED17" }
    private val stock = cases.first { it.quick }
    private val ds1 = cases.first { it.xdfPath == stock.xdfPath && "OTS" in it.label }
    private val stockFull by lazy { RealCars.corpus.single { RealCars.isBig(it) && it.label.substringBefore(",") == stock.label } }

    @Test
    fun `stock and DS1 on their DS1 definitions open with no write or monitor tick`(@TempDir dir: File) {
        for ((index, pair) in listOf(stock, ds1).withIndex()) {
            withPage(File(dir, "case-$index"), pair) { _, vm, flow, _ ->
                assertNull(vm.uiState.value.med17?.monitor, "case $index")
                assertFalse(vm.uiState.value.batchSummary.canWrite)
                assertTrue(TorqueTimingPill.KFZWOP !in vm.uiState.value.visibleLeadingPills)
                assertEquals(StepStatus.NONE, runBlocking { withTimeout(30_000) {
                    flow.state.first { it.settled }.status(TORQUE_TIMING)
                } })
            }
        }
    }

    @Test
    fun `a Max Load write updates the held pedal maps and both monitor maxima in one batch`(@TempDir dir: File) {
        val oracle = RawXdf(PrivateTestData.file(stock.xdfPath))
        withPage(dir, stock) { fixture, vm, flow, bin ->
            val before = bin.readBytes()
            val iop = oracle.bosch("KFMIOP")
            val normalization = oracle.bosch("MDNORM")
            val fileMd = normalization.z.values(before).single().single()
            val fileLoad = iop.otherAxis(before).values(before).flatten().last()
            val targetMd = fileMd + 12 * normalization.z.oneCount(before)
            val requested = fileLoad * targetMd / fileMd - 0.125
            vm.updateMed17MaxLoad(requested.toString())
            val state = vm.uiState.value
            assertTrue(state.batchSummary.canWrite, state.batchSummary.refusal)
            assertTrue(state.batchSummary.labels.containsAll(listOf("KFMIOP", "KFMIRL", "MDNORM × 3", "Pedal maps × 10")))
            assertEquals(true, state.med17?.monitor)
            assertTrue("KFMIW_UM" in assertNotNull(state.med17?.followers).missing, "the absent monitor optimum is named")

            vm.setMed17TorqueTick(Med17TorqueTick.MONITOR, false)
            val unticked = assertNotNull(vm.uiState.value.med17?.followers)
            val pedal = assertNotNull(unticked.fullPedal)
            val maximum = assertNotNull(unticked.monitorMaximum)
            assertTrue(pedal.after > pedal.before)
            assertEquals(maximum.before, maximum.after)
            vm.setMed17TorqueTick(Med17TorqueTick.MONITOR, true)

            val read = fixture.calibration.state.value.readCommit
            vm.requestWrite()
            val plan = assertNotNull(vm.uiState.value.pendingWrite).plan.buildBatch()
            val outcome = vm.confirmWrite()
            assertEquals(BinWriteOutcome.Success, outcome)
            fixture.awaitCalibrationState { it.readCommit > read && !it.isRereadPending }
            val after = bin.readBytes()

            for (symbol in listOf("MDNORM", "MoF_trqNorm_C", "MoX_trqNorm_C")) {
                assertTrue(abs(targetMd - oracle.bosch(symbol).z.values(after).single().single()) < 1e-6, "$symbol readback")
            }
            val factor = targetMd / fileMd
            val scaled = oracle.tables.filter { table ->
                val text = "${table.name} ${table.description}"
                Regex("""\b(?:AccPed_trqEng\w*_MAP|AccPed_tqEngDO_MAP|MoF_trqEngAPP_1_MAP|MoX_trqEngAPP_MAP|Mo[F|X]_trqEngAPPMax_C)\b""")
                    .containsMatchIn(text)
            }.distinctBy { it.z.address }
            assertEquals(14, scaled.size)
            for (table in scaled) assertScaled(table, before, after, factor)
            val offset = oracle.bosch("MoX_trqOfs_MAP")
            assertScaled(offset, before, after, factor, offset.z.largest())
            val addresses = plan.flatMap { (definition, _) ->
                val listed = oracle.tables.filter { it.z.address == definition.zAxis.address }
                    .flatMap { listOfNotNull(it.x?.bytes, it.y?.bytes, it.z.bytes) }
                // The writer also takes market copies discovered beside a listed ignition map.
                listed.ifEmpty { SweepOracles.ownedRanges(definition) }
            }
            val changed = SweepOracles.nonChecksumChangedOffsets(before, after)
            assertTrue(changed.isNotEmpty())
            assertTrue(changed.all { address -> addresses.any { address in it } }, "changed bytes outside the proposed tables")
            assertContentEquals(before, checkNotNull(fixture.openCar).let { fixture.store.revisionBin(it.id, 0).readBytes() })
            assertFalse(vm.uiState.value.batchSummary.canWrite)
            assertEquals(false, vm.uiState.value.med17?.ignition)
            assertEquals(false, vm.uiState.value.med17?.lambda)
            assertNull(vm.uiState.value.med17?.monitor)
            assertEquals(StepStatus.DONE, runBlocking { withTimeout(30_000) {
                flow.state.first { it.settled && it.status(TORQUE_TIMING) == StepStatus.DONE }.status(TORQUE_TIMING)
            } })
        }
    }

    @Test
    fun `a Max Load write after a Pedal write scales the pedal maps the Pedal tab wrote`(@TempDir dir: File) {
        val oracle = RawXdf(PrivateTestData.file(stock.xdfPath))
        withPage(dir, stock) { fixture, vm, _, bin ->
            val original = bin.readBytes()
            val context = CarContext.forCar(checkNotNull(fixture.openCar))
            val (pedalScope, _) = MxTKoin.openCarScope(fixture.koin, context, "pedal")
            val pedalRead = fixture.calibration.state.value.readCommit
            try {
                val pedal = pedalScope.get<PedalViewModel> { parametersOf(context) }
                for (map in pedal.uiState.value.maps) {
                    val edited = Map3d(map.shown)
                    for (row in edited.zAxis) for (column in row.indices) row[column] = row[column] * 0.9
                    pedal.editMap(map.definition.zAxis.address, edited)
                }
                pedal.requestWrite(fixture.koin.get<BinWriteGateway>().writeTargetFlow.value)
                assertEquals(BinWriteOutcome.Success, pedal.confirmWrite())
                fixture.awaitCalibrationState { it.readCommit > pedalRead && !it.isRereadPending }
            } finally {
                pedalScope.close()
            }
            val lowered = bin.readBytes()
            val normalization = oracle.bosch("MDNORM")
            val fileMd = normalization.z.values(lowered).single().single()
            val targetMd = fileMd + 12 * normalization.z.oneCount(lowered)
            val fileLoad = oracle.bosch("KFMIOP").otherAxis(lowered).values(lowered).flatten().last()
            vm.updateMed17MaxLoad((fileLoad * targetMd / fileMd - 0.125).toString())
            val after = write(fixture, vm, bin)

            val pedals = oracle.tables.filter { table ->
                Regex("""\bAccPed_trqEng\w*_MAP\b|\bAccPed_tqEngDO_MAP\b""").containsMatchIn("${table.name} ${table.description}")
            }.distinctBy { it.z.address }
            assertTrue(pedals.isNotEmpty())
            for (table in pedals) {
                assertTrue(table.z.values(lowered) != table.z.values(original), "${table.symbol} was not written from Pedal")
                assertScaled(table, lowered, after, targetMd / fileMd)
            }
        }
    }

    @Test
    @Tag("internal-fixture")
    fun `full and DS1 definitions agree on the initial monitor and driver map counts`(@TempDir dir: File) {
        val big = RealCars.corpus.filter { it.platform == "MED17" && RealCars.isBig(it) }
        val fullStock = big.single { it.label.substringBefore(",") == stock.label }
        val fullDs1 = big.single { it.label.substringBefore(",") == ds1.label }
        val dnwaStock = big.first { it.label.substringBefore(",").endsWith("H stock") }
        for ((index, pairWithCount) in listOf(fullStock to 6, fullDs1 to 6, dnwaStock to 12).withIndex()) {
            val (pair, pedalCount) = pairWithCount
            withPage(File(dir, "full-$index"), pair) { fixture, vm, _, _ ->
                val tables = fixture.calibration.state.value.tables
                assertEquals(pedalCount, domain.model.med17.torque.Med17TorqueMaps.driverPedals(tables).size)
                assertEquals(3, domain.model.med17.torque.Med17TorqueMaps.normalization(tables).size)
                assertNull(vm.uiState.value.med17?.monitor, "unmodified full-definition case $index")
                assertFalse(vm.uiState.value.batchSummary.canWrite)
            }
        }
    }

    @Test
    @Tag("internal-fixture")
    fun `monitor written later matches the single write and follows the stored torque surface`(@TempDir dir: File) {
        val full = stockFull
        val raw = RawXdf(PrivateTestData.file(full.xdfPath))
        val torque = raw.bosch("KFMIOP")
        val optimum = raw.bosch("KFMIW_UM")
        val ignition = raw.bosch("KFZWW_UM")
        val offset = raw.bosch("MoX_trqOfs_MAP")
        val reduction = raw.bosch("MoX_trqOfsred_CUR")
        val stockBytes = PrivateTestData.file(full.binPath).readBytes()
        val target = targetFor(raw, stockBytes, 1.20)
        val combined = withPage(File(dir, "together"), full) { fixture, vm, _, bin ->
            vm.updateMed17MaxLoad(target.toString())
            assertEquals(true, vm.uiState.value.med17?.monitor)
            vm.setMed17TorqueTick(Med17TorqueTick.IGNITION, false)
            val followers = assertNotNull(vm.uiState.value.med17?.followers, vm.uiState.value.batchSummary.refusal)
            val normalization = raw.bosch("MDNORM")
            val normalizationBefore = normalization.z.values(stockBytes).single().single()
            val wanted = normalizationBefore * target / torque.otherAxis(stockBytes).values(stockBytes).flatten().last()
            val expectedMd = normalization.z.oneCount(stockBytes).let { floor(wanted / it + 0.5) * it }
            val factor = expectedMd / normalizationBefore
            val over = offset.z.values(stockBytes).flatten().count { it * factor > offset.z.largest() }
            assertTrue(over > 0 && over < offset.z.rows * offset.z.cols, "stock offset must exercise both branches")
            assertEquals(over, followers.monitorOffsetHeldCells)
            val result = write(fixture, vm, bin)
            assertScaled(offset, stockBytes, result, factor, offset.z.largest())
            assertContentEquals(stockBytes.sliceArray(reduction.z.bytes!!), result.sliceArray(reduction.z.bytes!!))
            result
        }
        val without = withPage(File(dir, "first"), full, block = { fixture, vm, _, bin ->
            vm.updateMed17MaxLoad(target.toString())
            vm.setMed17TorqueTick(Med17TorqueTick.MONITOR, false)
            vm.setMed17TorqueTick(Med17TorqueTick.IGNITION, false)
            write(fixture, vm, bin)
        })
        val later = withPage(File(dir, "later"), full, sourceBytes = without) { fixture, vm, flow, bin ->
            assertEquals(false, vm.uiState.value.med17?.monitor)
            assertFalse(vm.uiState.value.batchSummary.canWrite)
            assertEquals(StepStatus.NONE, runBlocking { withTimeout(30_000) {
                flow.state.first { it.settled }.status(TORQUE_TIMING)
            } })
            vm.setMed17TorqueTick(Med17TorqueTick.MONITOR, true)
            assertTrue(vm.uiState.value.batchSummary.labels.single().startsWith("Torque monitor ×"))
            val result = write(fixture, vm, bin)
            runBlocking { withTimeout(30_000) { flow.state.first { it.settled && it.status(TORQUE_TIMING) == StepStatus.DONE } } }
            result
        }
        val different = SweepOracles.nonChecksumChangedOffsets(combined, later)
        assertTrue(different.isEmpty(), "Immediate and delayed writes differ at ${different.size} bytes")
        val speeds = optimum.speedAxis(combined).values(combined).flatten()
        val loads = optimum.otherAxis(combined).values(combined).flatten()
        val count = optimum.z.oneCount(combined)
        val max = optimum.z.largest()
        for (i in loads.indices) for (j in speeds.indices) {
            val stored = optimum.z.values(combined)[i][j]
            assertTrue(abs(stored - minOf(max, torque.at(combined, loads[i], speeds[j]))) <= count + 1e-8,
                "monitor lookup differs from stored KFMIOP at breakpoint $i,$j")
        }
        val oldTop = ignition.otherAxis(stockBytes).values(stockBytes).flatten().last()
        val rpm = ignition.speedAxis(combined).values(combined).flatten()
        val load = ignition.otherAxis(combined).values(combined).flatten()
        val angleStep = ignition.z.oneCount(combined)
        for (point in load) for (speed in rpm) {
            assertTrue(abs(ignition.at(combined, point, speed) - ignition.at(stockBytes, minOf(point, oldTop), speed)) <= angleStep + 1e-8,
                "optimum ignition fails held-edge resampling")
        }
        assertTrue(load.last() > oldTop)
    }

    @Test
    @Tag("internal-fixture")
    fun `a shorter monitor load axis alone does not offer the monitor tick and lower MDNORM turns it on`(@TempDir dir: File) {
        val full = stockFull
        val raw = RawXdf(PrivateTestData.file(full.xdfPath))
        val before = PrivateTestData.file(full.binPath).readBytes()
        val iop = raw.bosch("KFMIOP")
        val fileTop = iop.otherAxis(before).values(before).flatten().last()
        val monitorLoad = raw.bosch("KFMIW_UM").otherAxis(before)
        val old = monitorLoad.values(before).flatten()
        val shortened = before.copyOf()
        val range = assertNotNull(monitorLoad.bytes)
        assertEquals(16, monitorLoad.bits)
        val buffer = ByteBuffer.wrap(shortened).order(if (monitorLoad.lowFirst) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        val step = monitorLoad.oneCount(before)
        val factor = fileTop * 0.9 / old.last()
        for ((column, point) in old.withIndex()) {
            val count = ((point * factor - monitorLoad.value(0.0)) / step).roundToInt()
            buffer.putShort(range.first + 2 * column, count.toShort())
        }
        assertTrue(monitorLoad.values(shortened).flatten().last() < fileTop)

        withPage(dir, full, sourceBytes = shortened) { fixture, vm, _, bin ->
            assertNull(vm.uiState.value.med17?.monitor, "the monitor still has the file normalization")
            vm.updateMed17MaxLoad(targetFor(raw, shortened, 0.85).toString())
            val state = assertNotNull(vm.uiState.value.med17)
            assertEquals(true, state.monitor)
            val maximum = assertNotNull(state.followers?.monitorMaximum)
            assertTrue(maximum.after < maximum.before, "lowered normalization reduces the monitor maximum")
            val image = write(fixture, vm, bin)
            val normalization = raw.bosch("MDNORM").z
            val ratio = normalization.values(image).single().single() / normalization.values(shortened).single().single()
            assertScaled(raw.bosch("MoX_trqEngAPPMax_C"), shortened, image, ratio)
            assertNull(vm.uiState.value.med17?.monitor, "the tick returns to its default after written normalization")
        }
    }

    @Test
    @Tag("internal-fixture")
    fun `the desktop and agent write the same stock Max Load batch with every follower enabled`(@TempDir dir: File) {
        val full = stockFull
        val definition = PrivateTestData.file(full.xdfPath)
        val source = PrivateTestData.file(full.binPath)
        val raw = RawXdf(definition)
        val original = source.readBytes()
        val target = targetFor(raw, original, 1.20)
        val desktop = withPage(File(dir, "desktop"), full) { fixture, vm, _, bin ->
            vm.updateMed17MaxLoad(target.toString())
            Med17TorqueTick.entries.forEach { vm.setMed17TorqueTick(it, true) }
            val state = assertNotNull(vm.uiState.value.med17)
            val followers = assertNotNull(state.followers)
            assertTrue(followers.pedals.isNotEmpty() && followers.limits.isNotEmpty() && followers.monitor.isNotEmpty())
            assertTrue(state.axes.rows.ignitionLoad.any { it.key in state.axes.replacements })
            assertTrue(state.axes.rows.lambdaLoad.any { it.key in state.axes.replacements })
            write(fixture, vm, bin)
        }
        val headless = MxTAgentEngine(File(dir, "agent")).use { engine ->
            val load = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("platform", "MED17")
                put("definition_path", definition.absolutePath)
                put("bin_path", source.absolutePath)
                put("create_draft", true)
                put("draft_path", File(dir, "agent-draft.bin").absolutePath)
            })
            assertEquals(true, load["ok"]?.jsonPrimitive?.boolean)
            val result = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_max_load", target)
                put("include_ignition", true)
                put("include_lambda_target", true)
                put("include_monitor", true)
                put("apply_to_draft", true)
            })
            assertEquals(true, result["write_result"]?.jsonObject?.get("ok")?.jsonPrimitive?.boolean, "the agent writes its batch")
            assertNotNull(engine.writableDraftBin()).readBytes()
        }
        assertTrue(source.readBytes().contentEquals(original), "both writes leave the source intact")
        assertEquals(desktop.size, headless.size, "the two drafts have the same size")
        val different = desktop.indices.filter { desktop[it] != headless[it] }
        val affectedRegions = raw.tables.flatMap { table ->
            listOfNotNull(table.x?.bytes, table.y?.bytes, table.z.bytes)
        }.distinct().filter { region -> different.any { it in region } }
        assertTrue(different.isEmpty(), "the desktop and agent batches differ at ${different.size} bytes in ${affectedRegions.map { it.first.toString(16) }}")
    }

    @Test
    fun `lowered Max Load is the ceiling of the generated KFMIRL request`(@TempDir dir: File) =
        assertInverseCeiling(dir, 0.85)

    @Test
    fun `raised Max Load is the ceiling of the generated KFMIRL request`(@TempDir dir: File) =
        assertInverseCeiling(dir, 1.15)

    @Test
    fun `a typed KFMIRL cell survives a changed Max Load batch`(@TempDir dir: File) {
        val raw = RawXdf(PrivateTestData.file(stock.xdfPath))
        val inverse = raw.bosch("KFMIRL")
        withPage(dir, stock) { fixture, vm, _, bin ->
            val before = bin.readBytes()
            val target = targetFor(raw, before, 0.85)
            vm.updateMed17MaxLoad(target.toString())
            vm.setMed17TorqueTick(Med17TorqueTick.IGNITION, false)
            vm.setMed17TorqueTick(Med17TorqueTick.MONITOR, false)
            val generated = assertNotNull(vm.uiState.value.kfmiopState.kfmirl.output)
            val column = generated.xAxis.lastIndex
            val typed = target + 10.0
            assertNotNull(vm.kfmiop).commitKfmirlCells(listOf(ui.components.MapCellCommit(0, column, typed)))
            val after = write(fixture, vm, bin)
            val stored = inverse.z.values(after)
            assertTrue(abs(stored[0][column] - typed) <= inverse.z.oneCount(before), "the written request keeps the typed cell")
            assertTrue(stored.drop(1) == generated.zAxis.drop(1).map { it.toList() }, "the other RPM rows keep the generated values")
        }
    }

    private fun assertInverseCeiling(dir: File, factor: Double) {
        val raw = RawXdf(PrivateTestData.file(stock.xdfPath))
        val torque = raw.bosch("KFMIOP")
        val inverse = raw.bosch("KFMIRL")
        withPage(dir, stock) { fixture, vm, _, bin ->
            val before = bin.readBytes()
            val target = targetFor(raw, before, factor)
            vm.updateMed17MaxLoad(target.toString())
            vm.setMed17TorqueTick(Med17TorqueTick.IGNITION, false)
            vm.setMed17TorqueTick(Med17TorqueTick.MONITOR, false)
            val shown = assertNotNull(vm.uiState.value.kfmiopState.kfmirl.output)
            val after = write(fixture, vm, bin)
            val loads = torque.otherAxis(after).values(after).flatten()
            val ceiling = loads.last()
            val step = inverse.z.oneCount(before)
            val zero = inverse.z.value(0.0)
            val maxStored = zero + floor((ceiling - zero) / step + 1e-9) * step
            val torqueBreakpoints = inverse.otherAxis(after).values(after).flatten()
            val speeds = inverse.speedAxis(after).values(after).flatten()
            val old = inverse.z.values(before)
            val stored = inverse.z.values(after)

            assertTrue(old.flatten().any { it > maxStored }, "fixture exercises the filling ceiling")
            assertTrue(stored.flatten().all { it <= maxStored + 1e-6 }, "KFMIRL exceeds stored Max Load")
            var unreachable = 0
            for ((r, rpm) in speeds.withIndex()) {
                val peak = loads.maxOf { torque.at(after, it, rpm) }
                var rowMax = 0.0
                for ((c, requestedTorque) in torqueBreakpoints.withIndex()) {
                    assertTrue(abs(stored[r][c] - shown.zAxis[r][c]) < 1e-6, "preview matches the stored request at row $r, column $c")
                    if (c > 0 && requestedTorque > peak + 1e-8) {
                        val want = maxOf(rowMax, minOf(old[r][c], maxStored))
                        assertTrue(abs(want - stored[r][c]) < 1e-6, "unreachable torque at row $r, column $c")
                        unreachable++
                    }
                    if (c > 0) rowMax = maxOf(rowMax, stored[r][c])
                }
            }
            assertTrue(unreachable > 0)
        }
    }

    @Test
    fun `an ignition-only family write marks the torque step done`(@TempDir dir: File) {
        withPage(dir, stock) { fixture, vm, flow, bin ->
            fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json")
            vm.selectPill(TorqueTimingPill.KFZW)
            val timing = runBlocking { withTimeout(30_000) {
                vm.uiState.first { it.kfzwState.kfzwPair != null }.kfzwState
            } }
            val (definition, file) = assertNotNull(if (timing.useMultiSwitchMode) {
                timing.switchMaps.getOrNull(timing.activeSwitchIndex)?.second
            } else timing.kfzwPair)
            val before = bin.readBytes()
            val raw = RawXdf(PrivateTestData.file(stock.xdfPath))
            val axis = assertNotNull(raw.tables.first { it.z.address == definition.zAxis.address }.x)
            val requested = file.xAxis.copyOf().also { it[it.lastIndex] += axis.oneCount(before) * 100 }
            vm.updateActiveLoadAxis(arrayOf(requested))
            assertEquals(true, vm.uiState.value.med17?.ignition)
            assertEquals(StepStatus.NONE, runBlocking { withTimeout(30_000) {
                flow.state.first { it.settled }.status(TORQUE_TIMING)
            } })
            val after = write(fixture, vm, bin)
            assertTrue(abs(requested.last() - axis.values(after).flatten().last()) < 1e-6, "the ignition load breakpoint was written")
            assertEquals(StepStatus.DONE, runBlocking { withTimeout(30_000) {
                flow.state.first { it.settled && it.status(TORQUE_TIMING) == StepStatus.DONE }.status(TORQUE_TIMING)
            } })
        }
    }

    @Test
    fun `a map pasted after a raised Max Load keeps its cells and brings its axis rows`(@TempDir dir: File) {
        val raw = RawXdf(PrivateTestData.file(stock.xdfPath))
        withPage(dir, stock) { fixture, vm, _, bin ->
            fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json")
            vm.selectPill(TorqueTimingPill.KFZW)
            val timing = runBlocking { withTimeout(30_000) {
                vm.uiState.first { it.kfzwState.kfzwPair != null }.kfzwState
            } }
            fun selected() = vm.uiState.value.kfzwState.let { state ->
                assertNotNull(if (state.useMultiSwitchMode) state.switchMaps.getOrNull(state.activeSwitchIndex)?.second
                    else state.kfzwPair)
            }
            fun shown() = vm.uiState.value.kfzwState.let {
                assertNotNull(if (it.useMultiSwitchMode) it.activeSwitchOutput else it.shownOutput)
            }
            val (definition, file) = selected()
            assertNotNull(timing.kfzwPair)
            val before = bin.readBytes()
            val table = raw.tables.first { it.z.address == definition.zAxis.address }
            val loadAxis = assertNotNull(table.x)
            val rpmAxis = assertNotNull(table.y)
            vm.updateMed17MaxLoad(targetFor(raw, before, 1.20).toString())
            val load = file.xAxis.copyOf().also { it[it.lastIndex] += loadAxis.oneCount(before) * 100 }
            val rpm = file.yAxis.copyOf().also { it[it.lastIndex] += rpmAxis.oneCount(before) * 100 }
            val step = table.z.oneCount(before)
            val cells = Array(file.zAxis.size) { r ->
                Array(file.zAxis[r].size) { c -> file.zAxis[r][c] + if ((r + c) % 2 == 0) step else -step }
            }

            val untouched = shown()
            val falling = rpm.copyOf().also { it[it.lastIndex] = it.first() }
            assertNotNull(vm.pasteKfzwMap(Map3d(load, falling, cells)), "a falling rpm row is refused")
            assertEquals(untouched, shown(), "a refused paste changes nothing")

            assertNull(vm.pasteKfzwMap(Map3d(load, rpm, cells)))
            assertEquals(true, vm.uiState.value.med17?.ignition)
            assertEquals(load.toList(), vm.uiState.value.med17?.ignitionRow(selected().first, RangeQuantity.LOAD))
            assertEquals(rpm.toList(), vm.uiState.value.med17?.ignitionRow(selected().first, RangeQuantity.RPM))
            assertCells(cells, shown().zAxis, "shown")

            val after = write(fixture, vm, bin)
            assertCells(cells, table.z.values(after).map { it.toTypedArray() }.toTypedArray(), "written")
            assertTrue(abs(load.last() - loadAxis.values(after).flatten().last()) < 1e-6, "load row written")
            assertTrue(abs(rpm.last() - rpmAxis.values(after).flatten().last()) < 1e-6, "rpm row written")
        }
    }

    @Test
    fun `reticking ignition after a KFZW paste restores file RPM and writes the stretched load`(@TempDir dir: File) {
        withPage(dir, stock) { fixture, vm, _, bin ->
            fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json")
            vm.selectPill(TorqueTimingPill.KFZW)
            val timing = runBlocking { withTimeout(30_000) {
                vm.uiState.first { it.kfzwState.kfzwPair != null }.kfzwState
            } }
            val (definition, file) = assertNotNull(if (timing.useMultiSwitchMode) {
                timing.switchMaps.getOrNull(timing.activeSwitchIndex)?.second
            } else timing.kfzwPair)
            val raw = RawXdf(PrivateTestData.file(stock.xdfPath))
            val table = raw.tables.first { it.z.address == definition.zAxis.address }
            val loadAxis = assertNotNull(table.x)
            val rpmAxis = assertNotNull(table.y)
            val before = bin.readBytes()
            val fileRpm = rpmAxis.values(before).flatten()
            val rpm = fileRpm.toTypedArray().also { it[it.lastIndex] += 100 * rpmAxis.oneCount(before) }
            val cells = Array(table.z.rows) { row ->
                Array(table.z.cols) { table.z.value(if (row == rpm.lastIndex) 96.0 else 16.0) }
            }
            // At the file's last RPM, interpolate between the last two pasted rows and round to a raw count.
            val previousRpm = rpm[rpm.lastIndex - 1]
            val expectedCount = (16 + 80 * (fileRpm.last() - previousRpm) / (rpm.last() - previousRpm)).roundToInt()
            assertTrue(expectedCount in 17..95, "the RPM restore must change the last pasted row")

            vm.updateMed17MaxLoad(targetFor(raw, before, 1.20).toString())
            assertNull(vm.pasteKfzwMap(Map3d(file.xAxis, rpm, cells)))
            assertTrue(vm.uiState.value.med17?.ignitionRow(definition, RangeQuantity.RPM) == rpm.toList(),
                "the paste must first set the RPM row")
            vm.setMed17TorqueTick(Med17TorqueTick.IGNITION, false)
            vm.setMed17TorqueTick(Med17TorqueTick.IGNITION, true)

            val state = vm.uiState.value
            val controls = assertNotNull(state.med17)
            val shown = assertNotNull(state.kfzwState.let {
                if (it.useMultiSwitchMode) it.activeSwitchOutput else it.shownOutput
            })
            val load = assertNotNull(controls.ignitionRow(definition, RangeQuantity.LOAD))
            assertTrue(load.last() > loadAxis.values(before).flatten().last(), "load still stretches")
            assertTrue(controls.ignitionRow(definition, RangeQuantity.RPM) == fileRpm, "the RPM row returns to the file")
            assertTrue(shown.yAxis.toList() == fileRpm, "the KFZW preview must use the restored file RPM row")
            assertTrue(shown.xAxis.toList() == load, "the KFZW preview must use the stretched load row")
            assertTrue(abs(shown.zAxis.last().first() - table.z.value(expectedCount.toDouble())) < 1e-6,
                "the preview interpolates the pasted cells onto the file RPM row")

            val after = write(fixture, vm, bin)
            val rpmBytes = assertNotNull(rpmAxis.bytes)
            assertContentEquals(before.sliceArray(rpmBytes), after.sliceArray(rpmBytes), "the write leaves RPM bytes intact")
            assertTrue(loadAxis.values(after).flatten().zip(load).all { (stored, shown) -> abs(stored - shown) < 1e-6 },
                "the stretched load row is written")
            assertEquals(expectedCount.toLong(), table.z.raw(after, table.z.rows - 1, 0), "the interpolated count is written")
        }
    }

    private fun assertCells(expected: Array<Array<Double>>, actual: Array<Array<Double>>, what: String) {
        for (r in expected.indices) for (c in expected[r].indices) {
            assertTrue(abs(expected[r][c] - actual[r][c]) < 1e-6, "$what cell at row $r, column $c")
        }
    }

    @Test
    fun `a raised load on DS1 leaves a saturated offset out of the write`(@TempDir dir: File) {
        val raw = RawXdf(PrivateTestData.file(ds1.xdfPath))
        val offset = raw.bosch("MoX_trqOfs_MAP")
        withPage(dir, ds1) { fixture, vm, _, bin ->
            val before = bin.readBytes()
            val target = targetFor(raw, before, 1.08)
            vm.updateMed17MaxLoad(target.toString())
            assertEquals(true, vm.uiState.value.med17?.monitor)
            val followers = assertNotNull(vm.uiState.value.med17?.followers, vm.uiState.value.batchSummary.refusal)
            assertTrue(followers.monitor.none { it.first.zAxis.address == offset.z.address })
            assertEquals(0, followers.monitorOffsetHeldCells)
            val after = write(fixture, vm, bin)
            assertContentEquals(before.sliceArray(offset.z.bytes!!), after.sliceArray(offset.z.bytes!!))
        }
    }

    @Test
    fun `the lambda tick moves its shared axis and resamples lambda targets in the torque batch`(@TempDir dir: File) {
        val raw = RawXdf(PrivateTestData.file(stock.xdfPath))
        val lambda = raw.bosch("KFLBTS")
        val before = PrivateTestData.file(stock.binPath).readBytes()
        val axis = lambda.otherAxis(before)
        val oldLoads = axis.values(before).flatten()
        val speeds = lambda.speedAxis(before).values(before).flatten()
        val target = targetFor(raw, before, 1.15)
        assertTrue(target > oldLoads.last(), "fixture must extend the lambda axis")
        val readers = raw.tables.filter { table ->
            table.z.rows > 1 && table.z.cols > 1 && table.z.address != axis.address &&
                listOfNotNull(table.x, table.y).any { it.address == axis.address && it.bits == axis.bits && it.cols == axis.cols }
        }.distinctBy { it.z.address }
        fun apply(dirName: String, tick: Boolean): ByteArray = withPage(File(dir, dirName), stock) { fixture, vm, _, bin ->
            vm.updateMed17MaxLoad(target.toString())
            vm.setMed17TorqueTick(Med17TorqueTick.IGNITION, false)
            vm.setMed17TorqueTick(Med17TorqueTick.MONITOR, false)
            val controls = assertNotNull(vm.uiState.value.med17)
            assertFalse(controls.lambda)
            assertEquals(readers.size, controls.axes.rows.lambdaCount, "the band counts the physical lambda readers")
            if (tick) vm.setMed17TorqueTick(Med17TorqueTick.LAMBDA, true)
            write(fixture, vm, bin).also { assertEquals(false, vm.uiState.value.med17?.lambda) }
        }
        val withoutLambda = apply("unticked", false)
        val withLambda = apply("ticked", true)
        assertContentEquals(before.sliceArray(axis.bytes!!), withoutLambda.sliceArray(axis.bytes!!))
        val allowed = listOf(axis.bytes!!) + readers.map { it.z.bytes!! }
        val changed = SweepOracles.nonChecksumChangedOffsets(withoutLambda, withLambda)
        assertTrue(changed.any { it in lambda.z.bytes!! }, "the lambda map was resampled")
        assertTrue(changed.all { offset -> allowed.any { offset in it } }, "only the lambda family changes with the tick")

        val loads = axis.values(withLambda).flatten()
        assertTrue(abs(loads.last() - target) <= axis.oneCount(before), "lambda load reaches Max Load within an axis count")
        assertTrue(oldLoads.last() in loads, "the old top remains a breakpoint")
        val last = oldLoads.last()
        val penultimate = oldLoads.last { it < last }
        for ((i, rpm) in speeds.withIndex()) for ((j, load) in loads.withIndex()) {
            val atTop = lambda.at(before, last, rpm)
            val slope = (atTop - lambda.at(before, penultimate, rpm)) / (last - penultimate)
            val expected = if (load > last) atTop + (load - last) * slope else lambda.at(before, load, rpm)
            val stored = lambda.at(withLambda, load, rpm)
            assertTrue(abs(stored - expected.coerceIn(lambda.z.value(0.0), lambda.z.largest())) <= lambda.z.oneCount(before) + 1e-8,
                "lambda lookup disagrees at breakpoint $i,$j")
        }
    }

    private fun targetFor(raw: RawXdf, bytes: ByteArray, ratio: Double): Double {
        val norm = raw.bosch("MDNORM").z
        val file = norm.values(bytes).single().single()
        val step = norm.oneCount(bytes)
        val desired = floor(file * ratio / step + 0.5) * step
        return raw.bosch("KFMIOP").otherAxis(bytes).values(bytes).flatten().last() * desired / file - 0.125
    }

    private fun write(fixture: TestCarFixture, vm: TorqueTimingViewModel, bin: File): ByteArray {
        assertTrue(vm.uiState.value.batchSummary.canWrite, vm.uiState.value.batchSummary.refusal)
        val read = fixture.calibration.state.value.readCommit
        vm.requestWrite()
        val outcome = vm.confirmWrite()
        assertEquals(BinWriteOutcome.Success, outcome)
        fixture.awaitCalibrationState { it.readCommit > read && !it.isRereadPending }
        return bin.readBytes()
    }

    private fun assertScaled(table: RawXdf.Table, before: ByteArray, after: ByteArray, factor: Double, max: Double = Double.POSITIVE_INFINITY) {
        val from = table.z.values(before)
        val to = table.z.values(after)
        val step = table.z.oneCount(before)
        val zero = table.z.value(0.0)
        for (r in from.indices) for (c in from[r].indices) {
            val expected = minOf(from[r][c] * factor, max)
            val raw = floor((expected - zero) / step + 0.5 + 1e-9)
            assertTrue(abs(to[r][c] - table.z.value(raw)) < 1e-7, "stored cell $r,$c differs from rounded scaling")
        }
    }

    private fun RawXdf.bosch(symbol: String): RawXdf.Table {
        val name = Regex("""(?<!\w)${Regex.escape(symbol)}(?!\w)""", RegexOption.IGNORE_CASE)
        return tables.first { name.containsMatchIn(it.name) || name.containsMatchIn(it.description) }
    }

    private fun <T> withPage(
        dir: File,
        pair: BinPair,
        sourceBytes: ByteArray? = null,
        block: (TestCarFixture, TorqueTimingViewModel, CarFlowService, File) -> T,
    ): T {
        dir.mkdirs()
        val xdf = PrivateTestData.file(pair.xdfPath).copyTo(File(dir, "definition.xdf"))
        val source = File(dir, "source.bin").apply {
            if (sourceBytes == null) PrivateTestData.file(pair.binPath).copyTo(this)
            else writeBytes(sourceBytes)
        }
        return TestCarFixture.unconfined().use { fixture ->
            val opened = fixture.openCar(EcuPlatform.MED17, bin = source, xdf = xdf, openDraft = true)
            val raw = RawXdf(xdf)
            for ((slot, label) in listOf(
                CalibrationMapSlot.KFMIOP to "KFMIOP", CalibrationMapSlot.KFMIRL to "KFMIRL", CalibrationMapSlot.KFZW to "KFZW",
            )) {
                val definition = runCatching { raw.bosch(label) }.getOrNull() ?: continue
                fixture.calibration.state.value.tables.firstOrNull { it.first.zAxis.address == definition.z.address }?.let {
                    fixture.calibration.selectMap(slot, it.first)
                }
            }
            val context = CarContext.forCar(checkNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
            try {
                val vm = scope.get<TorqueTimingViewModel> { parametersOf(context) }
                val flow = scope.get<CarFlowService>()
                flow.start()
                block(fixture, vm, flow, checkNotNull(opened.draft).binFile)
            } finally {
                scope.close()
            }
        }
    }
}
