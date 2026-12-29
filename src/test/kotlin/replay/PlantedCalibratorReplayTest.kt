package replay

import data.contract.Me7LogFileContract
import data.contract.AfrLogFileContract
import data.model.EcuPlatform
import data.parser.med17log.Med17LogAdapter
import domain.port.BinWriteOutcome
import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.FixedDutyMeasurements
import domain.model.mlhfm.MlhfmCurve
import domain.model.openloopfueling.align.AlignedLogs
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.EnginePlantModel
import domain.model.simulator.plant.LoggedWotPull
import domain.model.simulator.plant.PullSimulationResult
import domain.model.simulator.plant.SimulationConditions
import domain.port.ClosedLoopFilterSettings
import domain.port.OpenLoopFilterSettings
import domain.session.calculateMaf
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Boost Control's fit and the open-loop MAF correction against an engine whose answer is planted: a wastegate that is
 * not a straight line over duty, and a MAF curve in the BIN that reads a known amount low. The simulator plays the car;
 * the calibrators read its pulls as logs, their maps go into the draft, and the car is simulated again.
 *
 * Nothing here files a simulated log: the loop exists in this test only.
 */
class PlantedCalibratorReplayTest : ReplayTestBase() {

    private val duties = doubleArrayOf(0.0, 10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 95.0)
    /** The boost (mbar over ambient) the planted wastegate holds at each of [duties]. */
    private val held = doubleArrayOf(400.0, 415.0, 450.0, 510.0, 600.0, 750.0, 900.0, 990.0, 1050.0, 1100.0)

    private fun planted(duty: Double): Double {
        val at = duties.indexOfLast { it <= duty }.coerceIn(0, duties.size - 2)
        return held[at] + (held[at + 1] - held[at]) * (duty - duties[at]) / (duties[at + 1] - duties[at])
    }

    /** A pull of the planted engine at a fixed duty, for the simulator's turbo to be fitted on. */
    private fun truePull(duty: Double): LoggedWotPull {
        val rows = mutableListOf<EngineLogSample>()
        var boost = 100.0
        var step = 0
        while (true) {
            val t = step * 0.001
            val rpm = 2200.0 + 450.0 * t
            if (rpm > 6600.0) break
            if (step % 50 == 0) rows += EngineLogSample(
                timeSec = t, rpm = rpm, throttlePct = 100.0, pedalPct = 100.0, baroMbar = 1000.0, iatC = 20.0, coolantC = 90.0,
                requestedLoadPct = 200.0, actualLoadPct = (930.0 + boost) * 0.1, requestedMapMbar = 2600.0,
                actualMapMbar = 1000.0 + boost, wgdcPct = duty, timingDeg = 12.0, gear = 3, sourceFile = "duty-$duty.csv"
            )
            boost += min(700.0 * (rpm / 4000.0).pow(2), (planted(duty) - boost) / 0.35) * 0.001
            step++
        }
        return LoggedWotPull(rows, 3, rows.first().rpm, rows.last().rpm, rows.last().timeSec, "duty-$duty.csv")
    }

    private fun simulate(plant: EnginePlantModel, bin: EcuCalibrationSnapshot, truth: EcuCalibrationSnapshot): PullSimulationResult =
        ClosedLoopEngineSimulator.simulatePull(
            plant, bin,
            SimulationConditions(
                startRpm = 2200.0, endRpm = 6500.0, baroMbar = 1000.0, iatC = 20.0, coolantC = 90.0, gear = 3,
                // A request the turbo cannot exceed keeps the throttle open, so every row is the wastegate's own.
                targetLoadOverridePct = 250.0
            ),
            referenceBase = truth
        )

    /** The pull with the duty held at [duty], as a car logs it with KFLDRL flattened to that duty. */
    private fun heldRun(plant: EnginePlantModel, truth: EcuCalibrationSnapshot, kfldrl: Map3d, duty: Double) =
        simulate(plant, truth.copy(kfldrl = BoostControlProposal.heldRun(kfldrl, duty)), truth)

    private fun settled(run: PullSimulationResult) = run.steps.filter { it.rpm >= 4000.0 }

    @Test
    fun `boost control and the open-loop MAF correction find what was planted in the simulated car`() {
        val tune = loadTune(
            EcuPlatform.ME7,
            ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf"),
            ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"),
            "/profiles/MBox.mxtprofile.json",
            xdfReady = { definitions -> definitions.any { it.tableName == "KFLDRL" } },
            mapsReady = { maps -> listOf("KFLDRL", "KFLDIMX", "MLHFM").all { name -> maps.any { it.first.tableName == name } } }
        )
        val fixture = tune.fixture
        val definitions = fixture.calibration.state.value.tableDefinitions
        fun read() = EcuCalibrationSnapshot.fromBin(tune.binFile, definitions, EcuPlatform.ME7, label = "draft")
        val truth = EcuCalibrationSnapshot.fromBin(
            ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"), definitions, EcuPlatform.ME7, label = "true"
        )
        fun write(vararg writes: Pair<data.parser.xdf.TableDefinition, Map3d>) {
            val prior = fixture.calibration.state.value.readCommit
            assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeBatchToDraft(writes.toList()))
            awaitFlow(fixture.calibration.state, "the draft re-read") { it.readCommit > prior }
        }
        fun map(name: String) = assertNotNull(fixture.calibration.state.value.tables.find { it.first.tableName == name }, name)

        val plant = EnginePlantCalibrator.calibrate(duties.flatMap { truePull(it).samples }, truth)
        val (drlDefinition, drlFile) = map("KFLDRL")
        val drlRpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(drlFile)
        fun rpmByDuty(table: Map3d) = if (drlRpmOnX) Map3d.transpose(table) else table
        val drl = rpmByDuty(drlFile)

        // The engine holds what was planted, before any calibrator has seen it.
        for (duty in listOf(20.0, 50.0, 80.0)) {
            val boost = settled(heldRun(plant, truth, drl, duty)).map { it.relativeBoostMbar }.average()
            assertEquals(planted(duty), boost, 40.0, "planted wastegate at $duty %")
        }

        // ── The car as it is: KFLDRL passes the duty through, MLHFM reads low ──
        val passThrough = Map3d(drl.xAxis, drl.yAxis, Array(drl.yAxis.size) { drl.xAxis.copyOf() })
        val (mlhfmDefinition, mlhfmNative) = map("MLHFM")
        val trueColumn = MlhfmCurve.toColumn(mlhfmNative)
        fun lowBy(volts: Double) = 0.10 - 0.012 * volts
        val biased = Map3d(
            trueColumn.xAxis, trueColumn.yAxis,
            Array(trueColumn.zAxis.size) { arrayOf(trueColumn.zAxis[it][0] * (1.0 - lowBy(trueColumn.yAxis[it]))) }
        )
        write(drlDefinition to rpmByDuty(passThrough), mlhfmDefinition to MlhfmCurve.forWrite(biased, mlhfmNative))

        // ── Boost Control ──
        /** How far the held boost misses a straight line over the duty asked for, KFLDRL between them. */
        fun linearityError(kfldrl: Map3d): Double = listOf(20.0, 40.0, 60.0, 80.0).map { asked ->
            val bin = truth.copy(kfldrl = rpmByDuty(kfldrl))
            val actuator = listOf(4000.0, 5000.0, 6000.0).map { assertNotNull(bin.kfldrlAt(it, asked)) }.average()
            val boost = settled(heldRun(plant, truth, drl, actuator)).map { it.relativeBoostMbar }.average()
            abs(boost - (held.first() + (held.last() - held.first()) * asked / 95.0))
        }.average()

        fun boostControlRound(export: (PullSimulationResult) -> Map<Me7LogFileContract.Header, List<Double>>): BoostControlProposal.Proposal {
            val sweeps = duties.map { duty ->
                FixedDutyMeasurements.LogGroup(
                    FixedDutyMeasurements.LogProvenance.HeldRun(duty.toInt()), export(heldRun(plant, truth, drl, duty))
                )
            }
            val pooled = sweeps.first().values.keys.associateWith { header -> sweeps.flatMap { it.values.getValue(header) } }
            return BoostControlProposal.propose(
                BoostControlProposal.inputs(
                    pooled, map("KFLDRL").second, map("KFLDIMX"), fixture.binWriter,
                    BoostControlProposal.Options(mode = BoostControlMode.BOSCH_LINEARIZED_PID)
                ).copy(sweepLogs = sweeps)
            )
        }

        /** Hand-worked from [held]: the duty that holds 400 + 700·d/95 mbar, at d = 20, 40, 60 and 80 %. */
        val inverse = mapOf(20.0 to 34.2, 40.0 to 46.3, 60.0 to 56.1, 80.0 to 69.9)
        val exports = mapOf<String, (PullSimulationResult) -> Map<Me7LogFileContract.Header, List<Double>>>(
            "MED17" to { run -> Med17LogAdapter.toMe7LdrpidFormat(run.toMed17LogMap()) },
            "ME7" to { run -> run.toMe7LogMap() }
        )
        for ((format, export) in exports) {
            val before = linearityError(rpmByDuty(passThrough).let(::rpmByDuty))
            val proposal = boostControlRound(export)
            assertTrue(proposal.proposesKfldrl, "$format: ${proposal.kfldrlNote}")
            val proposed = rpmByDuty(assertNotNull(proposal.kfldrlToWrite(null, map("KFLDRL").second, false)).let { if (drlRpmOnX) Map3d.transpose(it) else it })
            for (rpm in listOf(4000.0, 5000.0)) for ((asked, expected) in inverse) {
                val found = assertNotNull(truth.copy(kfldrl = rpmByDuty(rpmByDuty(proposed))).kfldrlAt(rpm, asked))
                assertEquals(expected, found, 3.0, "$format: duty for $asked % at $rpm rpm")
            }
            val after = linearityError(rpmByDuty(proposed))
            assertTrue(after < before / 3 && after < 25.0, "$format: boost error $before -> $after mbar")
        }

        val rangeOfDraft = tune.binFile.readBytes()
        write(drlDefinition to assertNotNull(boostControlRound { it.toMe7LogMap() }.kfldrlToWrite(null, map("KFLDRL").second, false)))
        // The 5000 rpm row and columns 2, 4, 6 and 8 (20, 40, 60, 80 %) of the file's 16 by 10 words, 0.005 % each, little-endian.
        val row = drl.yAxis.indexOfFirst { it == 5000.0 }
        val words = ByteBuffer.wrap(tune.binFile.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        for ((column, expected) in listOf(2 to 34.2, 4 to 46.3, 6 to 56.1, 8 to 69.9)) {
            val word = words.getShort(0x1D7AE + 2 * (row * 10 + column)).toInt() and 0xFFFF
            assertEquals(expected / 0.005, word.toDouble(), 3.0 / 0.005, "raw KFLDRL word at 5000 rpm, column $column")
        }
        // Nothing else moved: the old file with the map's 320 bytes laid over it and its checksums made good is the new one.
        val written = tune.binFile.readBytes()
        assertTrue(!rangeOfDraft.contentEquals(written))
        val laidOver = rangeOfDraft.copyOf().also { written.copyInto(it, 0x1D7AE, 0x1D7AE, 0x1D7AE + 2 * 16 * 10) }
        val summed = File.createTempFile("mxt-planted-", ".bin").apply { deleteOnExit(); writeBytes(laidOver) }
        val fixed = File.createTempFile("mxt-planted-", ".bin").apply { deleteOnExit() }
        fixture.binWriter.fixMe7ChecksumFile(summed, fixed)
        assertContentEquals(fixed.readBytes(), written, "bytes outside KFLDRL and the checksums changed")

        // Asked again with the same pulls, nothing more changes.
        val once = tune.binFile.readBytes()
        write(drlDefinition to assertNotNull(boostControlRound { it.toMe7LogMap() }.kfldrlToWrite(null, map("KFLDRL").second, false)))
        assertContentEquals(once, tune.binFile.readBytes(), "a second round wrote something new")

        // ── Open-loop MAF correction ──
        /** Mean distance of the wideband from the target over the pull: the trim the fuelling is off by. */
        fun trim(run: PullSimulationResult) = run.steps.map { abs(it.predictedLambda / it.targetLambda - 1.0) }.average()

        /** Mean miss of MLHFM from the planted curve, over the voltages the pull reads. */
        fun curveError(run: PullSimulationResult): Double {
            val now = assertNotNull(read().mlhfm)
            val snapshot = read().copy(mlhfm = now)
            val volts = run.steps.map { it.mafVoltage }.filter { it.isFinite() }
            return volts.map { abs(assertNotNull(snapshot.mlhfmAt(it)) / assertNotNull(truth.mlhfmAt(it)) - 1.0) }.average()
        }

        var run = simulate(plant, read(), truth)
        val trims = mutableListOf(trim(run))
        val misses = mutableListOf(curveError(run))
        repeat(3) {
            val me7 = run.toMe7LogMap()
            val time = me7.getValue(Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER)
            // The wideband logger is its own device: paired to the ECU's rows by time.
            val wideband = mapOf(
                AfrLogFileContract.TIMESTAMP to time,
                AfrLogFileContract.RPM_HEADER to me7.getValue(Me7LogFileContract.Header.RPM_COLUMN_HEADER),
                AfrLogFileContract.TPS_HEADER to me7.getValue(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER),
                AfrLogFileContract.BOOST_HEADER to run.steps.map { it.relativeBoostMbar },
                AfrLogFileContract.AFR_HEADER to me7.getValue(Me7LogFileContract.Header.WIDE_BAND_O2_HEADER).map { it * 14.7 }
            )
            val (definition, native) = map("MLHFM")
            val correction = assertNotNull(
                calculateMaf(
                    MlhfmCurve.toColumn(native), emptyMap(), listOf(AlignedLogs(me7, wideband, 0.0)), ClosedLoopFilterSettings(),
                    OpenLoopFilterSettings(minMe7Points = 20, minAfrPoints = 20, cleanBinning = true)
                )
            )
            write(definition to MlhfmCurve.forWrite(correction.correctedMlhfm, native))
            run = simulate(plant, read(), truth)
            trims += trim(run)
            misses += curveError(run)
        }
        assertTrue(trims[1] < trims[0] / 2 && misses[1] < misses[0] / 2, "trim $trims, curve $misses")
        assertTrue(trims.last() < 0.01 && misses.last() < 0.01, "trim $trims, curve $misses")

        // A write that cannot be stored changes nothing, KFLDRL and MLHFM included.
        val untouched = tune.binFile.readBytes()
        val tooMuch = Map3d(drlFile.xAxis, drlFile.yAxis, Array(drlFile.yAxis.size) { Array(drlFile.xAxis.size) { 400.0 } })
        val (definition, native) = map("MLHFM")
        val halved = MlhfmCurve.toColumn(native).let { c -> Map3d(c.xAxis, c.yAxis, Array(c.zAxis.size) { arrayOf(c.zAxis[it][0] / 2) }) }
        val refused = fixture.binWriter.writeBatchToDraft(listOf(definition to MlhfmCurve.forWrite(halved, native), drlDefinition to tooMuch))
        assertTrue(refused is BinWriteOutcome.Error, "$refused")
        assertContentEquals(untouched, tune.binFile.readBytes())
    }
}
