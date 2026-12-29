package data.parser.kp

import data.parser.winols.WinOlsScale
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

/**
 * Parses WinOLS KP files and exposes both [KpMapHint] objects (name + address)
 * and full [KpMapDefinition] objects (dimensions, scaling, units, axis addresses).
 *
 * ## Format overview
 * A KP file is a proprietary EVC/WinOLS binary container:
 *   - Bytes 0..N : WinOLS binary header (magic: `WinOLS File\0`)
 *   - Embedded ZIP archive containing a single entry named `intern`
 *   - `intern` : a flag, declared map count, then variable-length records
 *
 * The original ME7 heuristic reader below is retained for its established
 * fixtures. When it recognizes no maps, supported v2 containers use [KpV2Parser],
 * which walks the complete counted stream and preserves explicit encodings.
 *
 * ## Legacy heuristic fields
 * From each record we extract:
 *   1. Description string  — null-terminated at offset 16
 *   2. Name string         — pattern `[A-Z][A-Z0-9_]+ (AR HEXADDR)`
 *   3. AR address          — hex address from the name annotation
 *   4. Dimensions          — cols/rows at ne+61 (u32 pair)
 *   5. Z-axis units        — null-terminated string at ne+89
 *   6. Z-axis scale        — float64_le at ue+0
 *   7. Z-axis address      — u32_le at ue+16
 *   8. Bit width           — derived from (z_end - z_addr) * 8 / (cols × rows)
 *   9. X/Y axis units, scale, address — from subsequent string/float/u32 fields
 *
 * See `technical/me7/me7-kp-format.md` for the full reverse-engineering notes.
 */
object KpHintParser {

    // Regex: captures "MAPNAME (AR 1E3B0)" or "MAPNAME (AR 1E3B0, RS4 ...)"
    private val NAME_WITH_ADDR_RE = Regex("""([A-Z][A-Z0-9_]{1,24}) \(AR ([0-9A-F]{4,6})""")
    // Regex: plain name without address — at least 2 uppercase chars, ends at null
    private val PLAIN_NAME_RE = Regex("""^([A-Z][A-Z0-9_]{1,24})$""")
    // The start of a counted-reading name carrying an AR note, as the legacy scan matches it.
    private val ANNOTATED_PREFIX_RE = Regex("""^([A-Z][A-Z0-9_]{1,24}) \(AR ([0-9A-F]{4,6})""")
    // A plain name as the counted v2 reading gives it: may carry a space, as in "KFZW 16",
    // but never an "(AR …)" note, which the legacy scan already handles.
    private val PLAIN_COUNTED_NAME_RE = Regex("""^[A-Z][A-Z0-9_]{1,24}( [A-Z0-9_]{1,8})*$""")

    // A map the KP names with an "(RS4 …)" note, as in "KFURL (RS4 1C2C2)": offered under the plain name (#309).
    private val RS4_ANNOTATED_RE = Regex("""^([A-Z][A-Z0-9_]{1,24}) \(RS4 ([0-9A-F]{4,6})\b""")

    // ZIP magic embedded somewhere inside the KP file
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    // ── Public API ────────────────────────────────────────────────────────

    /** Parse [file] synchronously and return the extracted hints. */
    fun parseFile(file: File): List<KpMapHint> = parseFileFull(file).first

    fun parseFileDefinitions(file: File): List<KpMapDefinition> = parseFileFull(file).second

    fun parseFileFull(file: File): Pair<List<KpMapHint>, List<KpMapDefinition>> = parseBytesFull(file.readBytes())

    internal fun parseBytesFull(raw: ByteArray): Pair<List<KpMapHint>, List<KpMapDefinition>> {
        val header = parseContainerHeader(raw)
        if (header != null && header.series == 1) {
            val mapOffset = locateV1MapListOffset(raw) ?: return emptyList<KpMapHint>() to emptyList()
            val entries = runCatching { KpV2Parser.entriesV1(raw, mapOffset) }.getOrNull()
                ?: return emptyList<KpMapHint>() to emptyList()
            return summarizeCounted(entries)
        }
        val internBytes = extractInternBlob(raw) ?: return emptyList<KpMapHint>() to emptyList()
        if (header != null && (header.series == 5 || header.series == 8)) {
            val entries = runCatching { KpOls5Parser.entries(internBytes, header.headerId) }.getOrNull()
            if (entries != null) return summarizeCounted(entries)
        }
        if (header != null && header.series in 2..3 && header.headerLen == 0) {
            val entries = runCatching { KpV2Parser.entriesHybrid(internBytes) }.getOrNull()
            if (entries != null) return summarizeCounted(entries)
        }
        val legacy = parseInternBlob(internBytes)
        val isV2 = header != null && header.series in 2..3 && header.headerLen != 0
        if (legacy.first.isNotEmpty()) {
            if (!isV2) return legacy
            val entries = runCatching { KpV2Parser.entries(internBytes, strict = false) }.getOrNull() ?: return legacy
            return withRs4NamedMaps(
                withPlainNamedMaps(withCountedArLayouts(legacy, entries), KpV2Parser.summarize(entries)),
                entries
            )
        }
        if (isV2) return KpV2Parser.summarize(KpV2Parser.entries(internBytes, strict = false))
        return legacy
    }

    private data class ContainerHeader(val headerId: Int, val headerLen: Int) {
        val series: Int get() = headerId / 100
    }

    private val WINOLS_SIGNATURE = "WinOLS File\u0000".toByteArray(Charsets.ISO_8859_1)

    private fun parseContainerHeader(raw: ByteArray): ContainerHeader? {
        if (raw.size < 24) return null
        if (readU32(raw, 0) != 11) return null
        for (i in WINOLS_SIGNATURE.indices) {
            if (raw[4 + i] != WINOLS_SIGNATURE[i]) return null
        }
        return ContainerHeader(headerId = readU32(raw, 16), headerLen = readU32(raw, 20))
    }

    /**
     * Walks the V1 (`1xx`) outer header past `0x5c` to the inline counted map list (`count`, records).
     * Layout: Filename, Version, 30B, -1, 163B, -1, 29B, 144B, -1, 4B, EndOffset(4), EndTag(12),
     * Project.Name, NameTag(16), Project.Version, VersionTag(16), Build(4).
     */
    private fun locateV1MapListOffset(raw: ByteArray): Int? {
        if (raw.size < 0x5c) return null
        var pos = 0x5c
        fun take(n: Int): Boolean {
            if (n < 0 || pos + n > raw.size) return false
            pos += n
            return true
        }
        fun readI32(): Int? {
            if (pos + 4 > raw.size) return null
            val v = readU32(raw, pos)
            pos += 4
            return v
        }
        fun skipStr(): Boolean {
            val n = readI32() ?: return false
            if (n == 0) return true
            if (n < 0 || n > 65536 || pos + n + 1 > raw.size) return false
            if (raw[pos + n] != 0.toByte()) return false
            pos += n + 1
            return true
        }
        fun expectTerm(): Boolean = readI32() == -1

        if (!skipStr() || !skipStr()) return null // Filename, Version
        if (!take(30) || !expectTerm()) return null
        if (!take(163) || !expectTerm()) return null
        if (!take(29) || !take(144) || !expectTerm()) return null
        if (!take(4)) return null
        if (!take(4 + 12)) return null // EndOffset + EndTag
        if (!skipStr() || !take(16)) return null // Project.Name + NameTag
        if (!skipStr() || !take(16)) return null // Project.Version + VersionTag
        if (!take(4)) return null // Build
        return pos
    }

    private fun firstCountedByPrefix(
        entries: List<KpV2Parser.Entry>,
        prefix: Regex,
    ): LinkedHashMap<String, KpV2Parser.Entry> {
        val firstOfName = LinkedHashMap<String, KpV2Parser.Entry>()
        for (entry in entries) {
            val name = prefix.find(entry.hint.name)?.groupValues?.get(1) ?: continue
            firstOfName.putIfAbsent(name, entry)
        }
        return firstOfName
    }

    private fun asCountedDefinition(
        entry: KpV2Parser.Entry,
        name: String,
        arAddress: Int = entry.definition?.zAddress ?: -1,
    ): KpMapDefinition? {
        val counted = entry.definition ?: return null
        return counted.copy(
            name = name,
            arAddress = arAddress,
            tableDefinition = counted.tableDefinition?.copy(tableName = name, kpAddressNote = false),
            addressNote = false
        )
    }

    /**
     * The hints and definitions of a file read record by record with no legacy scan (`1xx`, `5xx`, `8xx` and hybrid).
     * Names lose their "(AR …)" and "(RS4 …)" notes as on the `292`/`329` path: the first record of an AR name counts
     * and is known by the note's address; for RS4 see [withRs4NamedMaps].
     */
    private fun summarizeCounted(entries: List<KpV2Parser.Entry>): Pair<List<KpMapHint>, List<KpMapDefinition>> {
        val noted = firstCountedByPrefix(entries, ANNOTATED_PREFIX_RE)
        fun noteAddress(entry: KpV2Parser.Entry) =
            ANNOTATED_PREFIX_RE.find(entry.hint.name)!!.groupValues[2].toInt(16)
        val arHints = noted.map { (name, entry) -> KpMapHint(name, entry.hint.description, noteAddress(entry)) }
        val arDefs = noted.mapNotNull { (name, entry) -> asCountedDefinition(entry, name, noteAddress(entry)) }
        val (hints, defs) = KpV2Parser.summarize(
            entries.filterNot {
                ANNOTATED_PREFIX_RE.containsMatchIn(it.hint.name) || RS4_ANNOTATED_RE.containsMatchIn(it.hint.name)
            }
        )
        val arDefined = arDefs.mapTo(mutableSetOf()) { it.name }
        val base = (arHints + hints.filter { it.name !in noted }).sortedBy { it.name } to
            (arDefs + defs.filter { it.name !in arDefined }).sortedBy { it.name }
        return withRs4NamedMaps(base, entries)
    }

    /**
     * The legacy scan finds the axes of a map named like `KFMIOP (AR 167FE)` by looking
     * for unit strings near its record, and gives every axis the values' bit width. In the
     * ME7 551M KP that puts 29 of its 93 maps' axes in the wrong place (KFMIOP's load axis
     * at 0x10000 instead of 0x162E8) and reads 8-bit axes as 16-bit (KFLDRQ2's rpm axis),
     * so those maps showed wrong breakpoints and were refused for editing (#138).
     *
     * When the same file reads cleanly as a counted v2 container, each such map takes the
     * counted reading of its first record of that name — the record the legacy scan also
     * read — under the legacy name, with `addressNote = false`. Where the counted reading
     * has that record but cannot describe its layout (an axis WinOLS computes rather than
     * stores), the map stays a hint, since the legacy layout cannot be trusted either. A
     * map the counted reading does not have keeps its legacy definition (`addressNote = true`).
     */
    private fun withCountedArLayouts(
        legacy: Pair<List<KpMapHint>, List<KpMapDefinition>>,
        entries: List<KpV2Parser.Entry>,
    ): Pair<List<KpMapHint>, List<KpMapDefinition>> {
        val firstByName = firstCountedByPrefix(entries, ANNOTATED_PREFIX_RE)
        val definitions = legacy.second.mapNotNull { def ->
            val entry = firstByName[def.name] ?: return@mapNotNull def
            asCountedDefinition(entry, def.name, def.arAddress)
        }
        return legacy.first to definitions
    }

    /**
     * The legacy scan reads a full layout only for maps named like `KFPBRK (AR 1E3B0)`.
     * Maps with a plain name, such as `KFZW` or `KFZW 16`, come out of it as hints with
     * no address and no layout, so a KP file loaded on its own could not open them.
     * When the same file is also a counted v2 container that reads cleanly from end to
     * end, the counted reading supplies those maps: every map the legacy scan already
     * defines keeps its legacy definition, and only plain-named maps (no `(AR …)` note)
     * that the legacy scan left without one are taken from the counted reading. Hints
     * for those maps get the address the counted reading found.
     */
    private fun withPlainNamedMaps(
        legacy: Pair<List<KpMapHint>, List<KpMapDefinition>>,
        counted: Pair<List<KpMapHint>, List<KpMapDefinition>>,
    ): Pair<List<KpMapHint>, List<KpMapDefinition>> {
        val (legacyHints, legacyDefs) = legacy
        val defined = legacyDefs.mapTo(mutableSetOf()) { it.name }
        val added = counted.second.filter { it.name !in defined && PLAIN_COUNTED_NAME_RE.matches(it.name) }
        if (added.isEmpty()) return legacy
        val addressOf = added.associate { it.name to it.zAddress }
        val hints = legacyHints.map { hint ->
            val address = addressOf[hint.name]
            if (hint.arAddress < 0 && address != null) hint.copy(arAddress = address) else hint
        }
        val hinted = hints.mapTo(mutableSetOf()) { it.name }
        val newHints = added.filter { it.name !in hinted }.map { KpMapHint(it.name, it.description, it.zAddress) }
        return (hints + newHints).sortedBy { it.name } to (legacyDefs + added).sortedBy { it.name }
    }

    /**
     * The 2019 KP names KFURL "KFURL (RS4 1C2C2)" and KFPRG "KFPRG (RS4 1C226)". The note is a cross-reference to
     * the RS4 variant, not part of the name, and not the map's address: the counted record holds that (KFURL z
     * 0x1BDCA, KFPRG z 0x1BD2E, as in the DAMOS). The legacy reader cannot take these records: it strips the `°` of
     * the axis unit "°KW" and so reads the y axis one byte off. Every map with an "(RS4 …)" note that the legacy
     * scan left without a definition is therefore taken from the counted reading, under its plain name and with the
     * counted layout. The stock map is the first of the stream: later copies of the name, in the 5120 folder, scale
     * differently and are left out, as the duplicates of a plain-named map are. `(AR …)` maps are not touched.
     */
    private fun withRs4NamedMaps(
        base: Pair<List<KpMapHint>, List<KpMapDefinition>>,
        entries: List<KpV2Parser.Entry>,
    ): Pair<List<KpMapHint>, List<KpMapDefinition>> {
        val (hints, defs) = base
        val defined = defs.mapTo(mutableSetOf()) { it.name }
        val added = firstCountedByPrefix(entries, RS4_ANNOTATED_RE).mapNotNull { (name, entry) ->
            if (name in defined) null else asCountedDefinition(entry, name)
        }
        if (added.isEmpty()) return base
        val addressOf = added.associate { it.name to it.zAddress }
        val updated = hints.map { hint ->
            val address = addressOf[hint.name]
            if (hint.arAddress < 0 && address != null) hint.copy(arAddress = address) else hint
        }
        val hinted = updated.mapTo(mutableSetOf()) { it.name }
        val newHints = added.filter { it.name !in hinted }.map { KpMapHint(it.name, it.description, it.zAddress) }
        return (updated + newHints).sortedBy { it.name } to (defs + added).sortedBy { it.name }
    }

    // ── Internal helpers ──────────────────────────────────────────────────

    /** Locate the embedded ZIP archive inside the raw KP bytes, open it, and
     * return the contents of the `intern` entry.
     */
    fun extractInternBlob(raw: ByteArray): ByteArray? {
        val zipOffset = findZipOffset(raw) ?: return null
        return try {
            val zipStream = ZipInputStream(java.io.ByteArrayInputStream(raw, zipOffset, raw.size - zipOffset))
            var entry = zipStream.nextEntry
            while (entry != null) {
                if (entry.name == "intern") {
                    return zipStream.readBytes()
                }
                entry = zipStream.nextEntry
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** Scan [raw] for the first occurrence of the PK local-file-header magic. */
    private fun findZipOffset(raw: ByteArray): Int? {
        val magicB = ZIP_MAGIC[1]
        val magicK = ZIP_MAGIC[2]
        val magic03 = ZIP_MAGIC[3]
        for (i in 0 until raw.size - 4) {
            if (raw[i] == 0x50.toByte() && raw[i + 1] == magicB &&
                raw[i + 2] == magicK && raw[i + 3] == magic03
            ) {
                return i
            }
        }
        return null
    }

    /**
     * Legacy heuristic scan for annotated ME7 records; this is not a v2 format walk.
     * Extract both [KpMapHint] and
     * [KpMapDefinition] for each record.
     *
     * Returns (hints, definitions) where definitions is a subset of records
     * for which full binary layout parsing succeeded.
     */
    private fun parseInternBlob(blob: ByteArray): Pair<List<KpMapHint>, List<KpMapDefinition>> {
        val hints = mutableListOf<KpMapHint>()
        val definitions = mutableListOf<KpMapDefinition>()
        val seen = mutableSetOf<String>()
        var pos = 0

        while (pos <= blob.size - 8) {
            val recSize = readU32(blob, pos)
            if (recSize < 50 || recSize > 200_000 || pos + recSize > blob.size) {
                pos++
                continue
            }

            val recEnd = pos + recSize
            val recBytes = blob.sliceArray(pos until recEnd)

            // --- description string at offset 16 ---
            val desc = readCString(blob, pos + 16)

            // --- scan record region for name + optional address ---
            val regionStr = recBytes.drop(16)
                .joinToString("") { b ->
                    val i = b.toInt() and 0xFF
                    if (i in 32..126) i.toChar().toString() else if (i == 0) "\u0000" else "\u0001"
                }

            val nameMatches = NAME_WITH_ADDR_RE.findAll(regionStr).toList()
            if (nameMatches.isNotEmpty()) {
                for (nameMatch in nameMatches) {
                    val mapName = nameMatch.groupValues[1]
                    val addr = nameMatch.groupValues[2].toInt(16)
                    if (mapName !in seen) {
                        seen.add(mapName)
                        hints.add(KpMapHint(mapName, desc, addr))

                        // Attempt full record parsing
                        val nameEnd = findNameEnd(recBytes, nameMatch, regionStr)
                        if (nameEnd != null) {
                            val def = parseFullRecord(recBytes, mapName, desc, addr, nameEnd)
                            if (def != null) definitions.add(def)
                        }
                    }
                }
                pos = recEnd
                continue
            }

            // Look for plain uppercase name in the second string slot
            val nameStart = 16 + desc.length + 1 + 28
            if (nameStart + 2 < recEnd - pos) {
                val plainName = readCStringRaw(blob, pos + nameStart)
                if (plainName.length in 2..24 && PLAIN_NAME_RE.matches(plainName)) {
                    if (plainName !in seen) {
                        seen.add(plainName)
                        hints.add(KpMapHint(plainName, desc, -1))
                    }
                }
            }

            pos = recEnd
        }

        return Pair(hints.sortedBy { it.name }, definitions.sortedBy { it.name })
    }

    /**
     * Find the byte offset (within the record) where the name string ends (the
     * null terminator after the name + address annotation).
     */
    private fun findNameEnd(recBytes: ByteArray, nameMatch: MatchResult, regionStr: String): Int? {
        // The regionStr is offset by 16 from the record start.
        // The name match end in regionStr corresponds to some position in the raw bytes.
        // We need to find the null terminator after the ')' that closes the address annotation.
        val matchEndInRegion = nameMatch.range.last + 1
        // regionStr index = recBytes index - 16, so recBytes index = regionStr index + 16
        // But we need to find the actual null terminator after the full "(AR HEXADDR...)" string
        val searchStart = matchEndInRegion + 16

        // Scan forward past the rest of the address annotation to find the null terminator
        var i = searchStart
        while (i < recBytes.size) {
            val b = recBytes[i].toInt() and 0xFF
            if (b == 0) return i + 1 // return position after the null
            i++
        }
        return null
    }

    /**
     * Attempt full binary record parsing to extract dimensions, scaling, units,
     * and axis addresses.
     *
     * @param recBytes The full record bytes
     * @param name Map name
     * @param desc Description string
     * @param arAddr AR address from the name annotation
     * @param nameEnd Byte offset within recBytes where the name string's null terminator was found + 1
     * @return A [KpMapDefinition] if parsing succeeds, null otherwise
     */
    fun parseFullRecord(
        recBytes: ByteArray,
        name: String,
        desc: String,
        arAddr: Int,
        nameEnd: Int
    ): KpMapDefinition? {
        val ne = nameEnd
        if (ne + 69 > recBytes.size) return null

        // ── Dimensions at ne+61 ────────────────────────────────────────
        val cols = readU32(recBytes, ne + 61)
        val rows = readU32(recBytes, ne + 65)
        if (cols <= 0 || cols > 1000 || rows <= 0 || rows > 1000) return null

        // ── Z-axis units string at ne+89 ───────────────────────────────
        if (ne + 89 >= recBytes.size) return null
        val zUnits = readCString(recBytes, ne + 89)
        val zUnitsEnd = ne + 89 + zUnits.length + 1 // +1 for null terminator
        val ue = zUnitsEnd

        if (ue + 24 > recBytes.size) return null

        // ── Z-axis scale at ue+0 (float64_le) ─────────────────────────
        val zScale = readF64(recBytes, ue)
        if (zScale.isNaN() || zScale.isInfinite() || zScale == 0.0) return null

        // ── Z-axis address at ue+16 ───────────────────────────────────
        val zAddr = readU32(recBytes, ue + 16)
        if (zAddr <= 0) return null

        // ── Z-axis end address at ue+20 → derive bit width ────────────
        val zEndAddr = readU32(recBytes, ue + 20)
        val totalBits = if (zEndAddr > zAddr) (zEndAddr - zAddr) * 8 else 0
        val cellCount = cols * rows
        val sizeBits = if (cellCount > 0 && totalBits > 0) {
            val raw = totalBits / cellCount
            // Snap to nearest valid bit width
            when {
                raw <= 8 -> 8
                raw <= 16 -> 16
                else -> 32
            }
        } else 8 // default to 8-bit

        // ── X-axis (optional) ──────────────────────────────────────────
        var xUnits = ""
        var xScale = 1.0
        var xAddr = -1
        var yUnits = ""
        var yScale = 1.0
        var yAddr = -1

        if (cols > 1) {
            // X-axis units string at approximately ue+64
            val xUnitsOffset = findNextUnitString(recBytes, ue + 28, ue + 80)
            if (xUnitsOffset != null) {
                xUnits = readCString(recBytes, xUnitsOffset)
                val xue = xUnitsOffset + xUnits.length + 1

                if (xue + 24 <= recBytes.size) {
                    xScale = readF64(recBytes, xue)
                    if (xScale.isNaN() || xScale.isInfinite() || xScale == 0.0) xScale = 1.0
                    xAddr = readU32(recBytes, xue + 20)
                    if (xAddr <= 0) xAddr = -1

                    // ── Y-axis (optional) ──────────────────────────────
                    if (rows > 1) {
                        val yUnitsOffset = findNextUnitString(recBytes, xue + 28, xue + 100)
                        if (yUnitsOffset != null) {
                            yUnits = readCString(recBytes, yUnitsOffset)
                            val yue = yUnitsOffset + yUnits.length + 1

                            if (yue + 24 <= recBytes.size) {
                                yScale = readF64(recBytes, yue)
                                if (yScale.isNaN() || yScale.isInfinite() || yScale == 0.0) yScale = 1.0
                                yAddr = readU32(recBytes, yue + 20)
                                if (yAddr <= 0) yAddr = -1
                            }
                        }
                    }
                }
            }
        } else if (rows > 1) {
            // 1D column vector — look for Y-axis directly after z-axis fields
            val yUnitsOffset = findNextUnitString(recBytes, ue + 28, ue + 80)
            if (yUnitsOffset != null) {
                yUnits = readCString(recBytes, yUnitsOffset)
                val yue = yUnitsOffset + yUnits.length + 1
                if (yue + 24 <= recBytes.size) {
                    yScale = readF64(recBytes, yue)
                    if (yScale.isNaN() || yScale.isInfinite() || yScale == 0.0) yScale = 1.0
                    yAddr = readU32(recBytes, yue + 20)
                    if (yAddr <= 0) yAddr = -1
                }
            }
        }

        return KpMapDefinition(
            name = name,
            description = desc,
            arAddress = arAddr,
            columns = cols,
            rows = rows,
            sizeBits = sizeBits,
            scale = WinOlsScale.exact(name, zScale),
            units = zUnits,
            zAddress = zAddr,
            xAddress = xAddr,
            yAddress = yAddr,
            xScale = WinOlsScale.exact("", xScale),
            yScale = WinOlsScale.exact("", yScale),
            xUnits = xUnits,
            yUnits = yUnits,
            addressNote = true // only reached for names matched with their "(AR …)" note
        )
    }

    /**
     * Scan a region of the record for what looks like a unit string.
     * Unit strings are short (1-20 chars), null-terminated, containing printable ASCII
     * that includes at least one letter, %, or /.
     */
    private fun findNextUnitString(recBytes: ByteArray, from: Int, to: Int): Int? {
        val limit = minOf(to, recBytes.size - 1)
        var i = from
        while (i < limit) {
            val str = readCString(recBytes, i)
            if (str.length in 1..20 && str.any { it.isLetter() || it == '%' || it == '/' || it == '°' }) {
                return i
            }
            i++
        }
        return null
    }

    // ── Binary helpers ────────────────────────────────────────────────────

    fun readU32(blob: ByteArray, offset: Int): Int {
        if (offset + 3 >= blob.size) return 0
        return ((blob[offset + 3].toInt() and 0xFF) shl 24) or
                ((blob[offset + 2].toInt() and 0xFF) shl 16) or
                ((blob[offset + 1].toInt() and 0xFF) shl 8) or
                (blob[offset].toInt() and 0xFF)
    }

    fun readF64(blob: ByteArray, offset: Int): Double {
        if (offset + 7 >= blob.size) return Double.NaN
        val buf = ByteBuffer.wrap(blob, offset, 8).order(ByteOrder.LITTLE_ENDIAN)
        return buf.double
    }

    /** Read a null-terminated ASCII/Latin-1 string; returns "" on error. */
    fun readCString(blob: ByteArray, offset: Int): String {
        if (offset >= blob.size) return ""
        val end = blob.indexOf(0, offset).takeIf { it >= offset } ?: return ""
        return try {
            blob.decodeToString(offset, end, throwOnInvalidSequence = false)
                .filter { it.code in 32..126 }
        } catch (_: Exception) { "" }
    }

    /** Same as [readCString] but validates it looks like a map name. */
    private fun readCStringRaw(blob: ByteArray, offset: Int): String {
        if (offset >= blob.size) return ""
        val sb = StringBuilder()
        var i = offset
        while (i < blob.size && i < offset + 32) {
            val b = blob[i].toInt() and 0xFF
            if (b == 0) break
            if (b in 32..126) sb.append(b.toChar()) else break
            i++
        }
        return sb.toString()
    }

    private fun ByteArray.indexOf(value: Byte, startIndex: Int): Int {
        for (i in startIndex until size) if (this[i] == value) return i
        return -1
    }
}
