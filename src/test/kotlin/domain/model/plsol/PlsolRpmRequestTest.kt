package domain.model.plsol

import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.model.load.EngineLoad
import domain.model.simulator.plant.EcuCalibrationSnapshot
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies [PlsolRpmCalculator] extraction of `LDRXN` / `LDRXNZK` RPM boost-request curves and
 * WOT RPM log point parsing against stock 551M fixtures and independent hand formulas.
 */
class PlsolRpmRequestTest {

    private val bin551m = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf551m = File("example/me7/xdf/8D0907551M-20190711.xdf")

    @Test
    fun `extractLdrxnCurves projects stock 551M LDRXN and LDRXNZK over RPM using Plsol pssol and EngineLoad`() {
        val defs = xdf551m.inputStream().use { XdfParser.parseToList(it) }.second
        val tables = bin551m.inputStream().use { BinParser.parseToList(it, defs) }

        val curves = PlsolRpmCalculator.extractLdrxnCurves(
            tables = tables,
            baroMbar = 1013.0,
            iatCelsius = 20.0,
            fallbackKfurl = 0.1037,
            displacementLiters = 2.7,
        )

        val ldrxn = assertNotNull(curves["LDRXN"], "Stock 551M XDF must expose LDRXN")
        assertNotNull(curves["LDRXNZK"], "Stock 551M XDF must expose LDRXNZK")
        assertTrue(ldrxn.rpmAxis.size >= 8, "Expected full 551M RPM axis, got ${ldrxn.rpmAxis.size}")

        val idx3000 = ldrxn.rpmAxis.indexOfFirst { kotlin.math.abs(it - 3000.0) < 1.0 }
        assertTrue(idx3000 >= 0, "Expected 3000 rpm breakpoint in ${ldrxn.rpmAxis}")

        val kfurlMap = tables.first { (d, _) ->
            d.tableName.equals("KFURL", ignoreCase = true) && "2x" !in d.tableDescription
        }.second
        val kfurlAt3000 = assertNotNull(EcuCalibrationSnapshot.lookup1dByRpm(kfurlMap, 3000.0))
        val loadAt3000 = ldrxn.loadPct[idx3000]

        val expectedAbsMbar = Plsol.pssol(1013.0, 1013.0, 20.0, 96.0, kfurlAt3000, loadAt3000)
        val expectedBoostPsi = (expectedAbsMbar - 1013.0) * 0.0145038
        val expectedAirflowGs = EngineLoad.getAirflow(loadAt3000 * 0.01, 3000.0, 2.7)
        val expectedHp = expectedAirflowGs / 0.75

        assertEquals(expectedAbsMbar, ldrxn.requestedAbsoluteMbar[idx3000], 1e-6)
        assertEquals(expectedBoostPsi, ldrxn.boostOverAmbientPsi()[idx3000].second, 1e-6)
        assertEquals(expectedAirflowGs, ldrxn.requestedAirflowGs[idx3000], 1e-6)
        assertEquals(expectedHp, ldrxn.requestedHorsepower[idx3000], 1e-6)
    }

    @Test
    fun `readWotRpmPoints filters WOT above 90 percent throttle and converts kg per h MAF to g per s`(@TempDir dir: Path) {
        val csv = dir.resolve("med9_wot.csv").toFile().apply {
            writeText(
                listOf(
                    "TIME,nmot_w,wdkba,pvdks_w,pus_w,rl_w,mshfm_w",
                    "sec.ms,1/min,% DK,hPa,hPa,%,kg/h",
                    "0.0,2500,45.0,1100.0,1000.0,60.0,180.0",
                    "0.1,3000,90.0,1900.0,1000.0,160.0,360.0",
                    "0.2,3500,95.0,2100.0,1000.0,185.0,540.0",
                    "0.3,4500,98.0,2250.0,1000.0,195.0,720.0",
                ).joinToString("\n") + "\n"
            )
        }

        val pts = PlsolRpmCalculator.readWotRpmPoints(listOf(csv))
        assertEquals(2, pts.size, "Only throttle > 90% rows should be returned")
        assertEquals(3500.0, pts[0].rpm, 1e-6)
        assertEquals(1100.0, pts[0].boostMbarOverAmbient, 1e-6)
        assertEquals(1100.0 * 0.0145038, pts[0].boostPsiOverAmbient, 1e-6)
        assertEquals(150.0, pts[0].airflowGs!!, 1e-6) // 540 kg/h / 3.6 = 150 g/s
        assertEquals(200.0, pts[0].horsepower!!, 1e-6) // 150 / 0.75 = 200 bhp
        assertEquals(4500.0, pts[1].rpm, 1e-6)
        assertEquals(1250.0, pts[1].boostMbarOverAmbient, 1e-6)
    }
}
