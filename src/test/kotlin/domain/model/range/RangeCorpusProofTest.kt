package domain.model.range

import data.adapter.FileBinWriteGateway
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.sharedaxis.AxisFamilies
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import ecu.registry.EcuModules
import kotlinx.coroutines.flow.MutableStateFlow
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import java.time.Instant
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Range on the private MED17 files.
 *
 * The expected rows and harms come from two scripts that share no code with MxT. The proof of the write reads the
 * written file back and compares it with the file before, through a linear interpolation written here.
 */
@RequiresPrivateTestData
class RangeCorpusProofTest {

    private val module = EcuModules.forPlatform(EcuPlatform.MED17)
    private val remainingRange = module.workflow.range!!
    // The solver's historical fuel cases still pin the ranking when Fuel Trim calls it.
    private val spec = remainingRange.copy(
        axes = remainingRange.axes + RangeAxisSpec(
            "fuel-mass-load", "Load axis", RangeQuantity.LOAD, "%", RangeAnchorAxis.X,
            anchors = { tables -> FuelTrimBulkApply.enumerateRkwTables(tables).map { it.tableDefinition to it.map } },
            missingMapName = "rk_w", previewTitle = "Fuel mass factor",
        ),
    )

    private class Corpus(val bin: File, val definitions: List<TableDefinition>) {
        val gateway = FileBinWriteGateway(
            writeTargetFlow = MutableStateFlow(WriteTarget.ToDraft(Draft("car", 1, 0, bin, Instant.EPOCH))),
            knownDefinitionsProvider = { definitions },
        )

        fun tables(of: List<TableDefinition> = definitions): List<Pair<TableDefinition, Map3d>> =
            FileInputStream(bin).use { BinParser.parseToList(it, of) }

        fun calibration() = CalibrationState(tables = tables(), tableDefinitions = definitions, binFile = bin)
    }

    private fun corpus(folder: String, xdf: String, stock: String): Corpus {
        val copy = File.createTempFile("range-$folder", ".bin").apply { deleteOnExit() }
        PrivateTestData.file("example/med17/$folder/$stock").copyTo(copy, overwrite = true)
        val definitions = FileInputStream(PrivateTestData.file("example/med17/$folder/$xdf"))
            .use { XdfParser.parseToList(it).second }
        return Corpus(copy, definitions)
    }

    private fun daza() = corpus("404E", "404E_normal.xdf", "MED17_1_62_STOCK.bin")
    private fun dnwa() = corpus("404H", "404H_normal.xdf", "MED17_1_62_STOCK.bin")
    private fun evo() = corpus("404L", "404L_normal.xdf", "MED17_1_62_8S0907404L__0001_STOCK.bin")

    // ── R1: the expected rows ────────────────────────────────────────────

    /** Kept old upper breakpoints, counted from 1, and the harm of the plain stretch and of the proposed row. */
    private data class Expected(
        val positions: List<Int>,
        val baseline: Double,
        val proposed: Double,
        val between: Int = 1,
    )

    private val kinds = mapOf(
        "ignition-load" to RangeMapKind.IGNITION,
        "lambda-target-load" to RangeMapKind.LAMBDA_TARGET,
        "fuel-mass-load" to RangeMapKind.FUEL_MASS,
    )

    private fun maps(storage: RangeStorage) =
        storage.readers.map { RangeMapOnAxis(it.kind, it.definition.zAxis, it.map, it.along) }

    /** Checks every storage of the row [id]; [expected] picks by the harm the plain stretch does. */
    private fun assertProposal(
        corpus: Corpus,
        name: String,
        id: String,
        top: Double,
        storageCount: Int,
        expected: (rank: Int) -> Expected,
    ) {
        val calibration = corpus.calibration()
        val axis = RangeAxes.find(spec, calibration.definitionsInBin, calibration.tables).single { it.spec.id == id }
        assertEquals(storageCount, axis.storages.size, "$name $id storages")
        val kind = kinds.getValue(id)
        val proposals = axis.storages.map { storage ->
            val table = storage.owner.first.tableName
            storage to RangeRow.propose(storage.breakpoints, top, storage.axis, table, maps(storage)).getOrThrow()
        }.sortedByDescending { it.second.baselineHarm.getValue(kind) }
        proposals.forEachIndexed { rank, (storage, proposal) ->
            val want = expected(rank)
            val old = storage.breakpoints
            val half = old.size / 2
            val row = proposal.row
            val kept = (half until old.lastIndex).filter { old[it] in row }.map { it + 1 }
            val label = "$name $id #$rank to $top"
            assertEquals(want.positions, kept, "$label kept positions")
            assertEquals(want.between, row.count { it > old.last() && it < top }, "$label between the tops")
            assertEquals(old.size, row.size, "$label length")
            assertEquals(old.take(half), row.take(half), "$label lower half")
            assertTrue(old.last() in row, "$label old top")
            assertEquals(top, row.last(), "$label new top")
            assertEquals(want.baseline, proposal.baselineHarm.getValue(kind), 0.00005 + 1e-9, "$label baseline harm")
            assertEquals(want.proposed, proposal.harm.getValue(kind), 0.00005 + 1e-9, "$label proposed harm")
        }
    }

    private val tops = listOf(437.34375, 300.0)

    @Test
    fun `the proposed rows of 404E are the ones expected`() {
        val corpus = daza()
        tops.forEachIndexed { at, top ->
            fun <T> at(high: T, low: T) = if (at == 0) high else low
            assertProposal(corpus, "404E", "ignition-load", top, 1) {
                Expected(listOf(9, 10, 11, 12, 14), at(2.7607, 1.6511), 1.5013)
            }
            assertProposal(corpus, "404E", "lambda-target-load", top, 1) {
                Expected(listOf(7, 9, 11), at(0.0400, 0.0312), 0.0234)
            }
            assertProposal(corpus, "404E", "fuel-mass-load", top, 3) {
                Expected(listOf(11, 12, 13, 14, 15), at(0.0515, 0.0337), 0.0317)
            }
        }
    }

    @Test
    fun `the proposed rows of 404H are the ones expected`() {
        val corpus = dnwa()
        tops.forEachIndexed { at, top ->
            fun <T> at(high: T, low: T) = if (at == 0) high else low
            assertProposal(corpus, "404H", "ignition-load", top, 1) {
                Expected(listOf(9, 10, 11, 12, 14), at(2.1270, 1.5014), 1.1261)
            }
            assertProposal(corpus, "404H", "lambda-target-load", top, 1) {
                Expected(listOf(8, 10, 11, 12, 14), at(0.0191, 0.0161), 0.0051)
            }
            assertProposal(corpus, "404H", "fuel-mass-load", top, 3) {
                Expected(listOf(10, 11, 12, 13, 15), at(0.0188, 0.0158), 0.0155)
            }
        }
    }

    @Test
    fun `the proposed rows of 404L are the ones expected`() {
        val corpus = evo()
        tops.forEachIndexed { at, top ->
            fun <T> at(high: T, low: T) = if (at == 0) high else low
            assertProposal(corpus, "404L", "ignition-load", top, 1) {
                Expected(listOf(9, 10, 11, 12, 14), at(2.4439, 1.5014), at(1.5013, 1.5013))
            }
            assertProposal(corpus, "404L", "lambda-target-load", top, 1) {
                Expected(listOf(9, 11, 12, 13, 14), at(0.0256, 0.0357), 0.0144)
            }
            // The first fuel mass map is shaped; the other two are flat, so every row ties and the nearest wins.
            assertProposal(corpus, "404L", "fuel-mass-load", top, 3) { rank ->
                if (rank == 0) Expected(listOf(9, 12, 13, 14, 15), at(0.0296, 0.0240), 0.0133)
                else at(
                    Expected(listOf(10, 12, 15), 0.0, 0.0, between = 3),
                    Expected(listOf(10, 11, 13, 14), 0.0, 0.0, between = 2),
                )
            }
        }
    }

    // ── R4: the written file ─────────────────────────────────────────────

    @Test
    fun `stretching every axis of 404E keeps what the maps said below the old top`() = proveWrite("404E", daza())

    @Test
    fun `stretching every axis of 404H keeps what the maps said below the old top`() = proveWrite("404H", dnwa())

    @Test
    fun `two maps of 404H hold at what they store when the lambda target axis goes past them`() {
        for (top in listOf(320.0, 400.0)) {
            val corpus = dnwa()
            val listed = corpus.calibration()
            val before = listed.copy(
                axisFamilies = AxisFamilies(
                    inUse = listed.tables,
                    bytes = corpus.bin.readBytes(),
                    hasUnlistedCopies = module.workflow.unlistedCopiesOf!!,
                    isIgnition = { spec.kindOf(it) == RangeMapKind.IGNITION },
                ),
            )
            val axis = RangeAxes.find(spec, before.definitionsInBin, before.tables, before.axisFamilies)
                .single { it.spec.id == "lambda-target-load" }
            val storage = axis.storages.single()
            val table = storage.owner.first.tableName
            val row = RangeRow.propose(storage.breakpoints, top, storage.axis, table, maps(storage)).getOrThrow().row

            val plan = planSharedAxisRows(
                listOf(axis), mapOf(axis.id to mapOf(storage.key to row)), before, corpus.gateway,
            )

            val batch = plan.buildBatch()
            corpus.gateway.checkBatch(corpus.bin, batch)
            assertEquals(2, plan.heldAtLimit().size, "to $top: ${plan.heldAtLimit().map { it.definition.tableName }}")
            assertEquals(BinWriteOutcome.Success, corpus.gateway.writeBatchToDraft(batch))
            val after = corpus.tables().associate { it.first.zAxis.address to it.second }
            for (held in plan.heldAtLimit()) {
                val z = held.definition.zAxis
                val bounds = storable(corpus, z)
                val atLimit = after.getValue(z.address).zAxis.sumOf { cells ->
                    cells.count { it == bounds.start || it == bounds.endInclusive }
                }
                assertTrue(held.cells > 0 && atLimit >= held.cells, "to $top ${held.definition.tableName}")
            }
        }
    }

    private fun bytesOf(axis: AxisDefinition): IntRange {
        val element = axis.sizeBits / 8 + maxOf(0, axis.minorStrideBits / 8)
        val rows = if (axis.rowCount > 0) axis.rowCount else 1
        val columns = if (axis.columnCount > 0) axis.columnCount else axis.indexCount
        val row = if (axis.majorStrideBits > 0) axis.majorStrideBits / 8 else columns * element
        val size = (rows - 1) * row + (columns - 1) * element + axis.sizeBits / 8
        return axis.address until axis.address + size
    }

    private fun linear(xs: List<Double>, ys: List<Double>, x: Double): Double {
        if (x <= xs.first()) return ys.first()
        if (x >= xs.last()) return ys.last()
        val i = xs.indexOfFirst { it >= x }
        if (xs[i] == x) return ys[i]
        return ys[i - 1] + (ys[i] - ys[i - 1]) * (x - xs[i - 1]) / (xs[i] - xs[i - 1])
    }

    private fun at(map: Map3d, x: Double, y: Double): Double {
        val xs = map.xAxis.toList()
        return linear(map.yAxis.toList(), map.zAxis.map { linear(xs, it.toList(), x) }, y)
    }

    /** Where to compare two maps on a moved axis: old and new breakpoints and halfway between, up to the old top. */
    private fun dense(old: List<Double>, new: List<Double>): List<Double> {
        val points = (old + new).filter { it <= old.last() }.distinct().sorted()
        return (points + points.zipWithNext { a, b -> (a + b) / 2 }).sorted()
    }

    /**
     * [linear], and past the old top along load on the line through the last two breakpoints that differ, an ignition
     * map no lower than -13.5 or its own lowest value.
     */
    private fun extended(xs: List<Double>, ys: List<Double>, x: Double, load: Boolean, ignition: Boolean): Double {
        if (x <= xs.last() || !load) return linear(xs, ys, x)
        val before = (xs.lastIndex - 1 downTo 0).firstOrNull { xs[it] < xs.last() } ?: return ys.last()
        val value = ys.last() + (ys.last() - ys[before]) / (xs.last() - xs[before]) * (x - xs.last())
        return if (ignition) maxOf(value, minOf(-13.5, ys.min())) else value
    }

    /** The lowest and highest value a 8 or 16 bit cell of [z] stores. */
    private fun storable(corpus: Corpus, z: AxisDefinition): ClosedFloatingPointRange<Double> {
        val half = 1L shl (z.sizeBits - 1)
        val (low, high) = if (z.isSigned) -half to half - 1 else 0L to 2 * half - 1
        val ends = listOf(low, high).map { corpus.gateway.decodeRaw(z, it) }
        return ends.min()..ends.max()
    }

    private fun proveWrite(name: String, corpus: Corpus) {
        val listed = corpus.calibration()
        val before = listed.copy(
            axisFamilies = AxisFamilies(
                inUse = listed.tables,
                bytes = corpus.bin.readBytes(),
                hasUnlistedCopies = module.workflow.unlistedCopiesOf!!,
                    isIgnition = { spec.kindOf(it) == RangeMapKind.IGNITION },
            ),
        )
        val beforeBytes = corpus.bin.readBytes()
        val axes = RangeAxes.find(spec, before.definitionsInBin, before.tables, before.axisFamilies)
        val logged = module.logs.summarizeKfmiopEnvelope(
            listOf(PrivateTestData.resource("logs/2025-01-21_16.24.32_log(1).csv")), null,
        )!!
        val choices = axes.associate { axis ->
            val reached = if (axis.spec.quantity == RangeQuantity.LOAD) logged.peakLoadPercent else logged.peakRpm
            assertTrue(reached > axis.fileTop!!, "$name ${axis.id}: the log runs past the axis")
            axis.id to axis.storages.associate { storage ->
                val table = storage.owner.first.tableName
                val top = RangeRow.proposedTop(storage.axis, reached, table, corpus.gateway).getOrThrow()
                storage.key to RangeRow.propose(storage.breakpoints, top, storage.axis, table, maps(storage))
                    .getOrThrow().row
            }
        }
        val plan = planSharedAxisRows(axes, choices, before, corpus.gateway)
        val batch = plan.buildBatch()
        corpus.gateway.checkBatch(corpus.bin, batch)
        val oldByAddress = before.tables.associate { it.first.zAxis.address to it.second }
        val movedAxes = batch.flatMap { (definition, new) ->
            val old = oldByAddress[definition.zAxis.address]
            listOfNotNull(
                definition.xAxis?.takeUnless { new.xAxis.contentEquals(old?.xAxis) },
                definition.yAxis?.takeUnless { new.yAxis.contentEquals(old?.yAxis) },
            ).filter { definition.zAxis.address in oldByAddress }.map(::RangeStorageKey)
        }.toSet()
        assertEquals(axes.sumOf { it.storages.size }, movedAxes.size, "$name axes")

        // Every map the definition puts on a moved storage is in the batch.
        val storages = axes.flatMap { it.storages }.distinctBy { it.key }
        val readers = corpus.definitions.filter { definition ->
            storages.any { it.key.matches(definition.xAxis) || it.key.matches(definition.yAxis) }
        }.map { it.zAxis.address }.toSet()
        val written = batch.map { it.first.zAxis.address }.toSet()
        assertEquals(emptySet(), readers - written, "$name readers left out")
        val found = axes.flatMap { it.storages }.flatMap { it.readers }.map { it.definition }
            .filterNot { definition -> corpus.definitions.any { it.zAxis.address == definition.zAxis.address } }
            .distinctBy { it.zAxis.address }
        assertTrue(found.isNotEmpty(), "$name found copies")
        assertEquals(readers.size + found.size, batch.size, "$name maps")
        val old = (before.tables + corpus.tables(found)).associateBy { it.first.zAxis.address }

        assertEquals(BinWriteOutcome.Success, corpus.gateway.writeBatchToDraft(batch))
        val after = corpus.tables(corpus.definitions + found).associate { it.first.zAxis.address to it }
        val rowChanges = RangeChange.of(batch.map { (definition, proposed) ->
            RangeRewrite(definition, spec.kindOf(definition), old.getValue(definition.zAxis.address).second, proposed)
        }).groups


        // (e) No byte outside the moved axes and the maps of the batch changes.
        val allowed = storages.map { it.axis.address until it.axis.address + it.breakpoints.size * it.axis.sizeBits / 8 } +
            batch.map { bytesOf(it.first.zAxis) }
        val afterBytes = corpus.bin.readBytes()
        val strays = beforeBytes.indices.filter { at -> beforeBytes[at] != afterBytes[at] && allowed.none { at in it } }
        assertEquals(emptyList(), strays.take(5), "$name bytes outside the named axes and maps")

        storages.forEach { storage ->
            val chosen = choices.values.firstNotNullOf { it[storage.key] }
            val (definition, map) = after.getValue(storage.owner.first.zAxis.address)
            val row = if (storage.key.matches(definition.xAxis)) map.xAxis else map.yAxis
            assertContentEquals(chosen.toTypedArray(), row, "$name ${definition.tableName} axis")
        }

        val load = axes.filter { it.spec.quantity == RangeQuantity.LOAD }.flatMap { it.storages }.map { it.key }
        var checked = 0
        var pastTheTop = 0
        batch.map { it.first.zAxis.address }.forEach { address ->
            val (definition, old) = old.getValue(address)
            val new = after.getValue(address).second
            val label = "$name ${definition.tableName}"
            val step = abs(corpus.gateway.decodeRaw(definition.zAxis, 1) - corpus.gateway.decodeRaw(definition.zAxis, 0))
            val movedX = !old.xAxis.contentEquals(new.xAxis)
            val movedY = !old.yAxis.contentEquals(new.yAxis)
            assertTrue(movedX || movedY, "$label is on a moved axis")
            val kind = axes.asSequence().flatMap { it.storages }.flatMap { it.readers }
                .first { it.definition.zAxis.address == address }.kind
            val ignition = kind == RangeMapKind.IGNITION
            val loadX = load.any { it.matches(definition.xAxis) }
            val loadY = load.any { it.matches(definition.yAxis) }
            val bounds = storable(corpus, definition.zAxis)

            fun prove(
                oldAxis: List<Double>,
                newAxis: List<Double>,
                read: (Map3d, Double, Int) -> Double,
                others: Int,
                isLoad: Boolean,
                line: (Int) -> List<Double>,
            ) {
                assertEquals(oldAxis.size, newAxis.size, "$label length")
                assertTrue(newAxis.zipWithNext().all { (a, b) -> b > a }, "$label rises")
                val half = oldAxis.size / 2
                // (a) The kept half is bit-identical.
                assertEquals(oldAxis.take(half), newAxis.take(half), "$label kept breakpoints")
                for (other in 0 until others) {
                    for (i in 0 until half) {
                        assertEquals(read(old, oldAxis[i], other), read(new, newAxis[i], other), "$label kept cell")
                    }
                    // (b) At each new breakpoint up to the old top, the old value there.
                    newAxis.filter { it <= oldAxis.last() }.forEach { x ->
                        assertEquals(read(old, x, other), read(new, x, other), step + 1e-9, "$label at a new point")
                    }
                    // (c) The old value at the old top.
                    assertEquals(
                        read(old, oldAxis.last(), other), read(new, oldAxis.last(), other), step + 1e-9,
                        "$label at the old top",
                    )
                    // (d) Past the old top the map goes on along load and holds along rpm, within what it stores.
                    newAxis.filter { it > oldAxis.last() }.forEach { x ->
                        val want = extended(oldAxis, line(other), x, isLoad, ignition).coerceIn(bounds)
                        assertEquals(want, read(new, x, other), step / 2 + 1e-9, "$label past the old top")
                        pastTheTop++
                    }
                }
            }

            // With both axes moved, each is proved along the breakpoints the other keeps.
            if (movedX) {
                val rows = old.yAxis.indices.filter { !movedY || it < old.yAxis.size / 2 }
                prove(
                    old.xAxis.toList(), new.xAxis.toList(),
                    { map, x, other -> at(map, x, old.yAxis[rows[other]]) }, rows.size,
                    loadX, { other -> old.zAxis[rows[other]].toList() },
                )
            }
            if (movedY) {
                val columns = old.xAxis.indices.filter { !movedX || it < old.xAxis.size / 2 }
                prove(
                    old.yAxis.toList(), new.yAxis.toList(),
                    { map, y, other -> at(map, old.xAxis[columns[other]], y) }, columns.size,
                    loadY, { other -> old.zAxis.map { it[columns[other]] } },
                )
            }

            // Every new cell is the old map's value there: held below its edges, and past the old top as above. An
            // axis that stays is compared index for index: a factory axis may repeat a breakpoint.
            fun alongX(r: Int, x: Double) = extended(old.xAxis.toList(), old.zAxis[r].toList(), x, loadX, ignition)
            fun alongY(column: List<Double>, y: Double) = extended(old.yAxis.toList(), column, y, loadY, ignition)
            new.yAxis.forEachIndexed { r, y ->
                new.xAxis.forEachIndexed { c, x ->
                    val want = when {
                        movedX && movedY -> alongY(old.yAxis.indices.map { alongX(it, x) }, y)
                        movedX -> alongX(r, x)
                        else -> alongY(old.zAxis.map { it[c] }, y)
                    }
                    assertEquals(want.coerceIn(bounds), new.zAxis[r][c], step / 2 + 1e-9, "$label cell [$r][$c]")
                }
            }

            // (f) Between the breakpoints nothing changes by more than the page shows.
            val xs = if (movedX) dense(old.xAxis.toList(), new.xAxis.toList()) else old.xAxis.distinct()
            val ys = if (movedY) dense(old.yAxis.toList(), new.yAxis.toList()) else old.yAxis.distinct()
            val groups = rowChanges.filter { it.unit == definition.zAxis.unit }
            val shown = groups.filter { it.kind == kind }
            assertTrue(shown.isNotEmpty(), "$label: the page shows a change for its kind")
            for (x in xs) for (y in ys) {
                val delta = at(new, x, y) - at(old, x, y)
                checked++
                assertTrue(
                    abs(delta) <= shown.maxOf { abs(it.largest?.delta ?: 0.0) } + 1e-9,
                    "$label changes by $delta, more than shown",
                )
                if (kind == RangeMapKind.IGNITION || kind == RangeMapKind.LAMBDA_TARGET) {
                    assertTrue(
                        delta <= (shown.mapNotNull { it.first?.delta }.maxOrNull() ?: 0.0) + 1e-9,
                        "$label adds $delta, more than shown",
                    )
                }
            }
        }
        assertTrue(checked > 10_000, "$name compared $checked points")
        assertTrue(pastTheTop > 100, "$name compared $pastTheTop cells past the old top")
    }
}
