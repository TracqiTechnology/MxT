package domain.model.optimizer

import domain.model.optimizer.OptimizerCalculator.WotLogEntry
import support.publicSteadyDutyMe7Logs
import java.io.File
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KfldimxPublicHitAudit {
    // One-based CSV line numbers from the independent #710 tally, in the fixture list's order.
    private val heldLines = listOf(
        listOf(5553..5554, 5719..5719),
        emptyList(),
        listOf(6216..6217, 12890..12890),
        listOf(4855..4855, 4918..4918, 9752..9757),
        listOf(501..505, 1395..1402, 1404..1408),
        emptyList(),
        listOf(
            3304..3307, 3401..3401, 3407..3424, 4869..4869, 4876..4899, 4901..4903, 5692..5697,
            5768..5777, 9467..9468, 9565..9576, 10637..10642, 10727..10735, 27451..27452,
            32873..32873, 32877..32878, 33535..33542, 34982..34983,
        ),
        emptyList(),
        emptyList(),
        listOf(
            3349..3350, 3357..3360, 3363..3363, 3376..3377, 8235..8235, 8237..8239,
            8258..8258, 11552..11553, 14983..14987,
        ),
        emptyList(),
        emptyList(),
    )

    @Test
    fun `the twelve public logs keep the same runs and exact hits before binning`() {
        // Inspect selected rows before the ten-hit gate and bin/duty filters without exposing a new API.
        val type = Class.forName("domain.model.optimizer.OptimizerMapSuggesters")
        val selector = type.getField("INSTANCE").get(null)
        val select = type.getDeclaredMethod(
            "steadyDutyRows", List::class.java, Double::class.javaPrimitiveType, Double::class.javaPrimitiveType,
        ).apply { isAccessible = true }

        var runs = 0
        var hits = 0
        var keptRuns = 0
        var keptHits = 0
        var longRuns = 0
        assertEquals(12, publicSteadyDutyMe7Logs.size)
        for ((fileIndex, path) in publicSteadyDutyMe7Logs.withIndex()) {
            val rows = readRows(File(path))
            val identities = IdentityHashMap<WotLogEntry, Int>()
            rows.forEach { (line, row) -> identities[row] = line }
            val kept = (select.invoke(selector, rows.map { it.second }, 30.0, 1.0) as List<*>).map {
                val hit = checkNotNull(it)
                val entry = hit.javaClass.getDeclaredMethod("getEntry").apply { isAccessible = true }.invoke(hit)
                identities.getValue(entry as WotLogEntry)
            }
            val expected = heldLines[fileIndex].flatMap { it.toList() }
            assertEquals(expected, kept, path)
            keptHits += kept.size

            for (pull in rows.splitAt { _, next -> next.second.startsNewPull }) {
                val tracking = pull.withIndex().filter { (_, hit) ->
                    val row = hit.second
                    row.actualMap > row.barometricPressure && abs(row.actualMap - row.requestedMap) <= 30.0
                }
                for (run in tracking.splitAt { a, b -> b.index - a.index > 2 }) {
                    runs++
                    hits += run.size
                    val lines = run.map { it.value.first }
                    val first = run.first().value.second.timestampSec!!
                    val last = run.last().value.second.timestampSec!!
                    if (lines.all { it in kept }) keptRuns++
                    if (last - first >= 0.35 - 1e-9) {
                        longRuns++
                        assertTrue(lines.all { it in kept }, "$path holds every line in $lines")
                    }
                }
            }
        }
        assertEquals(listOf(38, 184, 33, 164, 7), listOf(runs, hits, keptRuns, keptHits, longRuns))
    }

    private fun readRows(file: File): List<Pair<Int, WotLogEntry>> {
        val lines = file.readLines(Charsets.ISO_8859_1)
        val header = lines.indexOfFirst { it.startsWith("TimeStamp,") }
        check(header >= 0) { "Missing ME7 header in ${file.name}" }
        val columns = lines[header].split(',').map(String::trim)
        val setpoint = if ("plsol_w" in columns) "plsol_w" else "plsol"
        var previous: WotLogEntry? = null
        return lines.drop(header + 1).mapIndexedNotNull { index, line ->
            val cells = line.split(',')
            fun number(name: String) = cells.getOrNull(columns.indexOf(name))?.trim()?.toDoubleOrNull()
            val angle = number("wdkba") ?: return@mapIndexedNotNull null
            if (angle < 80.0) {
                previous = null
                return@mapIndexedNotNull null
            }
            val time = number("TimeStamp") ?: return@mapIndexedNotNull null
            val rpm = number("nmot") ?: return@mapIndexedNotNull null
            val ambient = number("pus_w") ?: return@mapIndexedNotNull null
            val actual = number("pvdks_w") ?: return@mapIndexedNotNull null
            val duty = number("ldtvm") ?: return@mapIndexedNotNull null
            val request = number(setpoint)?.takeIf { it > 0.0 } ?: return@mapIndexedNotNull null
            val gear = number("gangi")?.toInt()?.takeIf { it > 0 }
            val last = previous
            val starts = last == null || rpm < last.rpm - 400.0 || time < last.timestampSec!! ||
                (gear != null && last.gear != null && gear != last.gear)
            val row = WotLogEntry(
                rpm = rpm, requestedLoad = 0.0, actualLoad = 0.0, requestedMap = request, actualMap = actual,
                barometricPressure = ambient, wgdc = duty, throttleAngle = angle, timestampSec = time, gear = gear,
                loggedRelativeRequest = number("plsolr_w") ?: request - ambient, startsNewPull = starts,
            )
            previous = row
            header + index + 2 to row
        }
    }

    private fun <T> List<T>.splitAt(boundary: (T, T) -> Boolean): List<List<T>> {
        if (isEmpty()) return emptyList()
        val starts = listOf(0) + (1 until size).filter { boundary(this[it - 1], this[it]) }
        return (starts + size).zipWithNext { start, end -> subList(start, end) }
    }
}
