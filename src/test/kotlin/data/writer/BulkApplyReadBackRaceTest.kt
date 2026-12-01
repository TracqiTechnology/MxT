package data.writer

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.RkwTableWithData
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.TestMethodOrder
import support.GlobalTestStateSnapshot
import support.RequiresPrivateTestData
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Reproduces bug #7 (MxT real-world testing plan): a bulk "Apply to Selected"
 * of the MED17 404E rk_w tables on the Fuel Trim screen reports a mix of
 * successes and round-trip validation failures (e.g. "43 succeeded, 20 failed").
 *
 * Root cause under test: [BinWriter.writeBatch] validates every write by
 * decoding the staged image with [BinParser.parseToList] on the caller's
 * thread, while [BinParser.init]'s write-event collector re-parses the whole
 * BIN on a background coroutine after every committed write. Both paths
 * evaluate XDF equations on the single shared GraalJS engine held by
 * [BinParser]; only the two `parse()` call sites take `parseMutex`, the
 * writer's read-back does not. GraalJS permits one thread in the engine at a
 * time, so during a bulk apply the read-back races the background re-read,
 * `applyEquation` catches the resulting exception and silently returns RAW
 * values, and the read-back check fails with "Round-trip validation failed".
 *
 * Both tests are driven by the real 404E XDF + stock BIN fixtures.
 * The concurrency test runs first (ordered) because the end-to-end test
 * starts BinParser's background collectors, which cannot be stopped again.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@RequiresPrivateTestData
class BulkApplyReadBackRaceTest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        private val XDF_FILE = File(PROJECT_ROOT, "example/med17/404E/404E_normal.xdf")
        private val BIN_FILE = File(PROJECT_ROOT, "example/med17/404E/MED17_1_62_STOCK.bin")
    }

    private lateinit var globalState: GlobalTestStateSnapshot
    private lateinit var tableDefs: List<TableDefinition>
    private lateinit var rkwTables: List<RkwTableWithData>
    private lateinit var tmpBin: File

    // Correction grid shaped like a real 404E STFT/LTFT analysis with large
    // trims: rich (negative) at idle/low load, lean (positive) toward high
    // load — non-zero in every bin so every table actually changes.
    private val rpmBins = doubleArrayOf(800.0, 1600.0, 2400.0, 3200.0, 4000.0, 4800.0)
    private val loadBins = doubleArrayOf(20.0, 50.0, 80.0, 110.0, 140.0, 170.0)
    private val corrections = Array(rpmBins.size) { r ->
        DoubleArray(loadBins.size) { c -> -8.0 + 2.5 * ((r + c) % 7) }  // -8% .. +7%
    }

    @BeforeTest
    fun setUp() {
        globalState = GlobalTestStateSnapshot.capture()
        assertTrue(XDF_FILE.exists(), "404E XDF fixture missing: ${XDF_FILE.absolutePath}")
        assertTrue(BIN_FILE.exists(), "404E stock bin fixture missing: ${BIN_FILE.absolutePath}")

        val (_, defs) = XdfParser.parseToList(FileInputStream(XDF_FILE))
        tableDefs = defs
        val mapList = BinParser.parseToList(FileInputStream(BIN_FILE), defs)
        rkwTables = FuelTrimBulkApply.enumerateRkwTables(mapList)
        assertTrue(rkwTables.size >= 3, "expected multiple rk_w tables in 404E, got ${rkwTables.size}")

        tmpBin = File.createTempFile("mxt-bulk-race", ".bin")
        BIN_FILE.copyTo(tmpBin, overwrite = true)
    }

    @AfterTest
    fun tearDown() {
        BinParser.stopCollectorsForTesting()
        globalState.restore()
        tmpBin.delete()
    }

    // ─────────────────────────────────────────────────────────────────────
    // 1. The underlying defect: equation evaluation on BinParser's shared
    //    engine is not safe under concurrent parseToList calls.
    // ─────────────────────────────────────────────────────────────────────

    @Test
    @Order(1)
    fun `parseToList decodes identical values when called concurrently`() {
        val binBytes = BIN_FILE.readBytes()
        val defs = rkwTables.map { it.tableDefinition }
        // Serial baseline, computed before any concurrent engine use.
        val baseline = BinParser.parseToList(ByteArrayInputStream(binBytes), defs)

        val threadCount = 8
        val iterations = 10
        val errors = ConcurrentLinkedQueue<String>()
        val stop = AtomicBoolean(false)
        val barrier = CyclicBarrier(threadCount)

        val threads = (0 until threadCount).map { t ->
            thread(name = "rkw-decode-$t") {
                barrier.await()
                for (iteration in 0 until iterations) {
                    if (stop.get()) return@thread
                    val parsed = try {
                        BinParser.parseToList(ByteArrayInputStream(binBytes), defs)
                    } catch (e: Exception) {
                        errors.add("thread $t iteration $iteration: parseToList threw $e")
                        stop.set(true)
                        return@thread
                    }
                    for (i in defs.indices) {
                        val diff = firstDifference(baseline[i].second, parsed[i].second)
                        if (diff != null) {
                            errors.add(
                                "thread $t iteration $iteration: '${defs[i].tableName}' " +
                                    "decoded differently — $diff"
                            )
                            if (errors.size >= 20) stop.set(true)
                            break
                        }
                    }
                }
            }
        }
        threads.forEach { it.join() }

        assertTrue(
            errors.isEmpty(),
            "Decoding the same bytes with the same definitions must give identical values " +
                "from every thread ($threadCount threads × $iterations decodes). Got " +
                "${errors.size}+ mismatches:\n" + errors.take(10).joinToString("\n")
        )
    }

    /** Returns a description of the first differing value, or null when identical. */
    private fun firstDifference(expected: Map3d, actual: Map3d): String? {
        if (expected.xAxis.size != actual.xAxis.size) {
            return "x-axis size ${actual.xAxis.size} != ${expected.xAxis.size}"
        }
        for (i in expected.xAxis.indices) {
            if (expected.xAxis[i] != actual.xAxis[i]) {
                return "x[$i]: ${actual.xAxis[i]} != ${expected.xAxis[i]}"
            }
        }
        if (expected.yAxis.size != actual.yAxis.size) {
            return "y-axis size ${actual.yAxis.size} != ${expected.yAxis.size}"
        }
        for (i in expected.yAxis.indices) {
            if (expected.yAxis[i] != actual.yAxis[i]) {
                return "y[$i]: ${actual.yAxis[i]} != ${expected.yAxis[i]}"
            }
        }
        if (expected.zAxis.size != actual.zAxis.size) {
            return "z row count ${actual.zAxis.size} != ${expected.zAxis.size}"
        }
        for (r in expected.zAxis.indices) {
            if (expected.zAxis[r].size != actual.zAxis[r].size) {
                return "z[$r] col count ${actual.zAxis[r].size} != ${expected.zAxis[r].size}"
            }
            for (c in expected.zAxis[r].indices) {
                if (expected.zAxis[r][c] != actual.zAxis[r][c]) {
                    return "z[$r][$c]: ${actual.zAxis[r][c]} != ${expected.zAxis[r][c]}"
                }
            }
        }
        return null
    }

    // ─────────────────────────────────────────────────────────────────────
    // 2. The reported symptom: bulk apply over every 404E rk_w table with the
    //    production background re-read active fails round-trip validation for
    //    a subset of tables ("43 succeeded, 20 failed").
    // ─────────────────────────────────────────────────────────────────────

    @Test
    @Order(2)
    fun `bulk apply of all rkw tables with background re-read active writes every table`() {
        EcuPlatformPreference.platform = EcuPlatform.MED17
        XdfParser.setTableDefinitionsForTesting(tableDefs)
        BinFilePreferences.setFile(tmpBin)
        // Production wiring (Main.kt): after this, every committed write emits a
        // write event and BinParser re-parses the whole BIN on a background
        // coroutine — exactly what runs while the Fuel Trim screen bulk-applies.
        BinParser.init()

        // The same loop FuelTrimScreen's "Apply to Selected" runs (z-only writes).
        val failures = mutableListOf<String>()
        var succeeded = 0
        for (table in rkwTables) {
            try {
                val corrected = FuelTrimBulkApply.applyCorrections(
                    table.map, corrections, rpmBins, loadBins
                )
                val zOnly = Map3d(emptyArray(), emptyArray(), corrected.zAxis)
                BinWriter.write(tmpBin, table.tableDefinition, zOnly)
                succeeded++
            } catch (e: Exception) {
                failures.add("${table.metadata.tableName}: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        // Race-free byte-level verification: nothing outside the rk_w z regions
        // may change, whatever else happened.
        val stockBytes = BIN_FILE.readBytes()
        val afterBytes = tmpBin.readBytes()
        val zRegionBytes = mutableSetOf<Int>()
        for (table in rkwTables) {
            val z = table.tableDefinition.zAxis
            val rows = maxOf(z.rowCount, 1)
            val cols = maxOf(z.columnCount, 1)
            val total = rows * cols * (z.sizeBits / 8)
            for (b in z.address until z.address + total) zRegionBytes.add(b)
        }
        var outsideDiffs = 0
        for (i in stockBytes.indices) {
            if (i !in zRegionBytes && stockBytes[i] != afterBytes[i]) outsideDiffs++
        }

        assertTrue(
            failures.isEmpty() && outsideDiffs == 0,
            "Bulk apply of ${rkwTables.size} rk_w tables: $succeeded succeeded, " +
                "${failures.size} failed round-trip validation; $outsideDiffs bytes " +
                "outside the rk_w z regions changed. Failures:\n" +
                failures.take(10).joinToString("\n")
        )
    }
}
