package domain.model.optimizer

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.api.EcuOptimizerAdapter
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The chain's target load is the file's own, row by row. The expected figures are read here from the BIN's bytes
 * (LDRXN_1_A: 16 rpm words at 0x1DCD4 × 0.25, 16 load words at 0x1DCF4 × 0.023438) and from the CSV logs' own
 * columns, not from MxT.
 */
class SignalChainFileTargetTest {

    private val module = EcuModules.forPlatform(EcuPlatform.ME7)
    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val logs = listOf("20180722_131032", "20200922_105012").map { File("example/me7/logs/me7/log_typical_$it.csv") }
    private val definitions = File("example/me7/xdf/8D0907551M-20190711.xdf").inputStream().use { XdfParser.parseToList(it).second }
    private val tables = bin.inputStream().use { BinParser.parseToList(it, definitions) }

    private class Row(val rpm: Double, val rlsol: Double, val rl: Double)

    private fun word(bytes: ByteArray, address: Int) =
        (bytes[address].toInt() and 0xFF) or ((bytes[address + 1].toInt() and 0xFF) shl 8)

    /** LDRXN as the file stores it, looked up the way the ECU does: linear between breakpoints, held outside them. */
    private fun ldrxn(rpm: Double): Double {
        val bytes = bin.readBytes()
        val x = (0 until 16).map { word(bytes, 0x1DCD4 + 2 * it) * 0.25 }
        val z = (0 until 16).map { word(bytes, 0x1DCF4 + 2 * it) * 0.023438 }
        if (rpm <= x.first()) return z.first()
        if (rpm >= x.last()) return z.last()
        val low = x.indexOfLast { it <= rpm }
        return z[low] + (z[low + 1] - z[low]) * (rpm - x[low]) / (x[low + 1] - x[low])
    }

    private fun wotRows(): List<Row> = logs.flatMap { log ->
        // ME7-Logger's own channel names, its units and its aliases head the columns; the preamble precedes them.
        val lines = log.readLines(Charsets.ISO_8859_1).dropWhile { !it.startsWith("TimeStamp,") }
        val names = lines.first().split(',').map { it.trim() }
        val (rpm, throttle, rlsol, rl) = listOf("nmot", "wdkba", "rlsol_w", "rl_w").map { name ->
            names.indexOf(name).also { assertTrue(it >= 0, "$name in ${log.name}: $names") }
        }.let { Columns(it[0], it[1], it[2], it[3]) }
        lines.drop(1).mapNotNull { line ->
            val cells = line.split(',').map { it.trim().toDoubleOrNull() }
            val values = listOf(rpm, throttle, rlsol, rl).map { cells.getOrNull(it) }
            if (values.any { it == null } || values[1]!! < 80.0) null else Row(values[0]!!, values[2]!!, values[3]!!)
        }
    }

    private data class Columns(val rpm: Int, val throttle: Int, val rlsol: Int, val rl: Int)

    private fun analyse(
        targetAt: ((OptimizerCalculator.WotLogEntry) -> OptimizerCalculator.FileTarget)?,
        typed: Double = 191.0,
    ): OptimizerCalculator.OptimizerResult {
        val parsed = module.logs.parseOptimizerLogs(files = logs, label = "two logs", minThrottleAngle = 80.0)
        return assertNotNull(
            module.optimizer.analyze(
                EcuOptimizerAdapter.AnalysisRequest(
                    values = parsed.me7FormatValues, kfldrlMap = null, kfldimxMap = null, kfpbrkMap = null,
                    ldrxnTarget = typed, targetAt = targetAt,
                )
            )
        )
    }

    private fun fileTargets(of: List<Pair<TableDefinition, Map3d>> = tables) = FileTargetLookup.of(EcuPlatform.ME7, of) {
        EcuCalibrationSnapshot.fromMapList(mapList = it, platform = EcuPlatform.ME7, label = "stock")
    }

    private fun chain(result: OptimizerCalculator.OptimizerResult): SignalChain.Chain =
        (SignalChain.build(result, EcuPlatform.ME7) as SignalChain.Outcome.Ready).chain

    private fun one(value: Double) = String.format(Locale.ROOT, "%.1f", value)

    @Test
    fun `the headline is the average load reached of the average LDRXN over the same rows`() {
        val rows = wotRows()
        assertEquals(1488, rows.size, "the pulls the figures below were worked out on")
        assertEquals("121.8", one(rows.map { it.rl }.average()))
        assertEquals("137.2", one(rows.map { ldrxn(it.rpm) }.average()))

        val headline = assertNotNull(chain(analyse(fileTargets())).headline)
        assertEquals("Average load reached 121.8 % of the 137.2 % target", headline.text)
    }

    @Test
    fun `torque judges every row against its own target, not the peak or a typed load`() {
        val above = wotRows().filter { it.rpm >= 3500.0 }
        fun capped(target: (Row) -> Double) = above.count { it.rlsol < 0.95 * target(it) }
        val bytes = bin.readBytes()
        val peak = (0 until 16).maxOf { word(bytes, 0x1DCF4 + 2 * it) * 0.023438 }
        assertEquals(456, above.size)
        assertEquals(listOf(6, 23, 69), listOf(capped { ldrxn(it.rpm) }, capped { peak }, capped { 191.0 }))

        val torque = chain(analyse(fileTargets())).links.single { it.id == SignalChain.LinkId.TORQUE }
        assertEquals(456 to 450, torque.totalRows to torque.okRows)
        assertEquals("6 of 456 WOT rows at or above 3500 rpm have rlsol below 95 % of LDRXN.", torque.finding)
    }

    @Test
    fun `a definition without a load LDRXN gives no target and judges no torque`() {
        // The same curve listed in PSI stays in the definition: it is not a load.
        val pressureOnly = tables.filterNot { (d, _) -> d.tableName.startsWith("LDRXN") && "PSI" !in d.tableDescription }
        assertTrue(pressureOnly.any { (d, _) -> d.tableName.startsWith("LDRXN") }, "the PSI view is left")

        val result = analyse(fileTargets(pressureOnly))
        val shown = chain(result)
        assertEquals("Average load reached 121.8 %", assertNotNull(shown.headline).text)
        assertNull(assertNotNull(shown.headline).target)
        val torque = shown.links.single { it.id == SignalChain.LinkId.TORQUE }
        assertEquals(0 to 0, torque.totalRows to torque.okRows)
        assertNull(torque.kicker)
        assertNull(result.suggestedMaps.kfmiop)
    }

    @Test
    fun `without a file lookup every row keeps the one typed target`() {
        val result = analyse(targetAt = null)
        assertEquals("Average load reached 121.8 % of the 191 % target", assertNotNull(chain(result).headline).text)
        assertTrue(result.wotEntries.all { it.fileTarget == null })
    }
}
