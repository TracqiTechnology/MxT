package data.logs

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import support.TestCarFixture

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BoostAgreementTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    fun `revision boost reads the MED17 car time name in an MxT export`() {
        TestCarFixture(root = File(tempDir, "store")).use { fixture ->
            fixture.openCar(family = EcuPlatform.MED17)
            fixture.workspace.setLogHeader(Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER, "OtherClock")
            fixture.workspace.setMed17LogHeader(Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER, "Elapsed")
            val car = assertNotNull(fixture.openCar)
            val revision = RevisionLogStore.UNASSIGNED_REVISION
            val file = File(tempDir, "run.csv").apply {
                writeText("; MxT Logger Export\nElapsed,nmot_w,wdkba,ldtvm_w,pvdks_w,pus_w\n0.25,2800,90,30,1600,1000\n")
            }
            val stored = assertIs<ImportResult.Imported>(fixture.logLibrary.import(car, revision, listOf(file)).single()).log
            val request = RevisionLogAnalyzer.AnalysisRequest(
                car = car,
                referenceRevision = null,
                logsByRevision = mapOf(revision to listOf(stored)),
                headerConfig = LogChannelCheck.headerConfigFor(fixture.logLibrary.effectiveSettingsFor(car)),
                fuelDefinitions = emptyList(),
                revisionBins = emptyMap(),
            )
            val analyzer = RevisionLogAnalyzer()
            assertTrue(analyzer.computeMissing(request))
            val snapshot = analyzer.peekSnapshot(request)
            assertTrue(snapshot.ready)
            assertContentEquals(doubleArrayOf(600.0), snapshot.boostCells.getValue(stored.id).values.singleOrNull())
        }
    }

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
        assertEquals(9, cmp.sharedCells)
        assertEquals(1, cmp.outsideCells)
        assertFalse(cmp.differs)
    }

    @Test
    fun `half of the shared cells outside does not differ, and the same pair read the other way does`() {
        val august = gridOf(me7Log("log_typical_20200825_141742.csv"))
        val june = gridOf(me7Log("log_typical_20190623_172212.csv"))

        val augustOnCar = BoostAgreement.compare(reference = august, candidate = june)
        assertEquals(4, augustOnCar.sharedCells)
        assertEquals(2, augustOnCar.outsideCells)
        assertFalse(augustOnCar.differs, "strictly more than half is required")

        val juneOnCar = BoostAgreement.compare(reference = june, candidate = august)
        assertEquals(4, juneOnCar.sharedCells)
        assertEquals(3, juneOnCar.outsideCells)
        assertTrue(juneOnCar.differs)
    }

    @Test
    fun `real ME7 logs differ when more than half of the shared cells lie outside the car's spread`() {
        val cmp1 = BoostAgreement.compare(
            reference = gridOf(me7Log("log_typical_20190105_094614.csv")),
            candidate = gridOf(me7Log("log_typical_20190623_172212.csv")),
        )
        assertEquals(11, cmp1.sharedCells)
        assertEquals(8, cmp1.outsideCells)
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
    fun `real ME7 logs with no shared cell say nothing`() {
        val cmp = BoostAgreement.compare(
            reference = gridOf(me7Log("log_typical_20190105_094614.csv")),
            candidate = gridOf(me7Log("log_typical_20181230_101420.csv")),
        )
        assertEquals(0, cmp.sharedCells)
        assertFalse(cmp.differs)
    }

    @Test
    fun `a cell with two rows on either side is not shared`() {
        fun grid(vararg rows: Pair<Int, DoubleArray>) = BoostAgreement.RevisionBoostGrid(rows.toMap())
        val three = doubleArrayOf(900.0, 920.0, 940.0)
        val car = grid(1 to three, 2 to three, 3 to three, 4 to doubleArrayOf(900.0, 940.0))
        val high = doubleArrayOf(1400.0, 1420.0, 1440.0)

        val cmp = BoostAgreement.compare(car, grid(1 to high, 2 to high, 3 to doubleArrayOf(1400.0, 1440.0), 4 to high))

        assertEquals(2, cmp.sharedCells)
        assertFalse(cmp.differs, "two shared cells say nothing")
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
        assertEquals(9, cmp.sharedCells)
        assertEquals(1, cmp.outsideCells)
        assertFalse(cmp.differs)
    }

    @Test
    fun `a log without the duty column has no boost cells and still tells its pressure scale`() {
        // Throttle Handoff reads a log like this one, so its scale has to be known for pooling.
        val noDuty = File(tempDir, "no_duty.csv").apply {
            writeBytes(withoutColumn(me7Log("log_typical_20200825_141742.csv"), "ldtvm"))
        }
        val halved = File(tempDir, "no_duty_halved.csv").apply { writeBytes(halved5120(noDuty)) }

        val full = BoostAgreement.extractLogBoost(noDuty, LogKind.ME7LOGGER_CSV)
        val half = BoostAgreement.extractLogBoost(halved, LogKind.ME7LOGGER_CSV)

        assertTrue(full.cells.isEmpty() && half.cells.isEmpty())
        assertEquals(false, full.halfScale)
        assertEquals(true, half.halfScale)
    }

    @Test
    fun `boundary cases for shared count, tie, NaN rows, and DS1 CSV extraction`() {
        // 2 of 2 outside -> differs = false (< 3 shared cells)
        val refTwo = BoostAgreement.RevisionBoostGrid(
            mapOf(
                BoostAgreement.cellKey(4, 5) to doubleArrayOf(900.0, 950.0, 950.0),
                BoostAgreement.cellKey(5, 5) to doubleArrayOf(1000.0, 1050.0, 1050.0),
            )
        )
        val candTwo = BoostAgreement.RevisionBoostGrid(
            mapOf(
                BoostAgreement.cellKey(4, 5) to doubleArrayOf(1400.0, 1450.0, 1450.0),
                BoostAgreement.cellKey(5, 5) to doubleArrayOf(1500.0, 1550.0, 1550.0),
            )
        )
        val cmpTwo = BoostAgreement.compare(refTwo, candTwo)
        assertEquals(2, cmpTwo.sharedCells)
        assertEquals(2, cmpTwo.outsideCells)
        assertFalse(cmpTwo.differs)

        // 3 shared, 2 outside -> differs = true; 4 shared, 2 outside -> differs = false
        val refFour = BoostAgreement.RevisionBoostGrid(
            mapOf(
                BoostAgreement.cellKey(4, 5) to doubleArrayOf(900.0, 950.0, 950.0),
                BoostAgreement.cellKey(5, 5) to doubleArrayOf(1000.0, 1050.0, 1050.0),
                BoostAgreement.cellKey(6, 5) to doubleArrayOf(1100.0, 1150.0, 1150.0),
                BoostAgreement.cellKey(7, 5) to doubleArrayOf(1200.0, 1250.0, 1250.0),
            )
        )
        val candTie = BoostAgreement.RevisionBoostGrid(
            mapOf(
                BoostAgreement.cellKey(4, 5) to doubleArrayOf(1400.0, 1400.0, 1400.0), // outside
                BoostAgreement.cellKey(5, 5) to doubleArrayOf(1500.0, 1500.0, 1500.0), // outside
                BoostAgreement.cellKey(6, 5) to doubleArrayOf(1125.0, 1125.0, 1125.0), // inside
                BoostAgreement.cellKey(7, 5) to doubleArrayOf(1200.0, 1200.0, 1200.0), // on boundary -> inside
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
        val ds1Cells = BoostAgreement.extractBoostCells(ds1, LogKind.DS1_CSV)
        assertEquals(2, ds1Cells.size)
        assertEquals(1200.0, ds1Cells[BoostAgreement.binCell(3000.0, 60.0)]!!.single(), 1e-6)
        assertEquals(1350.0, ds1Cells[BoostAgreement.binCell(3500.0, 70.0)]!!.single(), 1e-6)
    }
}
