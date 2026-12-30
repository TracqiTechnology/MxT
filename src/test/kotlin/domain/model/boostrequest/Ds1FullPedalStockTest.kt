package domain.model.boostrequest

import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import domain.model.simulator.plant.EcuCalibrationSnapshot
import replay.BinSweepPairs
import replay.RawXdf
import support.PrivateTestData
import support.RequiresPrivateTestData
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What full pedal asks for on a stock MED17 file, against the file's bytes read with [RawXdf]. */
@RequiresPrivateTestData
class Ds1FullPedalStockTest {
    private val pair = BinSweepPairs.all.first { it.platform == "MED17" && it.quick }

    @Test
    fun `the boost is KFMIRL's load for the pedal's torque under the limits, over fupsrls plus pbrints`() {
        val xdf = PrivateTestData.file(pair.xdfPath)
        val file = PrivateTestData.file(pair.binPath)
        val bytes = file.readBytes()
        val raw = RawXdf(xdf)
        fun table(symbol: String) = raw.tables.first { it.symbol == symbol }
        val pedal = table("AccPed_trqEng1_MAP[0]")
        val gearLimit = table("KFMDRLMXNMOT[0]")
        val limit = table("KLMDMXNMOT")
        val kfmirl = table("KFMIRL")
        val normalization = table("MDNORM").z.values(bytes).single().single()
        val top = pedal.otherAxis(bytes).values(bytes).flatten().last()
        val gears = gearLimit.otherAxis(bytes).values(bytes).flatten()
        val limitSpeeds = limit.speedAxis(bytes).values(bytes).flatten()
        val limitValues = limit.z.values(bytes).flatten()
        fun along(xs: List<Double>, ys: List<Double>, x: Double): Double {
            val above = xs.indexOfFirst { it >= x }
            if (above < 0) return ys.last()
            if (above == 0) return ys.first()
            val share = (x - xs[above - 1]) / (xs[above] - xs[above - 1])
            return ys[above - 1] + share * (ys[above] - ys[above - 1])
        }

        val definitions = xdf.inputStream().use { XdfParser.parseToList(it).second }
        val request = assertNotNull(
            Ds1FullPedal.of(EcuCalibrationSnapshot.fromBin(file, definitions, EcuPlatform.MED17))
        )
        val conditions = Ds1Conditions(baroMbar = 1013.0, fupsrls = 0.10, pbrintsMbar = 50.0)
        val speeds = pedal.speedAxis(bytes).values(bytes).flatten().filter { it >= 1500.0 }
        assertTrue(speeds.size > 5, "$speeds")
        for (rpm in speeds) {
            val share = pedal.at(bytes, top, rpm) / normalization * 100.0
            val torque = gears.maxOf { gear ->
                min(min(share, along(limitSpeeds, limitValues, rpm)), gearLimit.at(bytes, gear, rpm))
            }
            val expected = kfmirl.at(bytes, torque, rpm) / 0.10 + 50.0
            assertEquals(expected, assertNotNull(request.mbarAt(rpm, conditions)), 2.0, "at $rpm rpm")
        }
    }
}
