package data.writer

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.preferences.platform.EcuPlatformPreference
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.RkwTableWithData
import support.GlobalTestStateSnapshot
import support.RequiresPrivateTestData
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug #7 follow-up: a bulk rk_w apply that reports success must leave the
 * corrected values in the BIN file itself. Each table is decoded from the file
 * on disk straight after its write. No background collectors are started, so
 * the check is deterministic and leaves no parse running behind it.
 */
@RequiresPrivateTestData
class BulkApplyOnDiskValuesTest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        private val XDF_FILE = File(PROJECT_ROOT, "example/med17/404E/404E_normal.xdf")
        private val BIN_FILE = File(PROJECT_ROOT, "example/med17/404E/MED17_1_62_STOCK.bin")
        private const val TOLERANCE = 1e-4
    }

    private lateinit var globalState: GlobalTestStateSnapshot
    private lateinit var rkwTables: List<RkwTableWithData>
    private lateinit var tmpBin: File

    private val rpmBins = doubleArrayOf(800.0, 1600.0, 2400.0, 3200.0, 4000.0, 4800.0)
    private val loadBins = doubleArrayOf(20.0, 50.0, 80.0, 110.0, 140.0, 170.0)
    private val corrections = Array(rpmBins.size) { r ->
        DoubleArray(loadBins.size) { c -> -8.0 + 2.5 * ((r + c) % 7) }
    }

    @BeforeTest
    fun setUp() {
        globalState = GlobalTestStateSnapshot.capture()
        assertTrue(XDF_FILE.exists(), "404E XDF fixture missing: ${XDF_FILE.absolutePath}")
        assertTrue(BIN_FILE.exists(), "404E stock bin fixture missing: ${BIN_FILE.absolutePath}")

        val (_, defs) = XdfParser.parseToList(FileInputStream(XDF_FILE))
        rkwTables = FuelTrimBulkApply.enumerateRkwTables(
            BinParser.parseToList(FileInputStream(BIN_FILE), defs)
        )
        assertTrue(rkwTables.size >= 3, "expected multiple rk_w tables in 404E, got ${rkwTables.size}")

        tmpBin = File.createTempFile("mxt-bulk-ondisk", ".bin")
        BIN_FILE.copyTo(tmpBin, overwrite = true)
    }

    @AfterTest
    fun tearDown() {
        globalState.restore()
        tmpBin.delete()
    }

    @Test
    fun `every bulk-applied rkw table decodes from disk to the corrected values`() {
        EcuPlatformPreference.platform = EcuPlatform.MED17

        val problems = mutableListOf<String>()
        var cellsChangedFromStock = 0
        for (table in rkwTables) {
            val name = table.metadata.tableName
            val corrected = FuelTrimBulkApply.applyCorrections(
                table.map, corrections, rpmBins, loadBins
            )
            for (r in corrected.zAxis.indices) {
                for (c in corrected.zAxis[r].indices) {
                    if (abs(corrected.zAxis[r][c] - table.map.zAxis[r][c]) > TOLERANCE) {
                        cellsChangedFromStock++
                    }
                }
            }
            try {
                BinWriter.write(
                    tmpBin, table.tableDefinition,
                    Map3d(emptyArray(), emptyArray(), corrected.zAxis)
                )
            } catch (e: Exception) {
                problems.add("$name: write failed — ${e.message ?: e.javaClass.simpleName}")
                continue
            }
            val onDisk = BinParser.parseToList(
                ByteArrayInputStream(tmpBin.readBytes()), listOf(table.tableDefinition)
            ).single().second.zAxis
            if (onDisk.size != corrected.zAxis.size) {
                problems.add("$name: on-disk row count ${onDisk.size} != ${corrected.zAxis.size}")
                continue
            }
            cells@ for (r in corrected.zAxis.indices) {
                for (c in corrected.zAxis[r].indices) {
                    val want = corrected.zAxis[r][c]
                    val got = onDisk[r].getOrNull(c)
                    if (got == null || abs(got - want) > TOLERANCE) {
                        problems.add("$name: on-disk z[$r][$c] = $got, corrected value $want")
                        break@cells
                    }
                }
            }
        }

        assertTrue(
            cellsChangedFromStock > 0,
            "The correction grid must change at least one rk_w cell, or this test proves nothing"
        )
        assertTrue(
            problems.isEmpty(),
            "${problems.size} of ${rkwTables.size} rk_w tables do not hold the corrected values " +
                "on disk after a successful bulk apply:\n" + problems.take(10).joinToString("\n")
        )
    }
}
