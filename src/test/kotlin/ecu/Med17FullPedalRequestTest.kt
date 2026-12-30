package ecu

import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.coverage.CoverageSource
import domain.model.simulator.coverage.LoggedInputs
import domain.model.simulator.coverage.SimulatedEcu
import domain.model.simulator.coverage.SimulatorInput
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import replay.BinSweepPairs
import replay.RawXdf
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * MED17's torque request at full pedal is the lower of the torque limit and the full-pedal share: the driver map's cell
 * at full pedal over MDNORM (#643). The share is read from the file's bytes with [RawXdf]; the limits are set in a copy
 * of the file.
 */
@RequiresPrivateTestData
class Med17FullPedalRequestTest {
    private val pair = BinSweepPairs.all.first { it.platform == "MED17" && it.quick }
    private val xdf get() = PrivateTestData.file(pair.xdfPath)
    private val raw by lazy { RawXdf(xdf) }

    private val simulator = EcuModules.forPlatform(EcuPlatform.MED17).simulator

    private fun table(symbol: String) = raw.tables.first { it.symbol == symbol }
    private val pedal get() = table("AccPed_trqEng1_MAP[0]")
    private val limits get() = listOf(table("KLMDMXNMOT"), table("KFMDRLMXNMOT[0]"))

    /** The stock file with both torque limits at [percent] in every cell. */
    private fun withLimits(percent: Double, dir: File): File {
        val bytes = PrivateTestData.file(pair.binPath).readBytes()
        for (limit in limits) {
            val z = limit.z
            val count = ((percent - z.value(0.0)) / (z.value(1.0) - z.value(0.0))).roundToInt()
            val size = z.bits / 8
            for (cell in 0 until z.rows * z.cols) for (k in 0 until size) {
                val shift = 8 * if (z.lowFirst) k else size - 1 - k
                bytes[z.address!! + cell * size + k] = (count shr shift).toByte()
            }
        }
        return File(dir, "limits-${percent.toInt()}.bin").apply { writeBytes(bytes) }
    }

    private fun snapshot(bin: File, pedalMaps: Boolean = true): EcuCalibrationSnapshot {
        val definitions = xdf.inputStream().use { XdfParser.parseToList(it).second }
            .filter { pedalMaps || "AccPed_trqEng" !in it.tableName + it.tableDescription }
        return EcuCalibrationSnapshot.fromBin(bin, definitions, EcuPlatform.MED17)
    }

    /** Engine speed to the full-pedal share in percent, at the pedal map's own breakpoints. */
    private fun shares(bin: File): Map<Double, Double> {
        val bytes = bin.readBytes()
        val speeds = pedal.speedAxis(bytes).values(bytes).flatten()
        val pedals = pedal.otherAxis(bytes).values(bytes).flatten()
        val normalization = table("MDNORM").z.values(bytes).single().single()
        return speeds.filter { it >= 1500.0 }.associateWith { pedal.at(bytes, pedals.last(), it) / normalization * 100.0 }
    }

    @Test
    fun `with the limits lifted over it the request follows the full-pedal share`(@TempDir dir: File) {
        val bin = withLimits(99.0, dir)
        val snapshot = snapshot(bin)
        val shares = shares(bin)
        assertTrue(shares.values.all { it < 98.0 }, "the case needs limits above the share")
        for ((rpm, share) in shares) {
            assertEquals(share, checkNotNull(snapshot.med17MaxTorquePctAt(rpm, 3)), 0.05, "at $rpm rpm")
        }
    }

    @Test
    fun `limits below the full-pedal share simulate as before`(@TempDir dir: File) {
        val bin = withLimits(40.0, dir)
        val snapshot = snapshot(bin)
        val before = snapshot(bin, pedalMaps = false)
        for ((rpm, share) in shares(bin)) {
            assertTrue(share > 40.0, "the case needs limits below the share at $rpm rpm")
            assertEquals(40.0, checkNotNull(snapshot.med17MaxTorquePctAt(rpm, 3)), 0.05, "at $rpm rpm")
            assertEquals(
                simulator.baseLoadCeilingPct(before, rpm, 20.0, 3),
                simulator.baseLoadCeilingPct(snapshot, rpm, 20.0, 3),
                "at $rpm rpm",
            )
        }
    }

    @Test
    fun `a definition without pedal maps keeps the limit as the only input`(@TempDir dir: File) {
        val bin = withLimits(99.0, dir)
        val snapshot = snapshot(bin, pedalMaps = false)
        for (rpm in shares(bin).keys) {
            assertEquals(99.0, checkNotNull(snapshot.med17MaxTorquePctAt(rpm, 3)), 0.05, "at $rpm rpm")
        }
    }

    @Test
    fun `the inputs Simulate reads name the pedal map`() {
        val simulated = simulator as SimulatedEcu
        val names = simulated.inputs().map(simulated::nameOf)
        assertTrue("AccPed_trqEng1_MAP" in names, "$names")
    }

    @Test
    fun `Simulate's coverage says which table of the definition it read, and where`() {
        val simulated = simulator as SimulatedEcu
        val coverage = simulated.coverage(snapshot(PrivateTestData.file(pair.binPath)), LoggedInputs())
        val source = coverage.entries.single { it.input == SimulatorInput.ACCPED_FULL_PEDAL }.source
        assertTrue(source is CoverageSource.FromBin, "$source")
        assertEquals(pedal.z.address?.toLong(), source.address)
        assertEquals(pedal.name, source.definitionName)
    }
}
