package data.parser.kp

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Derives single-record legacy-only `.kp` temporary fixtures from the public 2019 551M KP
 * (`example/me7/kp/8D0907551M-20190711.kp`).
 *
 * [KpHintParser]'s legacy scan uses the unanchored `NAME_WITH_ADDR_RE` (`([A-Z][A-Z0-9_]{1,24}) \(AR ([0-9A-F]{4,6})`),
 * whereas `withCountedArLayouts` matches counted v2 record names with the anchored `^([A-Z][A-Z0-9_]{1,24}) \(AR ...`.
 * Replacing one record's name in the unzipped `intern` stream with a same-byte-length leading-space variant (with a
 * 4-hex-digit AR number) keeps the entire counted v2 stream valid while making **only that one map** fall back to the
 * legacy heuristic scan (`addressNote = true` / `kpAddressNote = true`).
 */
object LegacyKpFixtures {

    private val DEFAULT_KP = File("example/me7/kp/8D0907551M-20190711.kp")
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    /** Knows DS1 from one unrelated switch table, with too few switches for a binary verdict. */
    fun withDs1Marker(sourceKp: File = DEFAULT_KP): File =
        patchedKp("ds1-marker", sourceKp) { intern ->
            val old = "KFVPDKSE (AR 1577C)"
            intern.replaceSingleAscii(old, "MAP GASOLINE 0 AXIS")
        }

    /** Only `KFZWMS` falls back to legacy heuristic parsing (`12x16` 8-bit on `x = 0x100ff, y = 0x100c2`). */
    fun legacyKfzwms(sourceKp: File = DEFAULT_KP): File =
        patchedKp("legacy-kfzwms", sourceKp) { intern ->
            intern.replaceSingleAscii("KFZWMS (AR 12147)", " KFZWMS (AR 1214)")
        }

    /** Only `KFMIOP` falls back to legacy heuristic parsing (`addressNote = true`); `KFMIRL`, `KFZWOP`, etc. stay counted-read. */
    fun legacyKfmiopOnly(sourceKp: File = DEFAULT_KP): File =
        patchedKp("legacy-kfmiop", sourceKp) { intern ->
            intern.replaceSingleAscii("KFMIOP (AR 167FE)", " KFMIOP (AR 167F)")
        }

    /** Only `KFMIRL` falls back to legacy heuristic parsing (`addressNote = true`); `KFMIOP` stays counted-read. */
    fun legacyKfmirlOnly(sourceKp: File = DEFAULT_KP): File =
        patchedKp("legacy-kfmirl", sourceKp) { intern ->
            intern.replaceSingleAscii("KFMIRL (AR 14A1C)", " KFMIRL (AR 14A1)")
        }

    /** Only `KFVPDKSD` falls back to legacy heuristic parsing (`x = 0x100, y = 0x2000000` — unusable axes). */
    fun legacyKfvpdksdOnly(sourceKp: File = DEFAULT_KP): File =
        patchedKp("legacy-kfvpdksd", sourceKp) { intern ->
            intern.replaceSingleAscii("KFVPDKSD (AR 1565C, RS4 15704)", " KFVPDKSD (AR 1565, RS4 15704)")
        }

    /**
     * Only `KFVPDKSE` falls back to legacy heuristic parsing, with its secondary-address padding word (`ue+36..39`,
     * inside `KpV2Parser`'s `r.take(28)` metadata skip, which held `0x55` `'U'`) zeroed and its 1-char x-axis unit
     * changed from `"-"` to `"%"` so legacy `parseFullRecord` reads its actual `12x12` 16-bit axes (`x = 0x12b42`,
     * `y = 0x12ac8`) and `SharedAxisBatch.build` reaches `refuseUnreliableKpResample` naming `'KFVPDKSE'`.
     */
    fun legacyKfvpdksdSharer(sourceKp: File = DEFAULT_KP): File =
        patchedKp("legacy-kfvpdksd-sharer", sourceKp) { intern ->
            val nameIdx = intern.replaceSingleAscii("KFVPDKSE (AR 1577C)", " KFVPDKSE (AR 1577)")
            val ne = nameIdx + " KFVPDKSE (AR 1577)".length + 1
            val ue = intern.indexOfZero(ne + 89) + 1
            // Verify expected padding word 0x0001558a at ue+36..39 and 1-char unit "-" at ue+64 before patching.
            assertEquals(0x1558A, intern.readLeInt(ue + 36), "KFVPDKSE secondary address padding at ue+36")
            assertEquals('-'.code.toByte(), intern[ue + 64], "KFVPDKSE x-unit at ue+64")
            intern.writeLeInt(ue + 36, 0)
            intern[ue + 64] = '%'.code.toByte()
        }

    /**
     * Only `KFLDIMX` (`8x16` 16-bit with valid ascending 16-bit legacy axes) falls back to legacy heuristic parsing,
     * with its 16-point 16-bit `yAddr` (`0x12ae2`) pointed at [targetYAddr] (e.g. `0x12b04` for KFMIOP/KFZWOP's RPM
     * axis or `0x14bb6` for KFMIRL's RPM axis) so `SharedAxisBatch.build` passes `sameGeometry` and reaches
     * `refuseUnreliableKpResample` naming `'KFLDIMX'`.
     */
    fun legacy16BitRpmSharer(targetYAddr: Int, sourceKp: File = DEFAULT_KP): File =
        patchedKp("legacy-rpm-sharer-${targetYAddr.toString(16)}", sourceKp) { intern ->
            val nameIdx = intern.replaceSingleAscii("KFLDIMX (AR 27970)", " KFLDIMX (AR 2797)")
            val ne = nameIdx + " KFLDIMX (AR 2797)".length + 1
            val ue = intern.indexOfZero(ne + 89) + 1
            val oldYBytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0x12AE2).array()
            val yOffset = intern.findSingleInRange(oldYBytes, ue, ue + 250)
            intern.writeLeInt(yOffset, targetYAddr)
        }

    private fun patchedKp(tag: String, sourceKp: File, mutate: (ByteArray) -> Unit): File {
        assertTrue(sourceKp.isFile, "KP fixture missing: ${sourceKp.path}")
        val raw = sourceKp.readBytes()
        val zipOffset = raw.findFirst(ZIP_MAGIC)
        assertTrue(zipOffset > 0, "No embedded ZIP header found in ${sourceKp.path}")
        val intern = assertNotNull(KpHintParser.extractInternBlob(raw), "Failed to extract intern stream from ${sourceKp.path}")
        val patchedIntern = intern.copyOf()
        mutate(patchedIntern)
        assertEquals(intern.size, patchedIntern.size, "Patched intern stream must preserve exact byte length")

        val out = ByteArrayOutputStream()
        out.write(raw, 0, zipOffset)
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("intern"))
            zip.write(patchedIntern)
            zip.closeEntry()
        }
        val file = Files.createTempFile("mxt-$tag-", ".kp").toFile()
        file.deleteOnExit()
        file.writeBytes(out.toByteArray())
        return file
    }

    private fun ByteArray.replaceSingleAscii(target: String, replacement: String): Int {
        val targetBytes = target.toByteArray(Charsets.ISO_8859_1)
        val replacementBytes = replacement.toByteArray(Charsets.ISO_8859_1)
        assertEquals(targetBytes.size, replacementBytes.size, "Replacement '$replacement' must match byte length of '$target'")
        val idx = findSingleInRange(targetBytes, 0, size)
        System.arraycopy(replacementBytes, 0, this, idx, replacementBytes.size)
        return idx
    }

    private fun ByteArray.findSingleInRange(needle: ByteArray, from: Int, to: Int): Int {
        val end = minOf(to, size) - needle.size
        var found = -1
        for (i in from..end) {
            var match = true
            for (j in needle.indices) {
                if (this[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                assertTrue(found < 0, "Expected single occurrence of ${needle.decodeToString()} in $from..$to, found at $found and $i")
                found = i
            }
        }
        assertTrue(found >= 0, "Byte sequence '${needle.decodeToString()}' not found in $from..$to")
        return found
    }

    private fun ByteArray.findFirst(needle: ByteArray): Int {
        for (i in 0..size - needle.size) {
            if (needle.indices.all { j -> this[i + j] == needle[j] }) return i
        }
        return -1
    }

    private fun ByteArray.indexOfZero(from: Int): Int {
        for (i in from until size) {
            if (this[i] == 0.toByte()) return i
        }
        error("Null terminator not found starting at $from")
    }

    private fun ByteArray.readLeInt(at: Int): Int =
        ByteBuffer.wrap(this, at, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private fun ByteArray.writeLeInt(at: Int, value: Int) {
        ByteBuffer.wrap(this, at, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(value)
    }
}
