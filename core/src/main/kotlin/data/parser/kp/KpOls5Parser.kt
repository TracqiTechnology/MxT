package data.parser.kp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.math.abs

/**
 * Forward record reader for WinOLS 5 (`5xx` and `8xx`) `intern` streams.
 *
 * Field layout follows the public format notes in
 * https://github.com/nyetlabs/xdfkit/blob/master/docs/kp-format.md.
 * This reader is independent of xdfkit and converts every parsed map through
 * [KpV2Parser.buildEntry] so safety rules stay identical across all KP series.
 */
internal object KpOls5Parser {
    private val KP_CHARSET: Charset = Charset.forName("ISO-8859-15")
    private const val PRE_X_MAGIC = 0x0080_0000
    private const val MAX_MAP_DIM = 4096

    private fun is8xx(headerId: Int): Boolean = headerId / 100 == 8

    private fun markedExtraSize(headerId: Int): Int = when {
        is8xx(headerId) -> 0 // variable on 8xx; recovered via scan
        headerId / 10 == 50 -> 65 // 50x (e.g. 503)
        headerId / 100 == 5 -> 69 // other 5xx (e.g. 597)
        else -> error("Unsupported OLS5 header id: $headerId")
    }

    private class Reader(val bytes: ByteArray, val headerId: Int) {
        var position = 0

        fun take(count: Int): ByteArray {
            require(count >= 0 && count <= bytes.size - position) { "Truncated OLS5 KP record" }
            return bytes.copyOfRange(position, position + count).also { position += count }
        }

        fun u8(): Int = take(1)[0].toInt() and 0xFF

        fun flag(): Boolean = when (val v = u8()) {
            0 -> false
            1 -> true
            else -> error("Invalid OLS5 KP flag: $v")
        }

        fun i16(): Short = ByteBuffer.wrap(take(2)).order(ByteOrder.LITTLE_ENDIAN).short
        fun i32(): Int = ByteBuffer.wrap(take(4)).order(ByteOrder.LITTLE_ENDIAN).int
        fun f64(): Double = ByteBuffer.wrap(take(8)).order(ByteOrder.LITTLE_ENDIAN).double

        fun mirrorI32(): Boolean = when (val v = i32()) {
            0 -> false
            1 -> true
            else -> error("Invalid OLS5 backwards int32: $v")
        }

        /** Length-prefixed ISO-8859-15 string; negative lengths indicate empty on OLS5. */
        fun str(nulTerminated: Boolean): String {
            val count = i32()
            if (count <= 0) return ""
            require(count <= bytes.size - position && count <= 65536) { "Invalid OLS5 KP string length: $count" }
            val text = take(count).toString(KP_CHARSET)
            if (nulTerminated) {
                require(take(1)[0] == 0.toByte()) { "Unterminated OLS5 KP string" }
            }
            return text
        }

        /** Map.ID on OLS5: length 0 still carries a trailing NUL byte (unlike Comment). */
        fun strOls5Id(): String {
            val peekLen = if (position + 4 <= bytes.size) i32At(bytes, position) else -1
            val s = str(nulTerminated = true)
            if (peekLen == 0 && position < bytes.size && bytes[position] == 0.toByte()) {
                take(1)
            }
            return s
        }

        /** Map.Name on OLS5: positive length has NUL + 3 pad bytes; <= 0 has 4 pad bytes. */
        fun strOls5Name(): String {
            val count = i32()
            if (count <= 0) {
                take(4)
                return ""
            }
            require(count <= bytes.size - position && count <= 65536) { "Invalid OLS5 name length: $count" }
            val text = take(count).toString(KP_CHARSET)
            require(take(1)[0] == 0.toByte()) { "Unterminated OLS5 name" }
            take(3)
            return text
        }
    }

    fun entries(blob: ByteArray, headerId: Int): List<KpV2Parser.Entry> {
        val r = Reader(blob, headerId)
        require(!r.flag()) { "Unsupported OLS5 KP intern flag" }
        val count = r.i32()
        require(count in 0..100000) { "Invalid OLS5 map count: $count" }

        val entries = mutableListOf<KpV2Parser.Entry>()
        var expectedImageSize: Int? = null
        val commentPre = if (headerId == 859) 16 else 12
        val hasImageSizeExtra = headerId == 859
        val preXPeek = is8xx(headerId)
        val fixedMarkedExtra = markedExtraSize(headerId)

        for (i in 0 until count) {
            if (ols5PostMapsStubAt(r.bytes, r.position)) break
            val raw = readMap(r, commentPre, hasImageSizeExtra, preXPeek, fixedMarkedExtra)
            if (expectedImageSize == null) {
                expectedImageSize = raw.imageSize
            } else {
                require(raw.imageSize == expectedImageSize) {
                    "OLS5 KP map[$i] imageSize 0x${raw.imageSize.toString(16)} disagrees with 0x${expectedImageSize.toString(16)}"
                }
            }
            KpV2Parser.buildEntry(raw)?.let { entries += it }
        }
        return entries
    }

    private fun readMap(
        r: Reader,
        commentPre: Int,
        hasImageSizeExtra: Boolean,
        preXPeek: Boolean,
        fixedMarkedExtra: Int,
    ): KpV2Parser.RawMap {
        val marked = r.u8()
        r.i32() // LinkID
        r.str(nulTerminated = true) // Comment
        r.u8() // CommentFlag
        r.take(commentPre) // CommentPre
        if (marked != 0) {
            val extra = if (fixedMarkedExtra > 0) fixedMarkedExtra else ols5MarkedExtra8xx(r)
            r.take(extra)
            if (fixedMarkedExtra == 0) {
                skipOls5CommentAfterMarked8xx(r)
            }
        }
        val description = r.strOls5Name()
        r.take(8) // NameExtra[2]
        val organization = r.i32()
        r.i32() // RWin
        val type = r.i32()
        val width = r.i32()
        r.i32() // Radix
        r.i32() // FolderID
        val name = r.strOls5Id()
        r.take(16) // IDPad4[4]
        r.take(48) // Range (6 x float64)
        r.take(48) // RangePad (12 x int32)
        val reciprocal = r.flag()
        val signed = r.flag()
        r.flag() // Difference
        r.flag() // Percent
        val cols = r.i32()
        val rows = r.i32()
        require(width in 1..8) { "OLS5 map width out of range: $width" }
        require(cols in 0..MAX_MAP_DIM && rows in 0..MAX_MAP_DIM) { "OLS5 map dims out of range: ${cols}x${rows}" }
        r.take(8) // Cursor[2]
        val precision = r.i32()
        require(precision in -1..16) { "OLS5 map precision out of range: $precision" }
        val value = KpV2Parser.RawValue(
            description = r.str(nulTerminated = false),
            unit = r.str(nulTerminated = false),
            factor = r.f64(),
            offset = r.f64(),
        ).exact(name)
        require(value.factor.isFinite() && abs(value.factor) <= 1e9) { "OLS5 map factor out of range: ${value.factor}" }
        val address = r.i32()
        val end = r.i32()
        val imageSize = r.i32()
        require((cols > 0 && rows > 0) || end == address) { "Zero-dimension OLS5 KP stub has nonzero byte span" }
        r.take(8) // ImageSizePad[2]
        if (hasImageSizeExtra) r.i32() // ImageSizeExtra (859)
        r.take(20) // Addr2, Addr2Flags[2], Addr2ImageSize, Addr2Pad
        if (preXPeek && r.position + 4 <= r.bytes.size && i32At(r.bytes, r.position) == PRE_X_MAGIC) {
            r.i32() // PreX
        }
        val x = readAxis(r, last = false)
        val y = readAxis(r, last = true)
        r.i32() // Original
        r.i16() // YPad
        val storedCols = r.i32()
        val storedRows = r.i32()
        r.take(63) // ViewMode through ViewOffset
        val t0 = r.u8()
        val t1 = r.u8()
        require(t0 == 1 && t1 == 1) { "Unexpected OLS5 map term2: $t0, $t1" }

        return KpV2Parser.RawMap(
            name = name,
            description = description,
            organization = organization,
            type = type,
            width = width,
            reciprocal = reciprocal,
            signed = signed,
            cols = cols,
            rows = rows,
            value = value,
            address = address,
            end = end,
            imageSize = imageSize,
            x = x,
            y = y,
            storedCols = storedCols,
            storedRows = storedRows,
        )
    }

    private fun readAxis(r: Reader, last: Boolean): KpV2Parser.RawAxis {
        val desc = r.str(nulTerminated = false)
        r.take(12) // ValueMid[3]
        val unit = r.str(nulTerminated = false)
        val factor = r.f64()
        val offset = r.f64()
        val value = KpV2Parser.RawValue(desc, unit, factor, offset).exact()
        val source = r.i32()
        val address = r.i32()
        val type = r.i32()
        val width = r.i32()
        r.i32() // Radix
        val mirrored = r.mirrorI32()
        r.take(9) // BackwardsPad
        val reciprocal = r.flag()
        r.i32() // Precision
        if (is8xx(r.headerId)) {
            val (signed, values) = read8xxAxisTail(r, last)
            return KpV2Parser.RawAxis(value, source, address, type, width, mirrored, reciprocal, signed, values)
        }
        val signed = r.flag()
        val valuesLen = r.i32()
        require(valuesLen in 0..400000 && valuesLen % 4 == 0) { "Invalid OLS5 axis values length: $valuesLen" }
        val values = r.take(valuesLen)
        r.take(8) // DataHeader, SignatureByte
        r.str(nulTerminated = false) // axis ID
        r.take(8) // IDPad[2]
        return KpV2Parser.RawAxis(value, source, address, type, width, mirrored, reciprocal, signed, values)
    }

    private fun read8xxAxisTail(r: Reader, last: Boolean): Pair<Boolean, ByteArray> {
        val start = r.position
        val structured = try8xxAxisTailStructured(r)
        if (structured != null) {
            if (r.headerId != 859 || ols5AxisTailAfterOK(r.bytes, r.position + 20, last)) {
                r.take(20) // TailPad
                return structured
            }
        }
        r.position = start
        val window = 128
        var tailAt = find8xxAxisTailPad(r.bytes, r.position + 25, window)
        if (tailAt < 0) tailAt = find8xxAxisTailPad(r.bytes, r.position + 1, window)
        if (tailAt >= 0 && tailAt - r.position < 20) tailAt = -1
        if (r.headerId == 859 && (tailAt < 0 || !ols5AxisTailAfterOK(r.bytes, tailAt + 20, last))) {
            tailAt = find8xxAxisTailPadAfter(r.bytes, r.position + 8, 2048, last)
        }
        require(tailAt >= 0) { "8xx axis TailPad not found at 0x${r.position.toString(16)}" }
        val signed = r.u8() != 0
        if (r.position < tailAt) r.take(tailAt - r.position)
        r.take(20) // TailPad
        return signed to ByteArray(0)
    }

    private fun try8xxAxisTailStructured(r: Reader): Pair<Boolean, ByteArray>? {
        val pos0 = r.position
        if (pos0 + 5 > r.bytes.size) return null
        val signed = r.u8() != 0
        val n = i32At(r.bytes, r.position)
        if (n < 0 || n > (1 shl 20) || n % 4 != 0 || r.position + 4 + n + 20 + 20 > r.bytes.size) {
            r.position = pos0
            return null
        }
        r.i32() // values length
        val values = r.take(n)
        r.take(20) // DataHeader(4) + SignatureByte(4) + IDCode[3](12)
        if (!is8xxAxisTailPad(r.bytes, r.position)) {
            r.position = pos0
            return null
        }
        return signed to values
    }

    // ── 8xx / 859 scan helpers ──────────────────────────────────────────

    private fun i32At(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or
            ((b[i + 1].toInt() and 0xFF) shl 8) or
            ((b[i + 2].toInt() and 0xFF) shl 16) or
            ((b[i + 3].toInt() and 0xFF) shl 24)

    private fun zerosAt(b: ByteArray, i: Int, n: Int): Boolean {
        for (k in 0 until n) if (b[i + k] != 0.toByte()) return false
        return true
    }

    private fun ols5PostMapsStubAt(b: ByteArray, i: Int): Boolean {
        val left = b.size - i
        if (left <= 0 || left > 96 || i + 5 > b.size) return false
        val marked = b[i].toInt() and 0xFF
        return marked <= 1 && i32At(b, i + 1) == -1
    }

    private fun is8xxAxisTailPad(b: ByteArray, i: Int): Boolean =
        i >= 0 && i + 20 <= b.size &&
            i32At(b, i) == 0 && i32At(b, i + 4) == 0 &&
            i32At(b, i + 8) == -1 && i32At(b, i + 12) == 0 && i32At(b, i + 16) == 0

    private fun find8xxAxisTailPad(b: ByteArray, from: Int, window: Int): Int {
        val end = minOf(from + window, b.size - 20)
        for (i in from..end) if (is8xxAxisTailPad(b, i)) return i
        return -1
    }

    private fun ols5AfterYAt(b: ByteArray, i: Int): Boolean {
        val viewFields = 77 // Original through ViewOffset
        if (i < 0 || i + viewFields + 2 > b.size) return false
        val orig = i32At(b, i)
        if (orig != 0 && orig != 1) return false
        val sc = i32At(b, i + 6)
        val sr = i32At(b, i + 10)
        if (sc !in 0..MAX_MAP_DIM || sr !in 0..MAX_MAP_DIM) return false
        val t = i + viewFields
        return b[t] == 1.toByte() && b[t + 1] == 1.toByte()
    }

    private fun find8xxAxisTailPadAfter(b: ByteArray, from: Int, window: Int, last: Boolean): Int {
        val end = minOf(from + window, b.size - 20)
        if (last) {
            for (i in from..end) if (is8xxAxisTailPad(b, i) && ols5AfterYAt(b, i + 20)) return i
            return -1
        }
        val minY = 80
        for (i in from..end) {
            if (!is8xxAxisTailPad(b, i)) continue
            val y = find8xxAxisTailPadAfter(b, i + 20, end - (i + 20), last = true)
            if (y >= 0 && y - (i + 20) >= minY) return i
        }
        return -1
    }

    private fun ols5AxisTailAfterOK(b: ByteArray, after: Int, last: Boolean): Boolean =
        if (last) ols5AfterYAt(b, after) else find8xxAxisTailPadAfter(b, after, 800, last = true) >= 0

    private fun ols5MarkedExtra8xx(r: Reader): Int {
        val b = r.bytes
        val pos = r.position
        val prefer = 73
        if (ols5NonEmptyNameAt(b, pos + prefer)) return prefer
        if (ols5CommentThenNameAt(b, pos + prefer)) return prefer
        if (ols5EmptyNameAt(b, pos + prefer)) {
            if (r.headerId != 859) return prefer
            if (ols5EmptyNameMapHeadAt(b, pos + prefer) &&
                ols5MarkedExtraTrailerOrg(b, pos, prefer + 1, 900) >= 0
            ) {
                return prefer
            }
        }
        val maxComment = if (r.headerId == 859) 1024 else 256
        val maxTrailer = if (r.headerId == 859) {
            (b.size - pos - 64).coerceIn(8, 256 * 1024)
        } else 256
        for (n in 8..maxComment) {
            if (ols5CommentThenNameAt(b, pos + n)) return n
        }
        if (r.headerId == 859) {
            val found = ols5MarkedExtraTrailerOrg(b, pos, 8, maxTrailer)
            if (found >= 0) return found
        } else {
            for (n in 8..maxTrailer) {
                if (ols5NonEmptyNameAt(b, pos + n)) return n
            }
        }
        error("8xx marked block: name not found at 0x${pos.toString(16)}")
    }

    private fun ols5MarkedExtraTrailerOrg(b: ByteArray, pos: Int, from: Int, max: Int): Int {
        val hi = minOf(max, b.size - pos - 64)
        if (hi < from) return -1
        for (n in from..hi) {
            if (ols5MarkedTrailerNameAt(b, pos + n) && ols5NameMapHeadAt(b, pos + n)) return n
        }
        return -1
    }

    private fun ols5MarkedTrailerAt(b: ByteArray, i: Int): Boolean {
        for (zeros in 16..24) {
            if (i < zeros + 4) continue
            if (i32At(b, i - zeros - 4) == -1 && zerosAt(b, i - zeros, zeros)) return true
        }
        return false
    }

    private fun ols5MarkedTrailerNameAt(b: ByteArray, i: Int): Boolean =
        ols5NonEmptyNameAt(b, i) && ols5MarkedTrailerAt(b, i)

    private fun ols5NonEmptyNameAt(b: ByteArray, i: Int): Boolean =
        i >= 0 && i + 8 <= b.size && i32At(b, i) > 0 && ols5NameAt(b, i)

    private fun ols5EmptyNameAt(b: ByteArray, i: Int): Boolean =
        i >= 0 && i + 8 <= b.size && i32At(b, i) == 0 && zerosAt(b, i + 4, 4)

    private fun ols5NameMapHeadAt(b: ByteArray, i: Int): Boolean {
        if (!ols5NameAt(b, i)) return false
        val nl = i32At(b, i)
        val p = if (nl > 0) i + 4 + nl + 1 + 3 else i + 8
        if (p + 28 > b.size) return false
        val typ = i32At(b, p + 8)
        val rwin = i32At(b, p + 12)
        val dorg = i32At(b, p + 16)
        val width = i32At(b, p + 20)
        val radix = i32At(b, p + 24)
        return typ in 2..5 && rwin in 0..3 && dorg in 1..7 && width in 1..8 && radix in setOf(2, 10, 16)
    }

    private fun ols5EmptyNameMapHeadAt(b: ByteArray, i: Int): Boolean =
        ols5EmptyNameAt(b, i) && ols5NameMapHeadAt(b, i)

    private fun ols5CommentThenNameAt(b: ByteArray, i: Int): Boolean {
        if (i < 0 || i + 8 > b.size) return false
        val nl = i32At(b, i)
        if (nl !in 40..2000 || i + 4 + nl > b.size) return false
        val first = b[i + 4].toInt() and 0xFF
        if (first !in 'A'.code..'Z'.code && first !in 'a'.code..'z'.code) return false
        for (k in 0 until nl) {
            val ch = b[i + 4 + k].toInt() and 0xFF
            if (ch < 0x20 && ch != 0x09 && ch != 0x0A && ch != 0x0D) return false
        }
        return ols5NameAfterPad(b, i + 4 + nl) >= 0
    }

    private fun ols5NameAfterPad(b: ByteArray, i: Int): Int {
        for (pad in 0..16) {
            if (i + pad + 8 > b.size) break
            if (!zerosAt(b, i, pad)) continue
            if (i32At(b, i + pad) > 0 && ols5NameAt(b, i + pad)) return pad
        }
        return -1
    }

    private fun skipOls5CommentAfterMarked8xx(r: Reader) {
        if (r.position + 4 > r.bytes.size) return
        val nl = i32At(r.bytes, r.position)
        if (nl !in 40..2000 || r.position + 4 + nl > r.bytes.size) return
        val pad = ols5NameAfterPad(r.bytes, r.position + 4 + nl)
        if (pad < 0) return
        r.str(nulTerminated = false)
        if (pad > 0) r.take(pad)
    }

    private fun ols5NameAt(b: ByteArray, i: Int): Boolean {
        if (i < 0 || i + 8 > b.size) return false
        val nl = i32At(b, i)
        if (nl <= 0) return true
        if (nl > 512 || i + 4 + nl + 1 + 3 > b.size) return false
        if (b[i + 4 + nl] != 0.toByte()) return false
        if (!zerosAt(b, i + 4 + nl + 1, 3)) return false
        for (k in 0 until nl) {
            val ch = b[i + 4 + k].toInt() and 0xFF
            if (ch < 0x20 && ch != 0x09) return false
        }
        return true
    }
}
