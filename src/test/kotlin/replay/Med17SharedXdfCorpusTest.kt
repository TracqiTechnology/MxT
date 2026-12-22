package replay

import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import support.DraftR0Guard
import java.io.ByteArrayInputStream
import java.io.File
import java.util.BitSet
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The MED17 "DTC" XDFs (the usual tables plus the fault-code ones) and "big" XDFs (every Bosch-named
 * table of the ECU, uncategorised), as the private corpus pins them. Each one must load whole, and every
 * map it defines must write to its variant's stock BIN.
 *
 * 404K and 404M have no BIN in the corpus, so their XDFs are only loaded.
 *
 * Oracles come from the files, not from MxT: the expected addresses are read out of the XDF text, and the
 * expected BIN after an edit is built by moving the stored elements themselves (see [edit]).
 */
@Tag("internal-fixture")
class Med17SharedXdfCorpusTest {

    private data class Pinned(val variant: String, val path: String, val sha256: String) {
        val file: File get() = File(root, path)
        val name: String get() = path.substringAfterLast('/')
    }

    private val manifest by lazy {
        Json.parseToJsonElement(File(root, "mxt-fixtures/med17-corpus-v1.json").readText()).jsonObject
    }

    private fun pinned(list: String): List<Pinned> = manifest[list]?.jsonArray.orEmpty().map { element ->
        val entry = element.jsonObject
        fun text(key: String) = entry.getValue(key).jsonPrimitive.content
        Pinned(text("variant"), text("path"), text("sha256"))
    }

    private val xdfs get() = pinned("dtcXdfs") + pinned("bigXdfs")

    @Test
    fun `the corpus pins every DTC and big XDF and every stock BIN with reviewed hashes`() {
        val xdfVariants = listOf("404A", "404E", "404G", "404H", "404J", "404K", "404M")
        assertEquals(xdfVariants, pinned("dtcXdfs").map { it.variant })
        assertEquals(xdfVariants, pinned("bigXdfs").map { it.variant })
        assertEquals(listOf("404A", "404E", "404G", "404H", "404J", "404L"), pinned("stockBinaries").map { it.variant })
        for (entry in xdfs + pinned("stockBinaries")) {
            assertTrue(entry.file.isFile, "private fixture is missing: ${entry.path}")
            assertEquals(entry.sha256, DraftR0Guard.sha256(entry.file), "changed without a manifest review: ${entry.path}")
        }
    }

    @Test
    fun `a DTC or big XDF loads every table and constant at the address its text gives`() = forEachXdf(xdfs) { entry ->
        val expected = addressesInText(entry.file.readText(Charsets.ISO_8859_1))
        assertTrue(expected.size > 3_000, "only ${expected.size} elements in the text")
        assertEquals(expected.sorted(), definitionsOf(entry).map { it.zAxis.address }.sorted())
    }

    @Test
    fun `every map of a DTC or big XDF writes to its stock BIN, unchanged and edited`() {
        val stock = pinned("stockBinaries").associateBy { it.variant }
        forEachXdf(xdfs.filter { it.variant in stock }) { xdf -> sweep(xdf, stock.getValue(xdf.variant)) }
    }

    /** Runs [check] on every file, so one bad XDF does not hide the others, then fails naming each that failed. */
    private fun forEachXdf(entries: List<Pinned>, check: (Pinned) -> Unit) {
        assertTrue(entries.isNotEmpty(), "the corpus manifest lists no DTC or big XDFs")
        val failures = entries.mapNotNull { entry ->
            runCatching { check(entry) }.exceptionOrNull()?.let { "${entry.name}: ${it.message?.take(2_000)}" }
        }
        assertTrue(failures.isEmpty(), "${failures.size} of ${entries.size} XDFs failed:\n" + failures.joinToString("\n"))
    }

    private fun definitionsOf(xdf: Pinned): List<TableDefinition> =
        xdf.file.inputStream().use { XdfParser.parseToList(it).second }

    /**
     * Every XDFTABLE's z address and XDFCONSTANT's address, less the header's base offset. An address of 0
     * means the element has no data in the BIN. One address in every big XDF ends in a stray `]`, so the
     * closing quote is not matched.
     */
    private fun addressesInText(xdf: String): List<Int> {
        val base = Regex("""<BASEOFFSET offset="(\d+)" subtract="1"""").find(xdf)!!.groupValues[1].toInt()
        return Regex("""<(XDFTABLE|XDFCONSTANT)\b.*?</\1>""", RegexOption.DOT_MATCHES_ALL).findAll(xdf).map { element ->
            val data = element.value.substringAfter("""<XDFAXIS id="z"""", element.value)
            val embedded = data.substringAfter("<EMBEDDEDDATA").substringBefore(">")
            val address = Regex("""mmedaddress="0x([0-9A-Fa-f]+)""").find(embedded)?.groupValues?.get(1)?.toInt(16) ?: 0
            if (address == 0) 0 else address - base
        }.toList()
    }

    private class Edit(val definition: TableDefinition, val map: Map3d, val cells: Map<Int, ByteArray>)

    private fun sweep(xdf: Pinned, bin: Pinned) {
        val started = System.currentTimeMillis()
        val original = bin.file.readBytes()
        val definitions = definitionsOf(xdf)
        val maps = BinParser.parseToList(ByteArrayInputStream(original), definitions)
            .filter { (_, map) -> map.zAxis.any { it.isNotEmpty() } }
        assertEquals(definitions.count { it.zAxis.address != 0 }, maps.size, "maps with an address must read from the BIN")
        val work = File.createTempFile("mxt-corpus-", ".bin")
        val failures = mutableListOf<String>()
        try {
            maps.chunked(BATCH).forEach { batch ->
                blame(batch, failures) { writes -> writeAndCompare(work, original, writes, original) }
            }

            val (unusable, editable) = maps.partition { (def, map) -> SweepOracles.axesOutOfOrder(def, map, original).isNotEmpty() }
            assertTrue(unusable.size * 100 < maps.size, "${unusable.size} of ${maps.size} maps have unusable axes in this BIN")
            val edits = editable.map { (def, map) -> edit(def, map, original) }
            for (batch in disjoint(edits)) {
                blame(batch, failures) { group ->
                    val expected = original.copyOf()
                    group.forEach { e -> e.cells.forEach { (at, bytes) -> bytes.copyInto(expected, at) } }
                    writeAndCompare(work, original, group.map { it.definition to it.map }, expected)
                }
            }
            println(
                "SWEEP: MED17 ${xdf.name} on ${bin.variant} stock: ${maps.size} maps, ${edits.size} edited, " +
                    "${unusable.size} not editable (axis breakpoints out of order in this BIN), " +
                    "${definitions.size - maps.size} with no data, ${(System.currentTimeMillis() - started) / 1000}s"
            )
        } finally {
            work.delete()
        }
        assertTrue(failures.isEmpty(), "problems (naming at most $MAX_NAMED maps):\n" + failures.joinToString("\n"))
    }

    /** Null when writing [writes] to [original] gives exactly [expected], else what went wrong. */
    private fun writeAndCompare(
        work: File, original: ByteArray, writes: List<Pair<TableDefinition, Map3d>>, expected: ByteArray
    ): String? {
        work.writeBytes(original)
        runCatching { BinWriter.writeBatch(work, writes) }.onFailure { return "refused: ${it.message?.take(220)}" }
        val wrong = ReplayOracles.changedOffsets(expected, work.readBytes())
        return if (wrong.isEmpty()) null else "${wrong.size} bytes differ from the expected BIN, first at 0x${wrong.first().toString(16)}"
    }

    /**
     * Runs [check] on the whole batch and, when it fails, halves it to name the maps at fault in [failures].
     * Stops at [MAX_NAMED] of them: a fault in the writer itself breaks thousands of maps.
     */
    private fun <T> blame(batch: List<T>, failures: MutableList<String>, check: (List<T>) -> String?) {
        if (failures.size >= MAX_NAMED) return
        val problem = check(batch) ?: return
        if (batch.size == 1) {
            failures += "${nameOf(batch.single())}: $problem"
            return
        }
        val named = failures.size
        batch.chunked((batch.size + 1) / 2).forEach { half -> blame(half, failures, check) }
        if (failures.size == named) failures += "${batch.size} maps from ${nameOf(batch.first())} fail only together: $problem"
    }

    private fun nameOf(item: Any?): String = when (item) {
        is Edit -> "'${item.definition.tableName}' edited"
        is Pair<*, *> -> "'${(item.first as TableDefinition).tableName}' unchanged"
        else -> item.toString()
    }

    /**
     * An edit whose result in the file is known without MxT's equations: the map's values rotated by one
     * cell, so each stored element moves to the previous cell. A map whose cells all hold the same value
     * has its first element moved by one raw count instead.
     */
    private fun edit(def: TableDefinition, map: Map3d, bin: ByteArray): Edit {
        val z = def.zAxis
        val rows = max(z.rowCount, 1)
        val cols = max(z.columnCount, 1)
        val size = z.sizeBits / 8
        check(z.majorStrideBits <= 0 && z.minorStrideBits == 0) { "'${def.tableName}': strided z data is not modelled" }
        fun at(r: Int, c: Int) = z.address + size * (if (z.isColumnMajor) c * rows + r else r * cols + c)
        fun stored(r: Int, c: Int) = bin.copyOfRange(at(r, c), at(r, c) + size)

        val rotated = ReplayOracles.rotateZ(map)
        if (rotated != map) {
            val cells = (0 until rows).flatMap { r ->
                (0 until cols).map { c -> at(r, c) to if (cols > 1) stored(r, (c + 1) % cols) else stored((r + 1) % rows, c) }
            }.toMap()
            return Edit(def, rotated, cells)
        }
        val raw = signedOrUnsigned(z, stored(0, 0))
        val highest = if (z.isSigned) (1L shl (z.sizeBits - 1)) - 1 else (1L shl z.sizeBits) - 1
        val moved = if (raw < highest) raw + 1 else raw - 1
        val bumped = Map3d(map).apply { zAxis[0][0] = BinWriter.decodeRaw(z, moved) }
        val bytes = ByteArray(size) { i -> (moved shr (8 * (if (z.lsbFirst) i else size - 1 - i))).toByte() }
        return Edit(def, bumped, mapOf(at(0, 0) to bytes))
    }

    private fun signedOrUnsigned(axis: AxisDefinition, bytes: ByteArray): Long {
        val unsigned = (if (axis.lsbFirst) bytes.reversedArray() else bytes).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
        return if (axis.isSigned && unsigned shr (axis.sizeBits - 1) == 1L) unsigned - (1L shl axis.sizeBits) else unsigned
    }

    /** Batches in which no edit's z cells touch another map's cells or breakpoints, so each batch is one write. */
    private fun disjoint(edits: List<Edit>): List<List<Edit>> {
        class Group(val edits: MutableList<Edit> = mutableListOf(), val changed: BitSet = BitSet(), val owned: BitSet = BitSet())

        val groups = mutableListOf<Group>()
        for (edit in edits) {
            val ranges = SweepOracles.ownedRanges(edit.definition)
            val z = ranges.first()
            val group = groups.firstOrNull { g ->
                g.edits.size < BATCH && z.none { g.owned[it] } && ranges.none { range -> range.any { g.changed[it] } }
            } ?: Group().also { groups += it }
            group.edits += edit
            group.changed.set(z.first, z.last + 1)
            ranges.forEach { group.owned.set(it.first, it.last + 1) }
        }
        return groups.map { it.edits }
    }

    private companion object {
        const val BATCH = 500
        const val MAX_NAMED = 10
        val root = File(System.getProperty("mxt.internal.fixtures"))
    }
}
