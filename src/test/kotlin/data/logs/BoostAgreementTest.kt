package data.logs

import data.contract.LogHeaderConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BoostAgreementTest {

    @TempDir
    lateinit var tempDir: File

    private fun me7Log(name: String): File =
        File("example/me7/logs/me7/$name").also { assertTrue(it.isFile, "Missing fixture: ${it.path}") }

    private fun gridOf(file: File, kind: LogKind = LogKind.ME7LOGGER_CSV): BoostAgreement.RevisionBoostGrid =
        BoostAgreement.RevisionBoostGrid(BoostAgreement.extractBoostCells(file, kind))

    @Test
    fun `real ME7 logs from same hardware agree when fewer than half of shared cells lie outside reference spread`() {
        val ref = gridOf(me7Log("log_typical_20200922_105012.csv"))
        val cand = gridOf(me7Log("log_typical_20180722_131032.csv"))

        assertEquals(710, ref.sampleCount)
        assertEquals(25, ref.cellCount)
        assertEquals(778, cand.sampleCount)
        assertEquals(39, cand.cellCount)

        val cmp = BoostAgreement.compare(ref, cand)
        assertEquals(12, cmp.sharedCells)
        assertEquals(3, cmp.outsideCells)
        assertFalse(cmp.differs)
    }

    @Test
    fun `exact 50 percent outside cells on real ME7 logs does not differ`() {
        val ref = gridOf(me7Log("log_typical_20200922_105012.csv"))
        val cand = gridOf(me7Log("log_typical_20190105_094614.csv"))

        val cmp = BoostAgreement.compare(ref, cand)
        assertEquals(14, cmp.sharedCells)
        assertEquals(7, cmp.outsideCells)
        assertFalse(cmp.differs, "strictly more than half required: 7 of 14 must agree")
    }

    @Test
    fun `real ME7 logs with shifted boost response differ when more than half of shared cells lie outside spread`() {
        val cmp1 = BoostAgreement.compare(
            reference = gridOf(me7Log("log_typical_20190105_094614.csv")),
            candidate = gridOf(me7Log("log_typical_20190623_172212.csv")),
        )
        assertEquals(17, cmp1.sharedCells)
        assertEquals(14, cmp1.outsideCells)
        assertTrue(cmp1.differs)

        val cmp2 = BoostAgreement.compare(
            reference = gridOf(me7Log("log_typical_20200922_105012.csv")),
            candidate = gridOf(me7Log("log_typical_20181230_101420.csv")),
        )
        assertEquals(3, cmp2.sharedCells)
        assertEquals(3, cmp2.outsideCells)
        assertTrue(cmp2.differs)
    }

    @Test
    fun `fewer than three shared cells on real ME7 logs says nothing`() {
        val cmp = BoostAgreement.compare(
            reference = gridOf(me7Log("log_typical_20190105_094614.csv")),
            candidate = gridOf(me7Log("log_typical_20181230_101420.csv")),
        )
        assertEquals(1, cmp.sharedCells)
        assertFalse(cmp.differs, "fewer than 3 shared cells must never flag Boost differs")
    }

    @Test
    fun `raw 5120 half-scale ME7 log compares in physical hPa against unscaled physical log`() {
        val physicalSrc = me7Log("log_typical_20180722_131032.csv")
        val halved = File(tempDir, "halved_5120.csv")
        // Halve pvdks_w and pus_w in the real log to simulate a raw unscaled 5120 .ecu definition.
        val lines = physicalSrc.readLines(Charsets.ISO_8859_1)
        val namesIdx = lines.indexOfFirst { it.trim().startsWith("TimeStamp", ignoreCase = true) }
        assertTrue(namesIdx >= 0)
        val headers = lines[namesIdx].split(',').map { it.trim() }
        val boostIdx = headers.indexOf("pvdks_w")
        val baroIdx = headers.indexOf("pus_w")
        assertTrue(boostIdx >= 0 && baroIdx >= 0)

        halved.bufferedWriter(Charsets.ISO_8859_1).use { out ->
            for (i in lines.indices) {
                if (i <= namesIdx + 2) {
                    out.write(lines[i])
                    out.newLine()
                } else {
                    val parts = lines[i].split(',').toMutableList()
                    if (parts.size > maxOf(boostIdx, baroIdx)) {
                        val b = parts[boostIdx].trim().toDoubleOrNull()
                        val p = parts[baroIdx].trim().toDoubleOrNull()
                        if (b != null && p != null) {
                            parts[boostIdx] = "%.3f".format(java.util.Locale.ROOT, b / 2.0)
                            parts[baroIdx] = "%.3f".format(java.util.Locale.ROOT, p / 2.0)
                        }
                    }
                    out.write(parts.joinToString(","))
                    out.newLine()
                }
            }
        }

        val ref = gridOf(me7Log("log_typical_20200922_105012.csv"))
        val cand5120 = gridOf(halved)
        val cmp = BoostAgreement.compare(ref, cand5120)
        assertEquals(12, cmp.sharedCells)
        assertEquals(3, cmp.outsideCells)
        assertFalse(cmp.differs)
    }

    @Test
    fun `boundary cases for shared count, tie, NaN rows, and DS1 CSV extraction`() {
        // 2 of 2 outside -> differs = false (< 3 shared cells)
        val refTwo = BoostAgreement.RevisionBoostGrid(
            mapOf(
                BoostAgreement.cellKey(4, 5) to doubleArrayOf(900.0, 950.0),
                BoostAgreement.cellKey(5, 5) to doubleArrayOf(1000.0, 1050.0),
            )
        )
        val candTwo = BoostAgreement.RevisionBoostGrid(
            mapOf(
                BoostAgreement.cellKey(4, 5) to doubleArrayOf(1400.0, 1450.0),
                BoostAgreement.cellKey(5, 5) to doubleArrayOf(1500.0, 1550.0),
            )
        )
        val cmpTwo = BoostAgreement.compare(refTwo, candTwo)
        assertEquals(2, cmpTwo.sharedCells)
        assertEquals(2, cmpTwo.outsideCells)
        assertFalse(cmpTwo.differs)

        // 3 shared, 2 outside -> differs = true; 4 shared, 2 outside -> differs = false
        val refFour = BoostAgreement.RevisionBoostGrid(
            mapOf(
                BoostAgreement.cellKey(4, 5) to doubleArrayOf(900.0, 950.0),
                BoostAgreement.cellKey(5, 5) to doubleArrayOf(1000.0, 1050.0),
                BoostAgreement.cellKey(6, 5) to doubleArrayOf(1100.0, 1150.0),
                BoostAgreement.cellKey(7, 5) to doubleArrayOf(1200.0, 1250.0),
            )
        )
        val candTie = BoostAgreement.RevisionBoostGrid(
            mapOf(
                BoostAgreement.cellKey(4, 5) to doubleArrayOf(1400.0), // outside
                BoostAgreement.cellKey(5, 5) to doubleArrayOf(1500.0), // outside
                BoostAgreement.cellKey(6, 5) to doubleArrayOf(1125.0), // inside
                BoostAgreement.cellKey(7, 5) to doubleArrayOf(1200.0), // on boundary -> inside
            )
        )
        val cmpTie = BoostAgreement.compare(refFour, candTie)
        assertEquals(4, cmpTie.sharedCells)
        assertEquals(2, cmpTie.outsideCells)
        assertFalse(cmpTie.differs)

        // DS1 CSV with NaN/partial-throttle rows and pvdg1_w + pu_w
        val ds1 = File(tempDir, "ds1.csv").apply {
            writeText(
                "DS1 firmware:1.0,VIN1,MED17,Modified,Last flash:/sd/a.bin\n" +
                    "Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),WG(tvldste_w) (%),Pre-throttle(pvdg1_w) (hPa),Baro(pu_w) (hPa)\n" +
                    "0.1,3000,99.0,60.0,2200.0,1000.0\n" +
                    "0.2,3000,45.0,60.0,1500.0,1000.0\n" + // partial throttle ignored
                    "0.3,3000,99.0,60.0,NaN,1000.0\n" + // NaN ignored
                    "0.4,3500,95.0,70.0,2350.0,1000.0\n"
            )
        }
        val ds1Cells = BoostAgreement.extractBoostCells(ds1, LogKind.DS1_CSV, LogHeaderConfig.DEFAULT)
        assertEquals(2, ds1Cells.size)
        assertEquals(1200.0, ds1Cells[BoostAgreement.binCell(3000.0, 60.0)]!!.single(), 1e-6)
        assertEquals(1350.0, ds1Cells[BoostAgreement.binCell(3500.0, 70.0)]!!.single(), 1e-6)
    }
}
