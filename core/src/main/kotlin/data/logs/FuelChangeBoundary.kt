package data.logs

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.model.injector.InjectorTables
import domain.model.maf.MafMaps
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.ProjectWorkspaceState
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import ecu.registry.EcuModules
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale

/**
 * Determines which revisions of a car share identical BIN fueling maps with the reference revision
 * ("since the last fuel change", used by `LogScope.SINCE_FUEL_CHANGE`: PFI Share, Fuel Trim, MED17 Boost Request).
 *
 * Comparing raw BIN byte slices of the fueling tables avoids false boundaries from unrelated edits (boost duty,
 * timing, load ceiling) while guaranteeing a hard boundary whenever any fueling table or switch slot changed.
 */
object FuelChangeBoundary {

    private val FUEL_FAMILIES: List<CalibrationMapFamily> = listOf(
        CalibrationMapFamily.KRKATE_PFI,
        CalibrationMapFamily.KRKATE_GDI,
        CalibrationMapFamily.PFI_SHARE_WARM,
        CalibrationMapFamily.PFI_SHARE_AVG_TEMP,
        CalibrationMapFamily.RKW_TRIM,
    )

    private val FUEL_SLOTS: List<CalibrationMapSlot> = listOf(
        CalibrationMapSlot.KRKTE,
        CalibrationMapSlot.KRKTE_PFI,
        CalibrationMapSlot.KRKTE_GDI,
        CalibrationMapSlot.TVUB_PFI,
        CalibrationMapSlot.RKW,
        CalibrationMapSlot.MLHFM,
    )

    /**
     * Collects all fueling [TableDefinition]s for [family]:
     * 1. Native and flex-fuel / map-switched tables discovered by [ecu.api.MapWriteTargetPolicy] for [FUEL_FAMILIES].
     * 2. Explicitly assigned tables in [assignments] for [FUEL_SLOTS].
     * 3. Named FKKVS, TVUB and KFKHFM tables on the legacy fueling pages.
     */
    fun selectFuelDefinitions(
        family: EcuPlatform,
        tables: List<Pair<TableDefinition, Map3d>>,
        assignments: Map<String, MapAssignment>,
        allDefinitions: List<TableDefinition> = tables.map { it.first },
    ): List<TableDefinition> {
        val found = LinkedHashMap<String, TableDefinition>()
        fun record(def: TableDefinition) {
            val key = "${def.zAxis.address}:${def.zAxis.rowCount}x${def.zAxis.columnCount}:${def.zAxis.sizeBits}:${def.tableName}"
            found.putIfAbsent(key, def)
        }

        if (tables.isNotEmpty()) {
            val module = EcuModules.forPlatform(family)
            val policy = module.writeTargetPolicy
            for (mapFamily in FUEL_FAMILIES) {
                val catalog = policy.discoverTargets(mapFamily, tables)
                for ((def, _) in catalog.nativeTables) record(def)
                for (slot in catalog.gasolineSlots) record(slot.definition)
                for (slot in catalog.ethanolSlots) record(slot.definition)
            }
            val capabilities = module.workflow.capabilities
            if (capabilities.hasMlhfmTable || capabilities.hasFkkvsTab) {
                for (symbols in listOf(arrayOf("FKKVS"), arrayOf("TVUB", "TVUBAT"), arrayOf("KFKHFM"))) {
                    InjectorTables.find(tables, *symbols)?.let { record(MapSlotResolver.liveVariant(it, tables).first) }
                }
                // The KFKHFM the MAF page writes counts however the definition names it.
                MafMaps.kfkhfm(tables)?.let { record(it.first) }
            }
        }

        val defsPool = if (allDefinitions.isNotEmpty()) allDefinitions else tables.map { it.first }
        if (defsPool.isNotEmpty() && assignments.isNotEmpty()) {
            for (slot in FUEL_SLOTS) {
                val assignment = assignments[slot.storageKey]?.takeIf { it.assigned } ?: continue
                val matched = matchAssignment(assignment, defsPool)
                if (matched != null) record(matched)
            }
        }

        return found.values.toList()
    }

    private fun matchAssignment(assignment: MapAssignment, definitions: List<TableDefinition>): TableDefinition? {
        val title = assignment.title?.takeIf { it.isNotEmpty() }
        val desc = assignment.description?.takeIf { it.isNotEmpty() }
        val unit = assignment.unit?.takeIf { it.isNotEmpty() }
        // Exact triple match first, matching MapPreference resolution order.
        definitions.firstOrNull { d ->
            (title == null || d.tableName == title) &&
                (desc == null || d.tableDescription == desc) &&
                (unit == null || d.zAxis.unit == unit)
        }?.let { return it }
        if (title != null) {
            definitions.firstOrNull { it.tableName.equals(title, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    /** Byte range `[offset, offset + length)` inside a BIN file. */
    internal data class ByteRange(val offset: Int, val length: Int) : Comparable<ByteRange> {
        override fun compareTo(other: ByteRange): Int {
            val c = offset.compareTo(other.offset)
            return if (c != 0) c else length.compareTo(other.length)
        }
    }

    internal fun byteRangesFor(definitions: List<TableDefinition>): List<ByteRange> {
        val ranges = LinkedHashSet<ByteRange>()
        for (def in definitions) {
            axis1dRange(def.xAxis)?.let { ranges.add(it) }
            axis1dRange(def.yAxis)?.let { ranges.add(it) }
            axis2dRange(def.zAxis)?.let { ranges.add(it) }
        }
        return ranges.sorted()
    }

    private fun axis1dRange(axis: AxisDefinition?): ByteRange? {
        if (axis == null || axis.isVirtual || axis.indexCount <= 0 || axis.sizeBits < 8 || axis.address < 0) return null
        val elemBytes = axis.sizeBits / 8
        val minorSkip = axis.minorStrideBits / 8
        if (elemBytes <= 0 || minorSkip < 0) return null
        val span = (axis.indexCount.toLong() - 1L) * (elemBytes + minorSkip) + elemBytes
        if (span <= 0 || span > Int.MAX_VALUE) return null
        return ByteRange(axis.address, span.toInt())
    }

    private fun axis2dRange(axis: AxisDefinition): ByteRange? {
        if (axis.address <= 0 || axis.sizeBits < 8) return null
        val rows = maxOf(axis.rowCount, 1)
        val cols = maxOf(axis.columnCount, 1)
        val elemBytes = axis.sizeBits / 8
        val minorSkip = axis.minorStrideBits / 8
        if (elemBytes <= 0 || minorSkip < 0) return null
        val elemStep = elemBytes + minorSkip
        val minRowBytes = elemStep * cols
        val rowSizeBytes = if (axis.majorStrideBits > 0) axis.majorStrideBits / 8 else minRowBytes
        if (!axis.isColumnMajor && rowSizeBytes < minRowBytes) return null
        val span = if (axis.isColumnMajor) {
            val total = rows.toLong() * cols.toLong()
            (total - 1L) * elemStep + elemBytes
        } else {
            val lastRow = (cols.toLong() - 1L) * elemStep + elemBytes
            (rows.toLong() - 1L) * rowSizeBytes + lastRow
        }
        if (span <= 0 || span > Int.MAX_VALUE) return null
        return ByteRange(axis.address, span.toInt())
    }

    /** Stable signature of the byte ranges hashed by [fingerprintBin], for cache keying. */
    fun definitionsSignature(definitions: List<TableDefinition>): String {
        val ranges = byteRangesFor(definitions)
        if (ranges.isEmpty()) return ""
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteBuffer.allocate(8)
        for (r in ranges) {
            buf.clear()
            buf.putInt(r.offset)
            buf.putInt(r.length)
            md.update(buf.array())
        }
        return md.digest().toHex()
    }

    /**
     * Computes a SHA-256 fingerprint of the raw BIN bytes of [definitions] inside [binFile].
     * Returns `null` when [definitions] yield no valid in-bounds byte slices or [binFile] cannot be read.
     */
    fun fingerprintBin(binFile: File, definitions: List<TableDefinition>): String? {
        if (!binFile.isFile || definitions.isEmpty()) return null
        val ranges = byteRangesFor(definitions)
        if (ranges.isEmpty()) return null
        return runCatching {
            RandomAccessFile(binFile, "r").use { raf ->
                val fileLen = raf.length()
                val md = MessageDigest.getInstance("SHA-256")
                val headerBuf = ByteBuffer.allocate(8)
                var hashedAny = false
                for (r in ranges) {
                    if (r.offset.toLong() + r.length.toLong() > fileLen) continue
                    headerBuf.clear()
                    headerBuf.putInt(r.offset)
                    headerBuf.putInt(r.length)
                    md.update(headerBuf.array())
                    val slice = ByteArray(r.length)
                    raf.seek(r.offset.toLong())
                    raf.readFully(slice)
                    md.update(slice)
                    hashedAny = true
                }
                if (!hashedAny) null else md.digest().toHex()
            }
        }.getOrNull()
    }

    /**
     * Returns the set of revisions contiguous with [refRevision] whose fueling fingerprint equals [refRevision]'s.
     *
     * Walks downward (`r < refRevision`) and stops at the first revision whose fueling bytes differ (so an earlier
     * revision before a fuel change stays excluded even if a later revision reverted to matching bytes), and walks
     * upward (`r > refRevision`) stopping at the first fuel change.
     *
     * Returns `null` when [refRevision] has no fingerprint (definitions not loaded or BIN unavailable), signaling the
     * caller to fall back conservatively to `THIS_REVISION`.
     */
    fun agreeingFuelRevisions(
        revisionsSortedAsc: List<Int>,
        refRevision: Int,
        fingerprints: Map<Int, String>,
    ): Set<Int>? {
        val refHash = fingerprints[refRevision] ?: return null
        val refIdx = revisionsSortedAsc.indexOf(refRevision)
        if (refIdx < 0) return setOf(refRevision)

        val agreeing = LinkedHashSet<Int>()
        agreeing.add(refRevision)

        for (i in refIdx - 1 downTo 0) {
            val rev = revisionsSortedAsc[i]
            if (fingerprints[rev] == refHash) {
                agreeing.add(rev)
            } else {
                break
            }
        }
        for (i in refIdx + 1 until revisionsSortedAsc.size) {
            val rev = revisionsSortedAsc[i]
            if (fingerprints[rev] == refHash) {
                agreeing.add(rev)
            } else {
                break
            }
        }
        return agreeing
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(Locale.ROOT, it) }
}

/**
 * FKKVS's draft rule: what the draft changed in any fueling map but FKKVS has already answered part of the trims, so
 * the automatic logs are left out. The FKKVS page and a log's own page ask here.
 *
 * Without a parent the draft differs; with no maps to compare or bytes that cannot be read it does not, as the FKKVS
 * page has it. MAF's [domain.session.draftChangesFkkvs] says it differs where it cannot tell: correcting MLHFM from
 * trims FKKVS has already answered would take the same error out twice.
 */
data class FkkvsDraftInput(
    val file: File,
    val parent: File?,
    // The published values let a calibration reread invalidate just the relevant inputs.
    // Eligibility itself is determined by the raw bytes.
    val otherFueling: List<Pair<TableDefinition, Map3d?>>,
) {
    fun fuelDiffers(): Boolean {
        val parentFile = parent ?: return true
        val definitions = otherFueling.map { it.first }
        if (definitions.isEmpty()) return false
        val current = FuelChangeBoundary.fingerprintBin(file, definitions) ?: return false
        val previous = FuelChangeBoundary.fingerprintBin(parentFile, definitions) ?: return false
        return current != previous
    }
}

/** Null without a draft that is the file being read: nothing is left out then. */
fun fkkvsDraftInput(workspace: ProjectWorkspaceState, calibration: CalibrationRepository): FkkvsDraftInput? {
    val cal = calibration.state.value
    val draft = workspace.openDraft?.takeIf { it.binFile == cal.mapSource } ?: return null
    val family = workspace.openCarFamily ?: return null
    val parentFile = workspace.revisions.firstOrNull { it.number == draft.parent && it.hasOpenDefinition }?.file
    val assignments = calibration.selectedMapAssignments()
    val tables = cal.tables
    val fuelDefs = FuelChangeBoundary.selectFuelDefinitions(family, tables, assignments, cal.allTableDefinitions)
    val mlhfm = calibration.findMapByStorageKey(CalibrationMapSlot.MLHFM.storageKey, tables)
        ?: InjectorTables.find(tables, "MLHFM")?.let { MapSlotResolver.liveVariant(it, tables) }
    val kfkhfm = InjectorTables.find(tables, "KFKHFM")?.let { MapSlotResolver.liveVariant(it, tables) }
    val corrections = listOfNotNull(mlhfm?.first, kfkhfm?.first)
    val fkkvs = InjectorTables.find(tables, "FKKVS")?.first
    val tableMaps = tables.toMap()
    val otherFueling = (fuelDefs + corrections).distinct().filter { it != fkkvs && !InjectorTables.matches(it, "FKKVS") }
        .map { it to tableMaps[it] }
    return FkkvsDraftInput(draft.binFile, parentFile, otherFueling)
}
