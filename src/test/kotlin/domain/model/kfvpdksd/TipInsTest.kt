package domain.model.kfvpdksd

import data.contract.Me7LogFileContract.Header
import data.parser.me7log.Me7LogParser
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * How a tip-in is found: pssol_w passes pvdks_w from below, and the ratio pvdks_w / pus_w is read a window later.
 * Every expected number here is read off the hand-built rows.
 */
class TipInsTest {

    private class Row(val time: Double, val request: Double, val boost: Double, val rpm: Double = 3000.0, val baro: Double = 1000.0)

    private fun log(rows: List<Row>): Map<Header, List<Double>> = mapOf(
        Header.TIME_STAMP_COLUMN_HEADER to rows.map { it.time },
        Header.RPM_COLUMN_HEADER to rows.map { it.rpm },
        Header.BAROMETRIC_PRESSURE_HEADER to rows.map { it.baro },
        Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to rows.map { it.boost },
        Header.REQUESTED_PRESSURE_HEADER to rows.map { it.request },
    )

    /** At 0.2 s the request jumps from 900 to 2000; the boost then climbs 100 hPa every 0.1 s from 1000. */
    private fun tipIn(rows: Int = 14, request: (Int) -> Double = { if (it < 2) 900.0 else 2000.0 }) =
        List(rows) { i -> Row(i * 0.1, request(i), if (i <= 2) 1000.0 else 1000.0 + (i - 2) * 100.0, rpm = 2000.0 + i * 100) }

    @Test
    fun `the ratio is read at the end of the window, and the boost arrives a second after the request`() {
        val found = TipIns.find(log(tipIn()), 0.5).single()
        assertEquals(0.2, found.startTime, 1e-9)
        assertEquals(1.5, found.ratio, 1e-9) // 1500 hPa at 0.7 s over 1000 hPa
        assertEquals(500.0, found.boost, 1e-9)
        assertEquals(2700.0, found.rpm, 1e-6) // nmot at 0.7 s
        assertEquals(1.0, found.spoolSeconds!!, 1e-9) // 2000 hPa is there at 1.2 s
    }

    @Test
    fun `between two samples the pressure is read linearly`() {
        assertEquals(1.25, TipIns.find(log(tipIn()), 0.25).single().ratio, 1e-9)
    }

    @Test
    fun `a lift inside the window is thrown out`() {
        val lifted = tipIn { i -> if (i < 2) 900.0 else if (i < 5) 2000.0 else 1900.0 }
        assertEquals(emptyList(), TipIns.find(log(lifted), 0.5))
    }

    @Test
    fun `a request hovering on the boost at cruise is thrown out`() {
        val hover = tipIn { i -> if (i < 2) 900.0 else 1099.0 }
        assertEquals(emptyList(), TipIns.find(log(hover).let { it + (Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(14) { 1000.0 }) }, 0.5))
        val enough = tipIn { i -> if (i < 2) 900.0 else 1100.0 }
        val flat = log(enough) + (Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(14) { 1000.0 })
        assertEquals(1, TipIns.find(flat, 0.5).size)
    }

    @Test
    fun `a gap, a time running backwards, a log ending and a broken ambient pressure give no tip-in`() {
        fun moved(from: Int, by: Double) = tipIn().mapIndexed { i, r ->
            Row(if (i >= from) r.time + by else r.time, r.request, r.boost, r.rpm)
        }
        assertEquals(emptyList(), TipIns.find(log(moved(5, 1.0)), 0.5), "a gap of 1.1 s")
        assertEquals(1, TipIns.find(log(moved(5, 0.89)), 1.9).size, "a step of 0.99 s is no gap")
        assertEquals(emptyList(), TipIns.find(log(moved(5, -0.3)), 0.5), "time runs backwards")
        assertEquals(emptyList(), TipIns.find(log(tipIn(rows = 7)), 0.5), "the log ends 0.1 s early")
        val noAmbient = log(tipIn()) + (Header.BAROMETRIC_PRESSURE_HEADER to List(14) { 0.0 })
        assertEquals(emptyList(), TipIns.find(noAmbient, 0.5))
    }

    /** A 5120 hack logs half the pressures, told by an ambient pressure near 500 hPa: boost and rise are doubled back. */
    @Test
    fun `on 5120 logs the boost and the request's rise are read doubled`() {
        fun halved(rows: List<Row>) = log(rows.map { Row(it.time, it.request / 2, it.boost / 2, it.rpm, it.baro / 2) })
        val found = TipIns.find(halved(tipIn()), 0.5).single()
        assertEquals(1.5, found.ratio, 1e-9)
        assertEquals(500.0, found.boost, 1e-9)

        fun flat(request: Double) = halved(List(14) { Row(it * 0.1, if (it < 2) 900.0 else request, 1000.0) })
        assertEquals(1, TipIns.find(flat(1100.0), 0.5).size, "50 logged hPa are a rise of 100")
        assertEquals(emptyList(), TipIns.find(flat(1099.0), 0.5))
    }

    @Test
    fun `a log without pssol_w has no tip-ins`() {
        assertEquals(emptyList(), TipIns.find(log(tipIn()) - Header.REQUESTED_PRESSURE_HEADER, 0.5))
    }

    private fun csv(directory: Path, name: String, rows: List<Row>): File = directory.resolve(name).toFile().apply {
        writeText(
            "TIME,nmot,wdkba,pus_w,pvdks_w,pssol_w\n" +
                rows.joinToString("\n") { "${it.time},${it.rpm},50,${it.baro},${it.boost},${it.request}" } + "\n"
        )
    }

    /** The parser joins the files: the request rising from one file's last row to the next file's first is no tip-in. */
    @Test
    fun `no tip-in starts across the join of two logs`(@TempDir directory: Path) {
        val first = csv(directory, "a.csv", List(10) { Row(it * 0.1, 900.0, 1000.0) })
        val second = csv(directory, "b.csv", List(10) { Row(1.0 + it * 0.1, 2000.0, 1000.0 + it * 100) })
        val joined = Me7LogParser().parseLogFiles(Me7LogParser.LogType.KFVPDKSD, listOf(first, second)) { _, _ -> }

        assertEquals(20, joined.getValue(Header.REQUESTED_PRESSURE_HEADER).size)
        assertEquals(emptyList(), TipIns.find(joined, 0.5))
    }

    /** The first log ends inside a tip-in's window, and the next one's time starts again. */
    @Test
    fun `a log that ends inside a window takes no tip-in from the next log`(@TempDir directory: Path) {
        val first = csv(directory, "a.csv", List(10) { Row(it * 0.1, if (it < 7) 900.0 else 2000.0, 1000.0) })
        val second = csv(directory, "b.csv", tipIn())
        val joined = Me7LogParser().parseLogFiles(Me7LogParser.LogType.KFVPDKSD, listOf(first, second)) { _, _ -> }

        assertEquals(0.2, TipIns.find(joined, 0.5).single().startTime, 1e-9)
    }

    /** The crossing can lie between a log's first two samples, also where another log comes before it. */
    @Test
    fun `a tip-in that starts on a log's second sample is found`(@TempDir directory: Path) {
        val early = csv(directory, "early.csv", tipIn { i -> if (i < 1) 900.0 else 2000.0 })
        val before = csv(directory, "before.csv", List(10) { Row(it * 0.1, 900.0, 1000.0) })
        fun found(vararg files: File) = TipIns.find(
            Me7LogParser().parseLogFiles(Me7LogParser.LogType.KFVPDKSD, files.toList()) { _, _ -> }, 0.5,
        ).single()

        // Asked at 0.1 s, so read at 0.6 s: 1400 hPa over 1000 hPa.
        val alone = found(early)
        assertEquals(0.1, alone.startTime, 1e-9)
        assertEquals(1.4, alone.ratio, 1e-9)
        assertEquals(0.1, found(before, early).startTime, 1e-9)
    }

    /** "Base-spring only" leaves out the rows above its duty: a tip-in that reads one is not measured. */
    @Test
    fun `with a duty ceiling a tip-in that reads a row above it is thrown out`() {
        // Asked at 0.2 s: the rows from 0.1 s to 0.7 s are read.
        fun found(high: Int, duty: Double = 60.0, ceiling: Double? = 5.0) = TipIns.find(
            log(tipIn()) + (Header.WASTEGATE_DUTY_CYCLE_HEADER to List(14) { if (it == high) duty else 0.0 }),
            0.5, ceiling,
        ).size

        for (row in listOf(1, 2, 4, 7)) assertEquals(0, found(row), "row $row")
        assertEquals(1, found(0), "before the request")
        assertEquals(1, found(8), "after the window")
        assertEquals(1, found(4, duty = 5.0), "at the ceiling")
        assertEquals(1, found(4, duty = Double.NaN), "a duty that cannot be read")
        assertEquals(1, found(4, ceiling = null))
    }

    @Test
    fun `a log without the pssol_w column still loads, beside one that has it`(@TempDir directory: Path) {
        val without = directory.resolve("plain.csv").toFile().apply {
            writeText("TIME,nmot,wdkba,pus_w,pvdks_w\n0.0,2000,99,1000,1500\n0.1,2100,99,1000,1600\n")
        }
        val with = csv(directory, "asked.csv", tipIn())
        val joined = Me7LogParser().parseLogFiles(Me7LogParser.LogType.KFVPDKSD, listOf(without, with)) { _, _ -> }

        assertEquals(16, joined.getValue(Header.TIME_STAMP_COLUMN_HEADER).size)
        assertEquals(16, joined.getValue(Header.REQUESTED_PRESSURE_HEADER).size)
        assertEquals(1, TipIns.find(joined, 0.5).size)
    }
}
