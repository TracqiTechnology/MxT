package data.writer

import data.parser.xdf.AxisDefinition
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.parser.bin.BinParser
import data.preferences.SharedAxisPreferences
import data.project.draft.Drafts
import domain.math.map.Map3d
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import javax.script.*
import kotlin.math.abs
import kotlin.math.max

/**
 * Thrown when a write changes a shared axis but the batch does not include
 * every table on that axis (bug #15). [missing] holds the absent tables so
 * callers can build the full batch (see SharedAxisBatch.build).
 */
class SharedAxisWriteRefusedException(
    val missing: List<TableDefinition>,
    message: String
) : IllegalArgumentException(message)

object BinWriter {
    private const val INVALID_ADDRESS = 0
    private val engine: ScriptEngine = ScriptEngineManager().getEngineByName("graal.js")

    private val _writeEvents = MutableSharedFlow<TableDefinition>(extraBufferCapacity = 1)
    val writeEvents: SharedFlow<TableDefinition> = _writeEvents.asSharedFlow()

    private val _commitCount = MutableStateFlow(0L)

    /** Counts committed writes. Raised before [write] returns, so a screen knows at once that it is behind the BIN. */
    val commitCount: StateFlow<Long> = _commitCount.asStateFlow()

    /**
     * Returns true if the active ECU platform supports BIN writing.
     * Both ME7 and MED17 platforms support direct byte writes to BIN files.
     */
    fun isBinWriteSupported(): Boolean = true

    fun write(file: File, tableDefinition: TableDefinition, map: Map3d) {
        writeBatch(file, listOf(tableDefinition to map))
    }

    /**
     * How many z cells of [tableDefinition] a write of [map] would change in [file]: the proposed
     * map is encoded exactly as a write encodes it, and its cells are compared with the bytes the
     * file holds now. Nothing is written. Throws the same refusal a write would.
     */
    fun changedCellCount(file: File, tableDefinition: TableDefinition, map: Map3d): Int {
        val original = file.readBytes()
        val z = tableDefinition.zAxis
        val region = prepareWriteRegions(tableDefinition, map, original).firstOrNull { it.axis == z }
            ?: return 0
        val cell = maxOf(1, z.sizeBits / 8)
        val start = z.address
        require(start >= 0 && start.toLong() + region.bytes.size <= original.size) {
            "Refusing to write '${tableDefinition.tableName}': region is outside the ${original.size}-byte BIN"
        }
        var changed = 0
        var offset = 0
        while (offset < region.bytes.size) {
            val end = minOf(offset + cell, region.bytes.size)
            for (i in offset until end) {
                if (region.bytes[i] != original[start + i]) { changed++; break }
            }
            offset = end
        }
        return changed
    }

    /**
     * Atomically writes a related set of calibration tables.
     *
     * Every map is dimension-checked, encoded, collision-checked and decoded from
     * one staged BIN before the original file is replaced once. If any table is
     * invalid, no table in the batch is committed.
     */
    fun writeBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        require(writes.isNotEmpty()) { "At least one table is required for a BIN write" }
        // R0 and finished revisions never change: refuse before anything is read or staged.
        Drafts.lockedReason(file)?.let { reason ->
            throw IllegalArgumentException("Refusing to write '${writes.first().first.tableName}': $reason")
        }
        require(file.exists() && file.isFile) { "BIN file does not exist: ${file.path}" }

        // Bug #13: capture the pre-write stamp so a successful commit can advance
        // workspace values derived from these exact BIN bytes.
        val preStamp = SharedAxisPreferences.WorkspaceStamp(file.length(), file.lastModified())
        val original = file.readBytes()
        val regions = mutableListOf<WriteRegion>()
        for ((tableDefinition, map) in writes) {
            val prepared = try {
                prepareWriteRegions(tableDefinition, map, original)
            } catch (e: IllegalArgumentException) {
                // Bug #15: every refusal names the table it is about, so a
                // batch failure on screen says which map could not be written.
                if (e.message?.startsWith("Refusing to write") == true) throw e
                throw IllegalArgumentException(
                    "Refusing to write '${tableDefinition.tableName}': ${e.message ?: e.javaClass.simpleName}", e
                )
            }
            regions += prepared.map { WriteRegion(tableDefinition, it.axis, it.bytes) }
        }

        validatePartialOverlaps(writes, regions, original)
        validateSharedAxes(writes, regions, original)

        val staged = original.copyOf()
        val appliedRegions = mutableListOf<WriteRegion>()
        for (region in regions) {
            val start = region.axis.address
            val end = start.toLong() + region.bytes.size
            require(start >= 0 && end <= staged.size.toLong()) {
                "Refusing to write '${region.tableDefinition.tableName}': region " +
                    "0x${start.toString(16)}..0x${end.toString(16)} is outside the " +
                    "${staged.size}-byte BIN"
            }
            for (previous in appliedRegions) {
                validateCompatibleOverlap(previous, region)
            }
            region.bytes.copyInto(staged, destinationOffset = start)
            appliedRegions += region
        }

        // Decode every table from the combined staged image and compare engineering
        // values, not merely dimensions. This validates equations, addresses,
        // endianness, strides and multi-table interactions together.
        val parsedMaps = BinParser.parseToList(
            ByteArrayInputStream(staged),
            writes.map { it.first }
        )
        require(parsedMaps.size == writes.size) {
            "Round-trip validation returned ${parsedMaps.size} tables for ${writes.size} writes"
        }
        writes.forEachIndexed { index, (tableDefinition, requestedMap) ->
            val parsed = parsedMaps[index].second
            validateDecodedMap(tableDefinition, requestedMap, parsed)
        }

        replaceAtomically(file, staged)
        // Bug #13: advance matching workspace stamps synchronously, before any
        // write event can trigger UI reactions, so a calculated KFMIOP survives
        // MxT's own committed writes.
        val postStamp = SharedAxisPreferences.WorkspaceStamp(file.length(), file.lastModified())
        SharedAxisPreferences.onBinWriteCommitted(file, preStamp, postStamp)
        _commitCount.update { it + 1 }
        writes.forEach { (tableDefinition, _) -> _writeEvents.tryEmit(tableDefinition) }
    }

    /**
     * The OTHER tables that read a breakpoint axis from the same storage as
     * [tableDefinition]'s x or y axis — same address AND size (element size +
     * breakpoint count); linked XDF axes resolve to that storage during
     * parsing. Tables whose z-data IS the storage (axis-definition views) and
     * the table itself are excluded. Public contract for the shared-axis
     * work (bug #15); the ME7 KFZWOP task builds on it.
     */
    fun sharedAxisSiblings(
        tableDefinition: TableDefinition,
        definitions: List<TableDefinition>
    ): List<TableDefinition> {
        return listOfNotNull(tableDefinition.xAxis, tableDefinition.yAxis)
            .flatMap { SharedAxisQuery.sharingDefinitions(definitions, it, tableDefinition) }
            .distinctBy { it.tableName to it.zAxis.address }
    }

    /** [zData] is the z definition when this storage is a table's own z-data, else null. */
    private data class Storage(
        val owner: String,
        val label: String,
        val address: Int,
        val byteSize: Int,
        val zData: AxisDefinition? = null
    )

    /**
     * True when [storage] is a table over exactly the bytes [axis] is stored
     * in: one count word directly in front of the breakpoints, then the
     * breakpoints, in the axis's element size and byte order (e.g. 551M
     * "Axis: Load (KFZW, 16bit) (HEX)", 13 x u16 at 0x10030 over the 12-point
     * axis at 0x10032). The first word of [original] must hold the breakpoint
     * count: otherwise nothing says it is the axis's count word.
     */
    private fun isCountWordView(storage: Storage, axis: AxisDefinition, original: ByteArray): Boolean {
        val view = storage.zData ?: return false
        val element = axis.sizeBits / 8
        val words = axis.indexCount + 1
        if (view.sizeBits != axis.sizeBits || (element > 1 && view.lsbFirst != axis.lsbFirst)) return false
        if (view.isFloat || axis.isFloat || view.minorStrideBits != 0 || axis.minorStrideBits != 0) return false
        if (storage.address != axis.address - element || storage.byteSize != words * element) return false
        if (maxOf(view.rowCount, 1) * maxOf(view.columnCount, 1) != words) return false
        val bytes = (0 until element).map { original[storage.address + it].toInt() and 0xFF }
        val mostSignificantFirst = if (axis.lsbFirst) bytes.asReversed() else bytes
        return mostSignificantFirst.fold(0L) { word, byte -> (word shl 8) or byte.toLong() } == axis.indexCount.toLong()
    }

    private fun axisBytes(axis: AxisDefinition): Int =
        axis.indexCount * ((axis.sizeBits + axis.minorStrideBits) / 8)

    /**
     * Byte size of every breakpoint axis the parsed tables read, by storage
     * address. A table whose z-data sits at one of these addresses is an
     * axis-definition view of that axis.
     */
    private fun axisBytesByAddress(definitions: List<TableDefinition>): Map<Int, Int> {
        val sizes = HashMap<Int, Int>()
        for (def in definitions) {
            for (axis in listOfNotNull(def.xAxis, def.yAxis)) {
                if (axis.address == INVALID_ADDRESS || axis.indexCount <= 0) continue
                sizes.merge(axis.address, axisBytes(axis), ::maxOf)
            }
        }
        return sizes
    }

    private fun storagesOf(def: TableDefinition, axisBytesByAddress: Map<Int, Int>): List<Storage> {
        val storages = mutableListOf<Storage>()
        def.xAxis?.takeIf { it.address != INVALID_ADDRESS && it.indexCount > 0 }?.let {
            storages += Storage(def.tableName, "x-axis", it.address, axisBytes(it))
        }
        def.yAxis?.takeIf { it.address != INVALID_ADDRESS && it.indexCount > 0 }?.let {
            storages += Storage(def.tableName, "y-axis", it.address, axisBytes(it))
        }
        def.zAxis.takeIf { it.address != INVALID_ADDRESS }?.let { z ->
            val viewOfAxisBytes = axisBytesByAddress[z.address]
            if (viewOfAxisBytes != null) {
                // Axis-definition view: its z-data IS an axis other tables
                // read. TunerPro declares such views N x N (e.g. the 404E lde
                // views at raw 0x9CEBB4: 6 x 6 = 36 bytes for a 6-point 8-bit
                // axis), so size it by the axis it shows, not its rows x cols.
                storages += Storage(def.tableName, "axis view", z.address, viewOfAxisBytes)
            } else {
                val rows = maxOf(z.rowCount, 1)
                val cols = maxOf(z.columnCount, 1)
                val rowBytes = if (z.majorStrideBits > 0) z.majorStrideBits / 8 else cols * (z.sizeBits / 8)
                storages += Storage(def.tableName, "z-data", z.address, rows * rowBytes, zData = z)
            }
        }
        return storages
    }

    /**
     * Bug #15 (Admiral rule): if the bytes a write actually CHANGES overlap
     * another parsed table's storage (axis or z) at a DIFFERENT address or
     * size, refuse outright — there is no safe confirm for a partial overlap
     * (e.g. 551M KFLDIMX's 16-point y-axis vs KFWPLGTA's 8-point y-axis at
     * the same address). Only exact aliases (same address AND same effective
     * size) stay allowed. An axis-definition view is sized by the largest axis
     * linked to it (see [axisBytesByAddress]), so a view reaching past the
     * written axis is a partial overlap like any other. Exact shared axes
     * follow [validateSharedAxes]. Keyed on changed bytes:
     * z-only writes and identity axis writes are unaffected.
     *
     * Fix "Allow writing an axis whose raw hex view covers the same bytes"
     * (Admiral rule): a table covering exactly an axis's stored bytes, its
     * count word plus its breakpoints, is the same data, not a partial
     * overlap (see [isCountWordView]).
     */
    private fun validatePartialOverlaps(
        writes: List<Pair<TableDefinition, Map3d>>,
        regions: List<WriteRegion>,
        original: ByteArray
    ) {
        val knownDefinitions = BinParser.mapList.value.map { it.first }
        if (knownDefinitions.isEmpty()) return
        val knownNames = knownDefinitions.map { it.tableName }.toSet()
        val batchNames = writes.map { it.first.tableName }.toSet()
        val axisSizes = axisBytesByAddress(knownDefinitions)
        for (region in regions) {
            // Z-only writes are exempt by rule; the hazard is axis regions.
            if (region.axis.id == "z") continue
            // Only validate writes of tables the app has actually parsed —
            // the parsed definition list is the storage map being checked.
            if (region.tableDefinition.tableName !in knownNames) continue
            val start = region.axis.address
            val end = start.toLong() + region.bytes.size
            if (start < 0 || end > original.size.toLong()) continue
            val changed = BooleanArray(region.bytes.size) {
                region.bytes[it] != original[start + it]
            }
            if (changed.none { it }) continue
            for (def in knownDefinitions) {
                if (def.tableName == region.tableDefinition.tableName) continue
                for (storage in storagesOf(def, axisSizes)) {
                    if (storage.byteSize <= 0) continue
                    // Exact alias: same address and same size — allowed.
                    if (storage.address == start && storage.byteSize == region.bytes.size) continue
                    val lo = max(storage.address, start)
                    val hi = minOf(storage.address + storage.byteSize, end.toInt())
                    if (lo >= hi) continue
                    val changedInOverlap = (lo until hi).filter { changed[it - start] }
                    if (changedInOverlap.isEmpty()) continue
                    if (isCountWordView(storage, region.axis, original)) continue
                    // A batch that writes the other table too still cannot make
                    // a partial overlap consistent in general; refuse outright
                    // unless the overlapping bytes are also exactly what the
                    // other table's own region encodes (caught by the existing
                    // conflicting-bytes overlap check later).
                    if (def.tableName in batchNames) continue
                    throw IllegalArgumentException(
                        "Refusing to write '${region.tableDefinition.tableName}': changed " +
                            "${region.axis.id}-axis bytes 0x${changedInOverlap.first().toString(16)}.." +
                            "0x${changedInOverlap.last().toString(16)} overlap '${def.tableName}' " +
                            "${storage.label} storage at 0x${storage.address.toString(16)}.." +
                            "0x${(storage.address + storage.byteSize).toString(16)} with a different " +
                            "address or size; partial overlaps cannot be written safely"
                    )
                }
            }
        }
    }

    /**
     * Bug #15: refuse a write that CHANGES an axis other maps share (same
     * storage address and size) unless the batch includes every table on that
     * axis. Z-only writes and identity axis writes are unaffected. The sharer
     * set comes from the currently parsed table definitions, the same list the
     * screens show.
     */
    private fun validateSharedAxes(
        writes: List<Pair<TableDefinition, Map3d>>,
        regions: List<WriteRegion>,
        original: ByteArray
    ) {
        val knownDefinitions = BinParser.mapList.value.map { it.first }
        if (knownDefinitions.isEmpty()) return
        for (region in regions) {
            if (region.axis.id == "z") continue
            val start = region.axis.address
            val end = start.toLong() + region.bytes.size
            if (start >= 0 && end <= original.size.toLong() &&
                region.bytes.contentEquals(original.copyOfRange(start, end.toInt()))
            ) continue // identity axis write — storage unchanged
            val sharers = SharedAxisQuery.sharingDefinitions(
                knownDefinitions, region.axis, region.tableDefinition
            )
            if (sharers.isEmpty()) continue
            // A sharer is in the batch when the batch writes that same map (title and z
            // storage) through a definition that reads this axis storage, or writes the
            // same data under another title (see [SharedAxisQuery.storesSameData]).
            val missing = sharers.filterNot { sharer ->
                writes.any { (def, _) ->
                    (def.tableName == sharer.tableName && def.zAxis.address == sharer.zAxis.address &&
                        SharedAxisQuery.readsStorage(def, region.axis)) ||
                        SharedAxisQuery.storesSameData(def, sharer, region.axis)
                }
            }
            // A sharer whose z bytes the batch writes under other geometry is a conflict,
            // not a missing table: confirming a bigger batch cannot resolve it.
            val conflicts = missing.mapNotNull { sharer ->
                writes.firstOrNull { (def, _) -> def.zAxis.address == sharer.zAxis.address }
                    ?.let { (def, _) -> def to sharer }
            }
            if (conflicts.isNotEmpty()) {
                val (written, sharer) = conflicts.first()
                throw SharedAxisWriteRefusedException(
                    conflicts.map { it.second },
                    "Refusing to write '${region.tableDefinition.tableName}': '${written.tableName}' and " +
                        "'${sharer.tableName}' define the bytes at 0x${sharer.zAxis.address.toString(16)} differently"
                )
            }
            if (missing.isNotEmpty()) {
                throw SharedAxisWriteRefusedException(
                    missing,
                    "Refusing to write '${region.tableDefinition.tableName}': its " +
                        "${region.axis.id}-axis at 0x${start.toString(16)} is shared by " +
                        "${sharers.size} other map(s); the batch is missing: " +
                        missing.joinToString(", ") { "'${it.tableName}'" }
                )
            }
        }
    }

    private data class PreparedRegion(
        val axis: AxisDefinition,
        val bytes: ByteArray
    )

    private interface RegionView {
        val tableDefinition: TableDefinition
        val axis: AxisDefinition
        val bytes: ByteArray
    }

    private data class WriteRegion(
        override val tableDefinition: TableDefinition,
        override val axis: AxisDefinition,
        override val bytes: ByteArray
    ) : RegionView

    private fun prepareWriteRegions(
        tableDefinition: TableDefinition,
        map: Map3d,
        original: ByteArray
    ): List<PreparedRegion> {
        val regions = mutableListOf<PreparedRegion>()
        // Axis writes only apply when the map carries that axis's breakpoints.
        // A scalar map has empty x/y axes and writes only z. Guards compare
        // against indexCount, which is the axis's actual binary breakpoint count.
        val xAxis = tableDefinition.xAxis?.takeIf { it.address != INVALID_ADDRESS && map.xAxis.isNotEmpty() }
        val yAxis = tableDefinition.yAxis?.takeIf { it.address != INVALID_ADDRESS && map.yAxis.isNotEmpty() }
        val zAxis = tableDefinition.zAxis.takeIf { it.address != INVALID_ADDRESS }

        xAxis?.let { axis ->
            require(map.xAxis.size == axis.indexCount) {
                "Refusing to write '${tableDefinition.tableName}': x-axis has ${map.xAxis.size} " +
                    "points but the binary table holds ${axis.indexCount}. Breakpoint counts cannot change on write."
            }
        }
        yAxis?.let { axis ->
            require(map.yAxis.size == axis.indexCount) {
                "Refusing to write '${tableDefinition.tableName}': y-axis has ${map.yAxis.size} " +
                    "points but the binary table holds ${axis.indexCount}. Breakpoint counts cannot change on write."
            }
        }
        require(map.xAxis.all { it.isFinite() } && map.yAxis.all { it.isFinite() }) {
            "Refusing to write '${tableDefinition.tableName}': axes must contain only finite values"
        }
        val zRows = maxOf(tableDefinition.zAxis.rowCount, 1)
        val zCols = maxOf(tableDefinition.zAxis.columnCount, 1)
        zAxis?.let {
            require(map.zAxis.size == zRows && map.zAxis.all { row -> row.size == zCols }) {
                "Refusing to write '${tableDefinition.tableName}': z-data is " +
                    "${map.zAxis.size}×${map.zAxis.firstOrNull()?.size ?: 0} but the binary table is " +
                    "$zRows×$zCols. Map dimensions cannot change on write."
            }
        }

        // Encode every region before touching the BIN. Equation or range failures
        // therefore leave the original file byte-identical.
        val mismatchedAxes = mutableListOf<String>()
        xAxis?.let { axis ->
            val plan = prepareAxisRegion(tableDefinition, "x", axis, map.xAxis.toDoubleArray(), original)
            plan.region?.let(regions::add)
            plan.mismatch?.let(mismatchedAxes::add)
        }
        yAxis?.let { axis ->
            val plan = prepareAxisRegion(tableDefinition, "y", axis, map.yAxis.toDoubleArray(), original)
            plan.region?.let(regions::add)
            plan.mismatch?.let(mismatchedAxes::add)
        }
        zAxis?.let { axis ->
            val zFlat = DoubleArray(zRows * zCols)
            var index = 0
            if (axis.isColumnMajor) {
                for (j in 0 until zCols) for (i in 0 until zRows) zFlat[index++] = map.zAxis[i][j]
            } else {
                for (i in 0 until zRows) for (j in 0 until zCols) zFlat[index++] = map.zAxis[i][j]
            }
            regions += PreparedRegion(axis, encode(axis, zFlat))
        }

        // When the BIN's own breakpoints are out of order, the definition does not
        // describe this file (placeholder slots, a shifted address, a different
        // element size). Writing the map back exactly as it was read is harmless and
        // allowed; changing any of its bytes is refused, because the bytes the
        // definition points at are probably not this map.
        if (mismatchedAxes.isNotEmpty()) {
            val changesBytes = regions.any { region ->
                val start = region.axis.address
                val end = start.toLong() + region.bytes.size
                start < 0 || end > original.size.toLong() ||
                    !region.bytes.contentEquals(original.copyOfRange(start, end.toInt()))
            }
            require(!changesBytes) {
                "Refusing to write '${tableDefinition.tableName}': ${mismatchedAxes.joinToString("; ")}. " +
                    "The map can be saved unchanged, but not edited, until its definition matches this BIN."
            }
        }
        return regions
    }

    private class AxisPlan(val region: PreparedRegion?, val mismatch: String?)

    /**
     * Decides what to do with one axis of a write.
     *
     * When the requested breakpoints encode to exactly the bytes already in the
     * BIN, there is nothing to write. That is accepted whenever the BIN's own axis
     * is usable: strictly ordered in either direction (a negative scale such as
     * ME7 KFLAMKRL shows ascending raw breakpoints as descending values), or
     * ascending in raw terms with a repeated factory breakpoint (for example
     * [..., 100, 100, 110] in production MED17 files). Any other native axis
     * (constant placeholders, shuffled bytes) means the definition does not match
     * the file; the caller then accepts only a write that changes nothing.
     *
     * A changed axis must keep the native axis's order. A repeated native
     * breakpoint may only be preserved, never edited, and a constant or
     * out-of-order native axis may be replaced only by a strictly increasing one.
     */
    private fun prepareAxisRegion(
        tableDefinition: TableDefinition,
        label: String,
        axis: AxisDefinition,
        values: DoubleArray,
        original: ByteArray
    ): AxisPlan {
        val encoded = encode(axis, values)
        val start = axis.address
        val end = start.toLong() + encoded.size
        require(start >= 0 && end <= original.size.toLong()) {
            "Refusing to write '${tableDefinition.tableName}': $label-axis region " +
                "0x${start.toString(16)}..0x${end.toString(16)} is outside the " +
                "${original.size}-byte BIN"
        }

        val stride = axis.sizeBits / 8
        val originalBytes = original.copyOfRange(start, end.toInt())
        val nativeRaw = decodeRaw(originalBytes, axis)
        val nativeDirection = strictDirection(nativeRaw)
        val nativeHasRepeat = containsUsableAxisWithAdjacentDuplicate(originalBytes, stride)

        if (encoded.contentEquals(originalBytes)) {
            val usable = nativeDirection != 0 || (nativeHasRepeat && isNonDecreasing(nativeRaw))
            return when {
                usable -> AxisPlan(null, null)
                originalBytes.all { it == 0xFF.toByte() } -> AxisPlan(
                    null,
                    "this BIN has nothing stored where the definition puts its $label-axis " +
                        "(blank bytes at 0x${start.toString(16)}), so this definition does not match the file; " +
                        "it is probably for a different software layout, such as a code patch this BIN does not have"
                )
                else -> AxisPlan(
                    null,
                    "the BIN's own $label-axis is not in ascending or descending order " +
                        "(${values.contentToString()}), so this definition does not match the file"
                )
            }
        }

        require(!nativeHasRepeat) {
            "Refusing to write '${tableDefinition.tableName}': native $label-axis contains " +
                "a repeated breakpoint and may only be preserved unchanged; received " +
                values.contentToString()
        }

        if (nativeDirection != 0 && nativeRaw.size > 1) {
            val physicalDirection = nativeDirection * equationSlopeSign(axis)
            val ordered = values.all { it.isFinite() } &&
                strictDirection(values) == physicalDirection &&
                strictDirection(decodeRaw(encoded, axis)) == nativeDirection
            require(ordered) {
                "Refusing to write '${tableDefinition.tableName}': $label-axis must be strictly " +
                    "${if (physicalDirection > 0) "increasing" else "decreasing"}, like the BIN's own axis; " +
                    "received ${values.contentToString()}"
            }
        } else {
            require(isStrictlyIncreasingOrScalar(values)) {
                "Refusing to write '${tableDefinition.tableName}': $label-axis must be strictly increasing; " +
                    "received ${values.contentToString()}"
            }
        }
        return AxisPlan(PreparedRegion(axis, encoded), null)
    }

    /** Raw stored numbers of a contiguous axis region, as the ECU sees them. */
    private fun decodeRaw(bytes: ByteArray, axis: AxisDefinition): DoubleArray {
        val stride = axis.sizeBits / 8
        if (stride !in setOf(1, 2, 4)) return DoubleArray(0)
        val buffer = ByteBuffer.wrap(bytes)
            .order(if (axis.lsbFirst) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
        return DoubleArray(bytes.size / stride) { index ->
            val offset = index * stride
            when {
                axis.isFloat && stride == 4 -> buffer.getFloat(offset).toDouble()
                stride == 4 -> if (axis.isSigned) buffer.getInt(offset).toDouble()
                    else (buffer.getInt(offset).toLong() and 0xFFFF_FFFFL).toDouble()
                stride == 2 -> if (axis.isSigned) buffer.getShort(offset).toDouble()
                    else (buffer.getShort(offset).toInt() and 0xFFFF).toDouble()
                else -> if (axis.isSigned) buffer.get(offset).toDouble()
                    else (buffer.get(offset).toInt() and 0xFF).toDouble()
            }
        }
    }

    /** +1 strictly increasing, -1 strictly decreasing, 0 otherwise. One point counts as increasing. */
    private fun strictDirection(values: DoubleArray): Int {
        if (values.size <= 1) return 1
        if ((1 until values.size).all { values[it] > values[it - 1] }) return 1
        if ((1 until values.size).all { values[it] < values[it - 1] }) return -1
        return 0
    }

    private fun isNonDecreasing(values: DoubleArray): Boolean =
        (1 until values.size).all { values[it] >= values[it - 1] }

    private fun equationSlopeSign(axis: AxisDefinition): Int {
        val eq = axis.equation.trim().replace(axis.varId, "X")
        if (eq.isBlank() || eq == "X") return 1
        return if (evaluateForwardEquation(eq, 1.0) >= evaluateForwardEquation(eq, 0.0)) 1 else -1
    }

    private fun containsUsableAxisWithAdjacentDuplicate(bytes: ByteArray, stride: Int): Boolean {
        require(stride > 0) { "Axis element size must be at least one byte" }
        if (bytes.size < stride * 2) return false
        var hasDuplicate = false
        var hasDistinctValue = false
        for (offset in stride until bytes.size step stride) {
            var equal = true
            for (byteIndex in 0 until stride) {
                if (bytes[offset + byteIndex] != bytes[offset - stride + byteIndex]) {
                    equal = false
                    break
                }
            }
            if (equal) {
                hasDuplicate = true
            } else {
                hasDistinctValue = true
            }
        }
        // A completely constant/raw-zero synthetic axis has no usable range and
        // may be initialized by a strict requested axis. The preservation-only
        // exception is reserved for real native axes that have both a usable
        // range and at least one repeated breakpoint.
        return hasDuplicate && hasDistinctValue
    }

    private fun validateCompatibleOverlap(
        previous: RegionView,
        current: RegionView
    ) {
        val overlapStart = max(previous.axis.address, current.axis.address)
        val overlapEnd = minOf(
            previous.axis.address + previous.bytes.size,
            current.axis.address + current.bytes.size
        )
        if (overlapStart >= overlapEnd) return

        for (address in overlapStart until overlapEnd) {
            val previousByte = previous.bytes[address - previous.axis.address]
            val currentByte = current.bytes[address - current.axis.address]
            require(previousByte == currentByte) {
                "Refusing batch write: '${previous.tableDefinition.tableName}' and " +
                    "'${current.tableDefinition.tableName}' encode conflicting bytes at " +
                    "0x${address.toString(16)}"
            }
        }
    }

    private fun validateDecodedMap(
        tableDefinition: TableDefinition,
        requested: Map3d,
        decoded: Map3d
    ) {
        fun compareAxis(
            label: String,
            expected: Array<Double>,
            actual: Array<Double>,
            definition: AxisDefinition?
        ) {
            if (expected.isEmpty() || definition == null || definition.address == INVALID_ADDRESS) return
            require(actual.size == expected.size) {
                "Round-trip validation failed for '${tableDefinition.tableName}': " +
                    "$label-axis size ${actual.size} != ${expected.size}"
            }
            expected.indices.forEach { index ->
                val tolerance = quantizationTolerance(definition, expected[index])
                require(abs(actual[index] - expected[index]) <= tolerance) {
                    "Round-trip validation failed for '${tableDefinition.tableName}' " +
                        "$label[$index]: requested ${expected[index]}, decoded ${actual[index]}, " +
                        "tolerance $tolerance"
                }
            }
        }

        compareAxis("x", requested.xAxis, decoded.xAxis, tableDefinition.xAxis)
        compareAxis("y", requested.yAxis, decoded.yAxis, tableDefinition.yAxis)

        val rows = maxOf(tableDefinition.zAxis.rowCount, 1)
        val cols = maxOf(tableDefinition.zAxis.columnCount, 1)
        require(decoded.zAxis.size == rows && decoded.zAxis.all { it.size == cols }) {
            "Round-trip validation failed for '${tableDefinition.tableName}': decoded z-data is " +
                "${decoded.zAxis.size}×${decoded.zAxis.firstOrNull()?.size ?: 0}, expected $rows×$cols"
        }
        for (row in 0 until rows) {
            for (column in 0 until cols) {
                val expected = requested.zAxis[row][column]
                val actual = decoded.zAxis[row][column]
                val tolerance = quantizationTolerance(tableDefinition.zAxis, expected)
                require(abs(actual - expected) <= tolerance) {
                    "Round-trip validation failed for '${tableDefinition.tableName}' " +
                        "z[$row][$column]: requested $expected, decoded $actual, tolerance $tolerance"
                }
            }
        }
    }

    private fun replaceAtomically(file: File, staged: ByteArray) {
        val parent = file.absoluteFile.parentFile.toPath()
        val stagedPath = Files.createTempFile(parent, ".mxt-write-", ".bin")
        try {
            Files.copy(
                file.toPath(),
                stagedPath,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.COPY_ATTRIBUTES
            )
            Files.write(stagedPath, staged)
            FileChannel.open(stagedPath, StandardOpenOption.WRITE).use { it.force(true) }
            moveWhenTargetIsFree(stagedPath, file)
            // Persist the directory entry where supported. Some platforms do not
            // permit opening directories, so the atomic replacement remains the
            // required safety boundary and directory fsync is best-effort.
            runCatching {
                FileChannel.open(parent, StandardOpenOption.READ).use { it.force(true) }
            }
        } finally {
            Files.deleteIfExists(stagedPath)
        }
    }

    /**
     * Renames the validated staged image over the BIN, waiting out other readers.
     *
     * Issue #146: Windows refuses the rename while anyone holds the BIN open (the
     * app's own background re-read, an antivirus scan, a hex editor). Only the
     * rename of the SAME staged image is repeated; the BIN is never re-read or
     * re-staged, and the wait is bounded by [replaceRetryMillis].
     */
    private fun moveWhenTargetIsFree(stagedPath: Path, file: File) {
        val deadline = System.nanoTime() + replaceRetryMillis * 1_000_000
        var pause = 10L
        while (true) {
            try {
                atomicReplace(stagedPath, file.toPath())
                return
            } catch (e: FileSystemException) {
                // Windows reports a held file as access denied, or (sharing and
                // lock violations) as a plain FileSystemException whose reason text
                // is localised. The other subclasses cannot clear by waiting.
                val busy = e is AccessDeniedException || e.javaClass == FileSystemException::class.java
                if (!busy) throw e
                if (System.nanoTime() >= deadline) {
                    throw IOException(
                        "Could not replace '${file.name}': it stayed in use by another program, " +
                            "or access was denied, for ${replaceRetryMillis / 1000.0} s. The BIN was " +
                            "not changed. Close whatever has it open and write again. (${e.message})",
                        e
                    )
                }
                Thread.sleep(pause)
                pause = minOf(pause * 2, 200L)
            }
        }
    }

    /** The one rename that commits a write. Replaced only by tests that simulate a held BIN. */
    internal var atomicReplace: (Path, Path) -> Unit = ::moveAtomically

    internal fun moveAtomically(source: Path, target: Path) {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    /** How long a write waits for the BIN to be released before it gives up. */
    internal var replaceRetryMillis = 5_000L

    /**
     * The engineering-unit range an integer axis can encode, derived by
     * forward-evaluating the axis equation at the raw min/max. Returns null
     * for float axes (effectively unbounded). Read-only validation support:
     * screens use it to clamp or refuse values before a write (bug #15).
     */
    fun encodableRange(axis: AxisDefinition): ClosedFloatingPointRange<Double>? {
        if (axis.isFloat) return null
        val eq = axis.equation.trim().replace(axis.varId, "X").ifBlank { "X" }
        val rawMin = if (axis.isSigned) -(1L shl (axis.sizeBits - 1)).toDouble() else 0.0
        val rawMax = if (axis.isSigned) {
            ((1L shl (axis.sizeBits - 1)) - 1).toDouble()
        } else {
            if (axis.sizeBits == 32) 4_294_967_295.0 else ((1L shl axis.sizeBits) - 1).toDouble()
        }
        val atMin = evaluateForwardEquation(eq, rawMin)
        val atMax = evaluateForwardEquation(eq, rawMax)
        return minOf(atMin, atMax)..maxOf(atMin, atMax)
    }

    /** The engineering value [axis]'s equation gives for the stored integer [raw]. */
    fun decodeRaw(axis: AxisDefinition, raw: Long): Double =
        evaluateForwardEquation(axis.equation.trim().replace(axis.varId, "X").ifBlank { "X" }, raw.toDouble())

    /**
     * The engineering value [axis] reads back after [value] is written to it, or [value] itself
     * when the axis cannot store it (the write then refuses with its reason).
     */
    fun storedValue(axis: AxisDefinition, value: Double): Double {
        val bytes = runCatching { encode(axis, doubleArrayOf(value)) }.getOrNull() ?: return value
        val raw = decodeRaw(bytes, axis).singleOrNull() ?: return value
        return evaluateForwardEquation(axis.equation.trim().replace(axis.varId, "X").ifBlank { "X" }, raw)
    }

    // ─────────────────────────────────────────────────────────────────────
    // Low-level write: invert equation, encode, and write bytes
    // ─────────────────────────────────────────────────────────────────────

    private fun encode(axis: AxisDefinition, values: DoubleArray): ByteArray {
        val inverseEquation = buildInverseEquation(axis.equation, axis.varId)
        val forwardEquation = axis.equation.trim().replace(axis.varId, "X").ifBlank { "X" }
        val byteOrder = if (axis.lsbFirst) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        val stride = axis.sizeBits / 8

        // For each value: the unrounded inverse, and whether the nearest raw integer
        // decodes back to the requested value (see the snapping rule below).
        val rawValues = DoubleArray(values.size)
        val nearestDecodesToValue = BooleanArray(values.size)
        synchronized(engine) {
            val compiled = (engine as Compilable).compile(
                "function func(X) { return $inverseEquation }\n" +
                    "function fwd(X) { return $forwardEquation }"
            )
            compiled.eval(compiled.engine.getBindings(ScriptContext.ENGINE_SCOPE))
            val inv = compiled.engine as Invocable
            val step = if (axis.isFloat) 0.0 else abs(
                (inv.invokeFunction("fwd", 1.0) as Number).toDouble() -
                    (inv.invokeFunction("fwd", 0.0) as Number).toDouble()
            )
            for (index in values.indices) {
                val value = values[index]
                require(value.isFinite()) {
                    "Cannot encode non-finite value $value for '${axis.id}'"
                }
                val raw = (inv.invokeFunction("func", value) as Number).toDouble()
                require(raw.isFinite()) {
                    "Inverse equation produced non-finite value for '${axis.id}'"
                }
                rawValues[index] = raw
                if (!axis.isFloat && step > 0.0 && step.isFinite()) {
                    val decoded = (inv.invokeFunction("fwd", Math.rint(raw)) as Number).toDouble()
                    nearestDecodesToValue[index] = abs(decoded - value) <= step * 1e-6
                }
            }
        }
        val bb = ByteBuffer.allocate(values.size * stride).order(byteOrder)

        for (index in values.indices) {
            val value = values[index]
            // A value read from the BIN must go back as the same raw number. Its
            // inverse can land just below that integer (72.9999998 instead of 73)
            // when the scale has no exact binary form or the inverse equation was
            // reconstructed numerically, and truncation then drops one count.
            // Snap to the nearest integer when that integer decodes back to the
            // requested value (to within a millionth of a step) or the gap is only
            // floating-point noise. Genuinely fractional values keep truncation.
            val unrounded = rawValues[index]
            val nearest = Math.rint(unrounded)
            val raw = if (
                !axis.isFloat && (
                    nearestDecodesToValue[index] ||
                        abs(unrounded - nearest) <= 8 * Math.ulp(max(1.0, abs(unrounded)))
                    )
            ) {
                nearest
            } else unrounded

            if (!axis.isFloat) {
                val min = if (axis.isSigned) -(1L shl (axis.sizeBits - 1)).toDouble() else 0.0
                val max = if (axis.isSigned) {
                    ((1L shl (axis.sizeBits - 1)) - 1).toDouble()
                } else {
                    if (axis.sizeBits == 32) 4_294_967_295.0 else ((1L shl axis.sizeBits) - 1).toDouble()
                }
                require(raw in min..max) {
                    val range = runCatching { encodableRange(axis) }.getOrNull()
                    "Value $value encodes to $raw, outside ${axis.sizeBits}-bit " +
                        "${if (axis.isSigned) "signed" else "unsigned"} range for '${axis.id}'" +
                        (range?.let {
                            "; the maximum encodable value is ${it.endInclusive} " +
                                "(minimum ${it.start})"
                        } ?: "")
                }
            }

            when {
                axis.isFloat && stride == 4 -> bb.putFloat(raw.toFloat())
                stride == 4 -> bb.putInt(raw.toLong().toInt())
                stride == 2 -> bb.putShort(raw.toLong().toShort())
                else -> bb.put(raw.toLong().toByte())
            }
        }
        return bb.array()
    }

    // ─────────────────────────────────────────────────────────────────────
    // Inverse equation builder
    //
    // Handles the common ME7 forms produced by Bosch / TunerPro translators:
    //   A * X
    //   A * X + B  /  A * X - B
    //   (X + B) / A  (already inverted form)
    //   X + B  /  X - B
    //   X / A  /  X * A
    //
    // Composite affine expressions are detected numerically. Anything
    // non-linear or non-invertible fails closed before any bytes are staged.
    //
    // "X" in the inverse equation always stands for the engineering-unit
    // value (the value shown in the table).  The result is the raw integer.
    // ─────────────────────────────────────────────────────────────────────

    internal fun buildInverseEquation(equation: String, varId: String): String {
        // Normalise: replace the variable id with X so the inverse is always
        // in terms of X regardless of what the XDF varId was.
        val eq = foldDoubledSigns(equation.trim().replace(varId, "X"))
        if (eq.isBlank() || eq == "X") return "X"

        // ── Pattern: A * X  (+ or - B optional) ─────────────────────────
        // Matches:  0.023438 * X   |   0.75 * X + 18   |   0.75 * X - 18
        val mulAdd = Regex(
            """^([+-]?\s*\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)\s*\*\s*X\s*([+-]\s*\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)?$"""
        ).matchEntire(eq)
        if (mulAdd != null) {
            val a = mulAdd.groupValues[1].replace(" ", "").toDoubleOrNull()
            val bStr = mulAdd.groupValues[2].replace(" ", "")
            val b = bStr.toDoubleOrNull()
            if (a != null && a != 0.0) {
                return if (b != null) "(X - $b) / $a" else "X / $a"
            }
        }

        // ── Pattern: X * A  (+ or - B optional) ─────────────────────────
        val xMulAdd = Regex(
            """^X\s*\*\s*([+-]?\s*\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)\s*([+-]\s*\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)?$"""
        ).matchEntire(eq)
        if (xMulAdd != null) {
            val a = xMulAdd.groupValues[1].replace(" ", "").toDoubleOrNull()
            val bStr = xMulAdd.groupValues[2].replace(" ", "")
            val b = bStr.toDoubleOrNull()
            if (a != null && a != 0.0) {
                return if (b != null) "(X - $b) / $a" else "X / $a"
            }
        }

        // ── Pattern: X + B  /  X - B ─────────────────────────────────────
        val xAddSub = Regex(
            """^X\s*([+-])\s*(\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)$"""
        ).matchEntire(eq)
        if (xAddSub != null) {
            val sign = xAddSub.groupValues[1]
            val b    = xAddSub.groupValues[2]
            return if (sign == "+") "X - $b" else "X + $b"
        }

        // ── Pattern: X / A ───────────────────────────────────────────────
        val xDiv = Regex(
            """^X\s*/\s*(\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)$"""
        ).matchEntire(eq)
        if (xDiv != null) {
            val a = xDiv.groupValues[1].toDoubleOrNull()
            if (a != null && a != 0.0) return "X * $a"
        }

        // ── General affine fallback ────────────────────────────────────────
        // XDFs commonly express a linear conversion in composite form, e.g.
        // X/16384*100 or (X+40)/0.75. Detect the affine slope/intercept by
        // evaluating the forward equation. Non-linear or constant equations
        // fail closed rather than silently writing engineering units as raw data.
        val f0 = evaluateForwardEquation(eq, 0.0)
        val f1 = evaluateForwardEquation(eq, 1.0)
        val f2 = evaluateForwardEquation(eq, 2.0)
        val slope = f1 - f0
        val secondStep = f2 - f1
        val tolerance = max(1e-10, max(abs(slope), abs(secondStep)) * 1e-9)
        require(slope.isFinite() && abs(slope) > tolerance && abs(secondStep - slope) <= tolerance) {
            "Unsupported non-linear or non-invertible equation for '$varId': $equation"
        }
        return "(X - $f0) / $slope"
    }

    /**
     * TunerPro exports affine scales as "0.019531 * X+ -50.000000". Fold the
     * doubled sign so the exact inverse is used instead of the numeric fallback.
     */
    private fun foldDoubledSigns(equation: String): String =
        equation
            .replace(Regex("""\+\s*-\s*"""), "- ")
            .replace(Regex("""-\s*-\s*"""), "+ ")
            .replace(Regex("""-\s*\+\s*"""), "- ")
            .replace(Regex("""\+\s*\+\s*"""), "+ ")

    private fun evaluateForwardEquation(equation: String, raw: Double): Double =
        synchronized(engine) {
            val compiled = (engine as Compilable).compile(
                "function forward(X) { return $equation }"
            )
            compiled.eval(compiled.engine.getBindings(ScriptContext.ENGINE_SCOPE))
            val value = (compiled.engine as Invocable).invokeFunction("forward", raw) as? Number
                ?: throw IllegalArgumentException("Equation did not return a number: $equation")
            value.toDouble().also {
                require(it.isFinite()) { "Equation produced a non-finite value: $equation" }
            }
        }

    private fun quantizationTolerance(axis: AxisDefinition, expected: Double): Double {
        if (axis.isFloat) return max(1e-6, abs(expected) * 1e-6)
        val eq = axis.equation.trim().replace(axis.varId, "X")
        if (eq.isBlank() || eq == "X") return 1.000000001
        val atZero = evaluateForwardEquation(eq, 0.0)
        val atOne = evaluateForwardEquation(eq, 1.0)
        return max(1e-9, abs(atOne - atZero) * 1.000000001)
    }

    private fun isStrictlyIncreasingOrScalar(axis: DoubleArray): Boolean =
        axis.size <= 1 || (1 until axis.size).all { axis[it].isFinite() && axis[it] > axis[it - 1] }
}
