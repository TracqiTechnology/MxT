package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.parser.bin.BinParser
import data.project.draft.WriteTarget
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.me7.Me7Checksum
import domain.model.med17.Med17Checksum
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.FileInputStream
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnderboostFaultTest {

    private class LinearGateway(private val slopes: Map<String, Pair<Double, ClosedFloatingPointRange<Double>>>) : BinWriteGateway {
        override val commitCount: StateFlow<Long> = MutableStateFlow(0L)
        override val writeTargetFlow: StateFlow<WriteTarget> = MutableStateFlow(WriteTarget.Refused("test"))
        override val lastChecksumStatus: StateFlow<BinWriter.ChecksumWriteStatus?> = MutableStateFlow(null)
        override fun resolveWriteTarget(): WriteTarget = WriteTarget.Refused("test")
        override fun writeToDraft(definition: TableDefinition, values: Map3d): BinWriteOutcome = BinWriteOutcome.Success
        override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome = BinWriteOutcome.Success
        override fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>) {}
        override fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) {}
        override fun changedCellCount(file: File, definition: TableDefinition, values: Map3d): Result<Int> = Result.success(0)
        override fun encodableRange(axis: AxisDefinition): ClosedFloatingPointRange<Double>? = slopes[axis.equation]?.second
        override fun decodeRaw(axis: AxisDefinition, raw: Long): Double = (slopes[axis.equation]?.first ?: 1.0) * raw
        override fun storedValue(axis: AxisDefinition, value: Double): Double {
            val (step, range) = slopes[axis.equation] ?: return value
            val clamped = value.coerceIn(range.start, range.endInclusive)
            return (clamped / step).roundToLong() * step
        }
        override fun fixMe7ChecksumFile(inputFile: File, outputFile: File) = error("unused")
        override fun fixMed17ChecksumFile(inputFile: File, outputFile: File, referenceFile: File?) = error("unused")
    }

    private fun axis(id: String, equation: String, unit: String, count: Int = 1): AxisDefinition =
        AxisDefinition(
            id = id,
            type = 0,
            address = 0x1000,
            indexCount = count,
            sizeBits = 8,
            rowCount = 1,
            columnCount = count,
            unit = unit,
            equation = equation,
            varId = "X",
            axisValues = emptyList()
        )

    private fun def(name: String, eq: String, unit: String, cols: Int = 1, desc: String = ""): TableDefinition =
        TableDefinition(
            tableName = name,
            tableDescription = desc,
            xAxis = if (cols > 1) axis("x", "5.0*X", "hPa", cols) else null,
            yAxis = null,
            zAxis = axis("z", eq, unit, cols)
        )

    private val gateway = LinearGateway(
        mapOf(
            "40.0*X" to (40.0 to 0.0..10200.0),
            "0.05*X" to (0.05 to 0.0..12.75),
            "10.0*X" to (10.0 to 0.0..2550.0),
            "20.0*X" to (20.0 to 0.0..5100.0),
            "0.75*X" to (0.75 to 0.0..191.25)
        )
    )

    private fun sampleMaps(
        baroAxis: Array<Double> = arrayOf(700.0, 1000.0),
        ndldrapuRpm: Array<Double> = arrayOf(3000.0, 2600.0),
        tdldra: Double = 1.50,
        edldrp: Double = 100.0,
        sdldrl: Double = 84.75
    ): UnderboostFaultMaps {
        val ndDef = def("NDLDRAPU", "40.0*X", "Upm", baroAxis.size)
        val ndMap = Map3d(baroAxis, emptyArray(), arrayOf(ndldrapuRpm))
        val tdDef = def("TDLDRA", "0.05*X", "s")
        val tdMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(tdldra)))
        val edDef = def("EDLDRP", "10.0*X", "hPa")
        val edMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(edldrp)))
        val sdDef = def("SDLDRL", "0.75*X", "%")
        val sdMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(sdldrl)))
        return UnderboostFaultMaps(ndDef to ndMap, tdDef to tdMap, edDef to edMap, sdDef to sdMap)
    }

    /** Build a linear-in-time WOT pull where boost stays short of request until [recoverAtRpm]. */
    private fun pullLog(
        rpms: List<Double>,
        dt: Double,
        recoverAtRpm: Double,
        baro: Double = 1000.0,
        reqHpa: Double = 2200.0,
        shortActHpa: Double = 1800.0,
        onTargetActHpa: Double = 2150.0
    ): Map<Header, List<Double>> {
        val times = rpms.indices.map { it * dt }
        val thr = rpms.map { 100.0 }
        val req = rpms.map { reqHpa }
        val act = rpms.map { r -> if (r < recoverAtRpm) shortActHpa else onTargetActHpa }
        val baros = rpms.map { baro }
        return mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to times,
            Header.RPM_COLUMN_HEADER to rpms,
            Header.THROTTLE_PLATE_ANGLE_HEADER to thr,
            Header.REQUESTED_PRESSURE_HEADER to req,
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to act,
            Header.BAROMETRIC_PRESSURE_HEADER to baros
        )
    }

    @Test
    fun `raises NDLDRAPU uniformly across all breakpoints to leave one third spare below TDLDRA`() {
        // 4-breakpoint NDLDRAPU so we prove all breakpoints shift uniformly (not assuming 2).
        val maps = sampleMaps(
            baroAxis = arrayOf(600.0, 750.0, 900.0, 1000.0),
            ndldrapuRpm = arrayOf(3200.0, 3000.0, 2800.0, 2600.0),
            tdldra = 1.50, // spare limit = 1.50 * 2/3 = 1.00 s
            edldrp = 100.0
        )
        // Pull from 2400 to 5000 rpm, 100 rpm every 0.10 s (1000 rpm/s).
        // Boost recovers at 4200 rpm (t = 1.80 s).
        // At file threshold 2600 rpm (t = 0.20 s): short for 1.80 - 0.20 = 1.60 s (> 1.00 s).
        // Clearing threshold: 4200 - 1000 * 1.00 = 3200 rpm (t = 0.80 s -> short for 1.00 s <= 1.00 s).
        // Shift = 3200 - 2600 = +600 rpm across all 4 breakpoints.
        val rpms = (24..50).map { it * 100.0 }
        val log = pullLog(rpms, dt = 0.10, recoverAtRpm = 4200.0, baro = 1000.0)

        val result = UnderboostFault.analyze(log, maps, gateway)

        assertTrue(result.ndldrapuMoved)
        assertFalse(result.tdldraMoved)
        assertEquals(listOf(3800.0, 3600.0, 3400.0, 3200.0), result.proposedNdldrapu!!.zAxis[0].toList())
        assertEquals(1.50, result.proposedTdldraSeconds!!, 1e-6)
        assertEquals(100.0, result.proposedEdldrpHpa!!, 1e-6)
        assertEquals(84.75, result.proposedSdldrlPct!!, 1e-6)
        assertEquals(3200.0, result.checkedFromRpm!!, 1e-6)
        assertEquals(1.00, result.worstShortSeconds!!, 1e-6)
    }

    @Test
    fun `lengthens TDLDRA and keeps NDLDRAPU when boost never reaches request in the pull`() {
        val maps = sampleMaps(tdldra = 1.50, edldrp = 100.0)
        // Pull 2600..4400 rpm (18 steps * 0.10 s = 1.80 s), boost NEVER comes within EDLDRP of request.
        // No RPM clears spareLimit -> keep NDLDRAPU [3000, 2600], lengthen TDLDRA to 1.80 / (2/3) = 2.70 s.
        val rpms = (26..44).map { it * 100.0 }
        val log = pullLog(rpms, dt = 0.10, recoverAtRpm = 9000.0, baro = 1000.0)

        val result = UnderboostFault.analyze(log, maps, gateway)

        assertFalse(result.ndldrapuMoved)
        assertTrue(result.tdldraMoved)
        assertEquals(listOf(3000.0, 2600.0), result.proposedNdldrapu!!.zAxis[0].toList())
        assertEquals(2.70, result.proposedTdldraSeconds!!, 1e-6)
    }

    @Test
    fun `lengthens TDLDRA when NDLDRAPU hits encodable ceiling before clearing`() {
        val maps = sampleMaps(tdldra = 1.50, edldrp = 100.0)
        val tightGateway = LinearGateway(
            mapOf(
                "40.0*X" to (40.0 to 0.0..3000.0),
                "0.05*X" to (0.05 to 0.0..12.75),
                "10.0*X" to (10.0 to 0.0..2550.0),
                "0.75*X" to (0.75 to 0.0..191.25)
            )
        )
        // Pull 2600..4400 rpm, recovers at 4200 rpm (short for 1.60 s at 2600 rpm).
        // Shifting NDLDRAPU from [3000, 2600] cannot raise 3000 past encodable max 3000 -> Case B!
        // Needed TDLDRA = 1.60 / (2/3) = 2.40 s.
        val rpms = (26..44).map { it * 100.0 }
        val log = pullLog(rpms, dt = 0.10, recoverAtRpm = 4200.0, baro = 1000.0)

        val result = UnderboostFault.analyze(log, maps, tightGateway)

        assertFalse(result.ndldrapuMoved)
        assertTrue(result.tdldraMoved)
        assertEquals(listOf(3000.0, 2600.0), result.proposedNdldrapu!!.zAxis[0].toList())
        assertEquals(2.40, result.proposedTdldraSeconds!!, 1e-6)
    }

    @Test
    fun `leaves both NDLDRAPU and TDLDRA untouched when logs already have one third spare`() {
        val maps = sampleMaps(tdldra = 1.50, edldrp = 100.0)
        // Short for 0.80 s at 2600 rpm (<= 1.00 s spare limit).
        val rpms = (24..50).map { it * 100.0 }
        val log = pullLog(rpms, dt = 0.10, recoverAtRpm = 3400.0, baro = 1000.0)

        val result = UnderboostFault.analyze(log, maps, gateway)

        assertFalse(result.ndldrapuMoved)
        assertFalse(result.tdldraMoved)
        val plan = UnderboostFault.planWrite(maps, result, null, null, null, null, gateway, binFile = null)
        assertIs<UnderboostFault.WritePlan.Unchanged>(plan)
    }

    @Test
    fun `resolves real 551M XDF maps, picks 5120 EDLDRP when hack5120 is on, and excludes TDLDRA2`() {
        val xdfFile = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val binFile = File("example/me7/bin/8D0907551M-0002.bin")
        val defs = FileInputStream(xdfFile).use { XdfParser.parseToList(it).second }
        val tables = BinParser.parseToList(FileInputStream(binFile), defs)

        val stock = UnderboostFaultMaps.resolve(tables, hack5120 = false)
        assertNotNull(stock.ndldrapu)
        assertNotNull(stock.tdldra)
        assertNotNull(stock.edldrp)
        assertNotNull(stock.sdldrl)
        assertEquals("TDLDRA", stock.tdldra!!.first.tableName.trim())
        assertEquals(100.0, UnderboostFault.scalarValue(stock.edldrp!!.second)!!, 1e-6)
        assertEquals(1.50, UnderboostFault.scalarValue(stock.tdldra!!.second)!!, 1e-6)
        assertEquals(84.75, UnderboostFault.scalarValue(stock.sdldrl!!.second)!!, 1e-6)
        assertEquals(listOf(3000.0, 2600.0), stock.ndldrapu!!.second.zAxis[0].toList())

        val h5120 = UnderboostFaultMaps.resolve(tables, hack5120 = true)
        assertEquals(200.0, UnderboostFault.scalarValue(h5120.edldrp!!.second)!!, 1e-6)

        // Confirm TDLDRA2 alone is never resolved as TDLDRA.
        val onlyTdldra2 = tables.filter { (d, _) -> d.tableName.trim().equals("TDLDRA2", ignoreCase = true) }
        assertTrue(onlyTdldra2.isNotEmpty(), "551M fixture should contain TDLDRA2")
        assertNull(UnderboostFaultMaps.resolve(onlyTdldra2, hack5120 = false).tdldra)
    }

    @Test
    fun `planWrite includes only changed maps and refuses unstorable values without clamping`() {
        val maps = sampleMaps(tdldra = 1.50, edldrp = 100.0, sdldrl = 84.75)

        // Unchanged -> WritePlan.Unchanged.
        val unchanged = UnderboostFault.planWrite(maps, null, null, null, null, null, gateway, null)
        assertIs<UnderboostFault.WritePlan.Unchanged>(unchanged)

        // Edit only TDLDRA to 2.00 -> batch contains ONLY TDLDRA.
        val onlyTd = UnderboostFault.planWrite(maps, null, null, "2.00", null, null, gateway, null)
        val ready = assertIs<UnderboostFault.WritePlan.Ready>(onlyTd)
        assertEquals(listOf("TDLDRA"), ready.names)
        assertEquals(1, ready.batch.size)
        assertEquals(2.00, UnderboostFault.scalarValue(ready.batch.single().second)!!, 1e-6)

        // Unstorable TDLDRA (99.0 > 12.75) -> refused, never clamped.
        val refused = UnderboostFault.planWrite(maps, null, null, "99.0", null, null, gateway, null)
        assertIs<UnderboostFault.WritePlan.Refused>(refused)
    }

    @Test
    fun `keeps NDLDRAPU at file threshold and sizes TDLDRA from worst short duration at that threshold when no shift clears`() {
        val maps = sampleMaps(tdldra = 1.50, edldrp = 100.0)
        // Tight ceiling on NDLDRAPU (max 3000 rpm): shift cannot raise [3000, 2600] above 3000,
        // even though starting at 3000 rpm would give a shorter short duration (1.60 s -> TDLDRA 2.40 s)
        // than starting at the file threshold 2600 rpm (2.00 s -> TDLDRA 3.00 s).
        val tightGateway = LinearGateway(
            mapOf(
                "40.0*X" to (40.0 to 0.0..3000.0),
                "0.05*X" to (0.05 to 0.0..12.75),
                "10.0*X" to (10.0 to 0.0..2550.0),
                "0.75*X" to (0.75 to 0.0..191.25)
            )
        )
        // Pull 2600..4800 rpm (0.10 s per 100 rpm), recovers at 4600 rpm.
        // At 2600 rpm: 2.00 s short -> TDLDRA = ceil(2.00 / (2/3)) = 3.00 s.
        // At 3000 rpm: 1.60 s short -> would have given 2.40 s, which would trip at the untouched 2600 rpm threshold.
        val rpms = (26..48).map { it * 100.0 }
        val log = pullLog(rpms, dt = 0.10, recoverAtRpm = 4600.0, baro = 1000.0)

        val result = UnderboostFault.analyze(log, maps, tightGateway)

        assertFalse(result.ndldrapuMoved)
        assertTrue(result.tdldraMoved)
        assertEquals(listOf(3000.0, 2600.0), result.proposedNdldrapu!!.zAxis[0].toList())
        assertEquals(2600.0, result.checkedFromRpm!!, 1e-6)
        assertEquals(2.00, result.worstShortSeconds!!, 1e-6)
        assertEquals(3.00, result.proposedTdldraSeconds!!, 1e-6)
    }
}
