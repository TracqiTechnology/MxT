package data.parser.kp

import data.parser.bin.BinParser
import data.writer.BinWriter
import domain.math.map.Map3d
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

/**
 * Verifies container-series routing and record layouts across all WinOLS KP series
 * (`1xx` V1 inline, `245`-class V2 hybrid, arbitrary `2xx`/`3xx` V2, `5xx` OLS5,
 * `8xx`/`859` OLS5), free-editable axis decoding (`DataSource = 4`), and framing-skew
 * guards (`Term2` prefix, cross-map `ImageSize` agreement, precision/factor limits).
 */
class KpContainerParserTest {
    private val latin9: Charset = Charset.forName("ISO-8859-15")

    private class Wire {
        val out = ByteArrayOutputStream()
        fun bytes(n: Int) { out.write(ByteArray(n)) }
        fun raw(b: ByteArray) { out.write(b) }
        fun u8(v: Int) { out.write(v and 0xFF) }
        fun flag(v: Boolean = false) { u8(if (v) 1 else 0) }
        fun i16(v: Int) { out.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()) }
        fun i32(v: Int) { out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()) }
        fun f64(v: Double) { out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(v).array()) }
        fun str(s: String, nul: Boolean = true) {
            val b = s.toByteArray(Charset.forName("ISO-8859-15"))
            i32(b.size)
            if (b.isNotEmpty()) {
                raw(b)
                if (nul) u8(0)
            }
        }
        fun strOls5Id(s: String) {
            str(s, nul = true)
            if (s.isEmpty()) u8(0) // OLS5 empty Map.ID still carries a trailing NUL
        }
        fun strOls5Name(s: String) {
            val b = s.toByteArray(Charset.forName("ISO-8859-15"))
            i32(b.size)
            if (b.isEmpty()) {
                bytes(4)
            } else {
                raw(b); u8(0); bytes(3)
            }
        }
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private fun zipIntern(intern: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("intern"))
            zos.write(intern)
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun wrapZipContainer(headerId: Int, headerLen: Int, intern: ByteArray): ByteArray {
        val zip = zipIntern(intern)
        return Wire().apply {
            str("WinOLS File", nul = true)
            i32(headerId)
            i32(headerLen)
            bytes(if (headerLen == 0) 0x5c - 24 else 0x60 - 24)
            raw(zip)
        }.toByteArray()
    }

    private fun writeV1Axis(w: Wire, source: Int, address: Int, type: Int, width: Int, factor: Double, offset: Double,
                            unit: String, signed: Boolean, hybrid: Boolean, values: ByteArray = ByteArray(0)) {
        w.str(""); w.str(unit); w.f64(factor); w.f64(offset)
        w.i32(source); w.i32(address); w.i32(type); w.i32(width); w.i32(10)
        if (hybrid) {
            w.i32(0) // mirrorI32 Backwards
            w.bytes(1) // 1-byte BackwardsPad
            w.flag(false) // Reciprocal
        } else {
            w.flag(false) // Backwards
            w.flag(false) // Reciprocal
        }
        w.i32(2) // Precision
        w.flag(signed)
        w.i32(values.size)
        w.raw(values)
        w.i32(0); w.i32(-1) // DataHeader, SignatureByte
    }

    private fun writeV1OrHybridMap(w: Wire, name: String, desc: String, addr: Int, cols: Int, rows: Int,
                                   xAddr: Int, yAddr: Int, hybrid: Boolean, imageSize: Int = 0x10000) {
        w.flag(false) // Marked
        w.str(desc)
        w.i32(if (rows > 1) 4 else if (cols > 1) 3 else 2) // Type
        w.i32(0) // RWin
        w.i32(3); w.i32(2); w.i32(10); w.i32(0) // 16-bit LE, width 2
        w.str(name)
        w.bytes((if (hybrid) 9 else 5) + 48)
        w.flag(false); w.flag(false); w.flag(false); w.flag(false) // Reciprocal, Signed, Diff, Pct
        w.i32(cols); w.i32(rows)
        w.bytes(8); w.i32(2) // Cursor[2], Precision
        w.str(""); w.str("%"); w.f64(0.5); w.f64(0.0)
        w.i32(addr); w.i32(addr + cols * rows * 2); w.i32(imageSize)
        w.bytes(20) // Addr2..Addr2Pad (no ImageSizePad on V1/hybrid)
        writeV1Axis(w, if (cols > 1) 1 else 0, xAddr, 3, 2, 0.25, 0.0, "RPM", false, hybrid)
        writeV1Axis(w, if (rows > 1) 1 else 0, yAddr, 1, 1, 0.75, 0.0, "%", false, hybrid)
        w.bytes(6) // Original + YPad
        w.i32(cols); w.i32(rows)
        w.bytes(63)
        w.u8(1); w.u8(1); w.u8(0) // Term2
    }

    private fun parseContainer(bytes: ByteArray): Pair<List<KpMapHint>, List<KpMapDefinition>> {
        val file = kotlin.io.path.createTempFile("kp-container-test", ".kp").toFile()
        return try {
            file.writeBytes(bytes)
            KpHintParser.parseFileFull(file)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `V1 1xx container parses inline maps without ZIP and reads BIN bytes`() {
        val kpBytes = Wire().apply {
            str("WinOLS File", nul = true)
            i32(116) // headerId = 116 (1xx)
            i32(0)   // headerLen = 0 on V1
            bytes(0x5c - 24)
            str("test.kp"); str("OLS 5.0 (Windows)")
            bytes(30); i32(-1)
            bytes(163); i32(-1)
            bytes(29 + 144); i32(-1)
            bytes(4)
            i32(0) // EndOffset
            bytes(12) // EndTag
            str("ME7 V1"); bytes(16)
            str("v1"); bytes(16)
            i32(1) // Build
            i32(1) // 1 inline map
            writeV1OrHybridMap(this, "KFV1", "Zündwinkel V1 €", addr = 0x200, cols = 3, rows = 2,
                xAddr = 0x100, yAddr = 0x120, hybrid = false)
            bytes(16) // MapsTag + trailing
        }.toByteArray()

        val (hints, defs) = parseContainer(kpBytes)
        assertEquals(listOf("KFV1"), hints.map { it.name })
        val def = defs.single()
        assertEquals("Zündwinkel V1 €", def.description)
        assertEquals(0x200, def.zAddress)
        assertEquals(0x100, def.xAddress)
        assertEquals(0x120, def.yAddress)
        val td = KpDefinitionAdapter.toTableDefinition(def)
        assertEquals(3, td.xAxis!!.columnCount)
        assertEquals(2, td.yAxis!!.columnCount)
        assertEquals(8, td.yAxis!!.sizeBits)
        assertEquals(16, td.zAxis.sizeBits)
        assertTrue(td.zAxis.lsbFirst)
    }

    @Test
    fun `V2 hybrid 245-class container parses intern stream with IDState and mirror-int32 Backwards`() {
        val intern = Wire().apply {
            flag(false) // InternFlag
            i32(1)
            writeV1OrHybridMap(this, "HYB_MAP", "Hybrid 245 map", addr = 0x300, cols = 4, rows = 1,
                xAddr = 0x140, yAddr = 0, hybrid = true)
        }.toByteArray()
        val container = wrapZipContainer(headerId = 245, headerLen = 0, intern = intern)

        val (hints, defs) = parseContainer(container)
        assertEquals(listOf("HYB_MAP"), hints.map { it.name })
        val def = defs.single()
        assertEquals(0x300, def.zAddress)
        assertEquals(0x140, def.xAddress)
        assertEquals(4, def.columns)
        assertEquals(1, def.rows)
    }

    @Test
    fun `arbitrary 2xx and 3xx V2 header IDs route by hundred series instead of hardcoded 292 and 329`() {
        val intern = Wire().apply {
            flag(false); i32(1)
            flag(false); i32(-1); str(""); flag(false); str("Series routed map")
            i32(2); i32(0); i32(3); i32(2); i32(10); i32(0); str("KRKTE")
            bytes(9 + 48); flag(false); flag(false); flag(false); flag(false)
            i32(1); i32(1); bytes(8); i32(4)
            str(""); wValue(this, "ms/%", 0.000111, 0.0)
            i32(0x120); i32(0x122); i32(0x10000); bytes(28)
            writeV2Axis(this, source = 0, values = ByteArray(0))
            writeV2Axis(this, source = 0, values = ByteArray(0))
            bytes(6); i32(1); i32(1); bytes(63); u8(1); u8(1); u8(1)
        }.toByteArray()

        for (headerId in listOf(299, 350)) {
            val container = wrapZipContainer(headerId = headerId, headerLen = 4096, intern = intern)
            val (_, defs) = parseContainer(container)
            assertEquals(listOf("KRKTE"), defs.map { it.name }, "headerId $headerId must route to KpV2Parser")
            assertEquals(0x120, defs.single().zAddress)
        }
    }

    private fun wValue(w: Wire, unit: String, factor: Double, offset: Double) {
        w.str(unit); w.f64(factor); w.f64(offset)
    }

    private fun writeV2Axis(w: Wire, source: Int, values: ByteArray, type: Int = 3, width: Int = 2,
                            addr: Int = 64, factor: Double = 0.5, offset: Double = -10.0, signed: Boolean = false) {
        w.str(""); w.str("%"); w.f64(factor); w.f64(offset)
        w.i32(source); w.i32(addr); w.i32(type); w.i32(width); w.i32(10)
        w.u8(0); w.u8(0); w.bytes(2) // 4-byte flag word
        w.bytes(9); w.flag(false); w.i32(2); w.flag(signed)
        w.i32(values.size); w.raw(values)
        w.i32(0); w.i32(-1)
    }

    private fun writeOls5Axis(w: Wire, headerId: Int, source: Int, addr: Int, type: Int, width: Int,
                              factor: Double, offset: Double, unit: String, signed: Boolean,
                              extraEnumBytes: ByteArray = ByteArray(0)) {
        w.str("", nul = false) // desc
        w.bytes(12) // ValueMid[3]
        w.str(unit, nul = false)
        w.f64(factor); w.f64(offset)
        w.i32(source); w.i32(addr); w.i32(type); w.i32(width); w.i32(10)
        w.i32(0) // mirrorI32 Backwards
        w.bytes(9) // BackwardsPad
        w.flag(false) // Reciprocal
        w.i32(2) // Precision
        if (headerId / 100 == 8) {
            w.flag(signed)
            if (extraEnumBytes.isNotEmpty()) {
                w.raw(extraEnumBytes)
            } else {
                w.i32(0) // Values len = 0
                w.i32(0); w.i32(-1) // DataHeader, SignatureByte
                w.i32(-1); w.i32(0); w.i32(0) // IDCode[3]
            }
            // 20-byte TailPad: 0, 0, -1, 0, 0
            w.i32(0); w.i32(0); w.i32(-1); w.i32(0); w.i32(0)
        } else {
            w.flag(signed)
            w.i32(0) // Values len = 0
            w.i32(0); w.i32(-1) // DataHeader, SignatureByte
            w.i32(-1) // negative empty string on 5xx
            w.bytes(8) // IDPad[2]
        }
    }

    private fun writeOls5Map(w: Wire, headerId: Int, name: String, desc: String, addr: Int, cols: Int, rows: Int,
                             xAddr: Int, marked: Boolean, markedExtraBytes: ByteArray? = null,
                             longCommentAfterMarked: String? = null, preXMagic: Boolean = false,
                             xEnumBlob: ByteArray = ByteArray(0)) {
        w.flag(marked)
        w.i32(-1) // LinkID
        if (headerId / 100 == 5) w.i32(-3) else w.str("") // negative empty length on 5xx
        w.u8(0) // CommentFlag
        w.bytes(if (headerId == 859) 16 else 12) // CommentPre
        if (marked) {
            val extra = markedExtraBytes ?: ByteArray(if (headerId / 10 == 50) 65 else if (headerId / 100 == 5) 69 else 73)
            w.raw(extra)
            if (longCommentAfterMarked != null) {
                w.str(longCommentAfterMarked, nul = false)
                w.bytes(8) // zero pad before Name
            }
        }
        w.strOls5Name(desc)
        w.bytes(8) // NameExtra[2]
        w.i32(if (cols > 1) 3 else 2) // Type
        w.i32(0) // RWin
        w.i32(3); w.i32(2); w.i32(10); w.i32(0) // 16-bit LE, width 2
        w.strOls5Id(name)
        w.bytes(16 + 48 + 48) // IDPad4 + Range(6*f64) + RangePad(12*i32)
        w.flag(false); w.flag(false); w.flag(false); w.flag(false)
        w.i32(cols); w.i32(rows)
        w.bytes(8); w.i32(2) // Cursor, Precision
        w.str("", nul = false); w.str("mg", nul = false); w.f64(0.1); w.f64(0.0)
        w.i32(addr); w.i32(addr + cols * rows * 2); w.i32(0x100000)
        w.bytes(8) // ImageSizePad
        if (headerId == 859) w.i32(0) // ImageSizeExtra
        w.bytes(20) // Addr2..Addr2Pad
        if (preXMagic) w.i32(0x0080_0000)
        writeOls5Axis(w, headerId, if (cols > 1) 1 else 0, xAddr, 3, 2, 0.25, 0.0, "RPM", false, xEnumBlob)
        writeOls5Axis(w, headerId, 0, 0, 1, 1, 1.0, 0.0, "", false)
        w.i32(0); w.i16(0) // Original, YPad
        w.i32(cols); w.i32(rows)
        w.bytes(63)
        w.u8(1); w.u8(1) // 2-byte OLS5 Term2
    }

    @Test
    fun `WinOLS 5 503 and 597 containers parse marked maps, negative empty strings, and post-maps stub`() {
        for (headerId in listOf(503, 597)) {
            val stubLen = if (headerId == 503) 65 else 69
            val intern = Wire().apply {
                flag(false); i32(2) // declares 2, second slot is an empty-ID record followed by post-maps stub
                writeOls5Map(this, headerId, name = "KRKATE", desc = "Fuel constant", addr = 0x51A7A,
                    cols = 1, rows = 1, xAddr = 0, marked = true)
                writeOls5Map(this, headerId, name = "", desc = "", addr = 0x51A7C,
                    cols = 1, rows = 1, xAddr = 0, marked = false)
                // Post-maps stub
                u8(1); i32(-1); bytes(stubLen - 5)
            }.toByteArray()
            val container = wrapZipContainer(headerId = headerId, headerLen = 50000, intern = intern)
            val (_, defs) = parseContainer(container)
            assertEquals(listOf("KRKATE"), defs.map { it.name }, "OLS5 $headerId must parse KRKATE")
            assertEquals(0x51A7A, defs.single().zAddress)
        }
    }

    @Test
    fun `WinOLS 5 855 container parses MarkedExtra with long comment, PreX magic, and post-maps stub`() {
        val longComment = "Bosch MED17 torque-to-load calibration map with extended WinOLS 5.93 comment text"
        val intern = Wire().apply {
            flag(false); i32(5) // declared count exceeds actual maps; stops at post-maps stub
            writeOls5Map(this, 855, name = "LDRXN", desc = "Max load curve", addr = 0x40000,
                cols = 6, rows = 1, xAddr = 0x3FF00, marked = true,
                longCommentAfterMarked = longComment, preXMagic = true)
            // Post-maps stub (marked=1, linkId=-1, <= 96 bytes)
            u8(1); i32(-1); bytes(68)
        }.toByteArray()
        val container = wrapZipContainer(headerId = 855, headerLen = 100000, intern = intern)

        val (_, defs) = parseContainer(container)
        val def = defs.single()
        assertEquals("LDRXN", def.name)
        assertEquals(0x40000, def.zAddress)
        assertEquals(0x3FF00, def.xAddress)
        assertEquals(6, def.columns)
    }

    @Test
    fun `WinOLS 5 859 container recovers variable enum-table MarkedExtra and fallback axis TailPad`() {
        // Variable >73 byte MarkedExtra ending with 0xFFFFFFFF + 20 zero bytes before strOLS5Name
        val enumMarkedExtra = Wire().apply {
            bytes(140)
            i32(-1)
            bytes(20)
        }.toByteArray()
        // Non-standard axis blob before TailPad (forces fallback TailPad scan on 859)
        val enumAxisBlob = ByteArray(48) { (it + 7).toByte() }
        val intern = Wire().apply {
            flag(false); i32(3) // stops at stub after 1 map
            writeOls5Map(this, 859, name = "KFZW", desc = "Ignition MEVD17", addr = 0x60000,
                cols = 4, rows = 1, xAddr = 0x5FF00, marked = true,
                markedExtraBytes = enumMarkedExtra, preXMagic = true, xEnumBlob = enumAxisBlob)
            u8(1); i32(-1); bytes(64)
        }.toByteArray()
        val container = wrapZipContainer(headerId = 859, headerLen = 200000, intern = intern)

        val (_, defs) = parseContainer(container)
        val def = defs.single()
        assertEquals("KFZW", def.name)
        assertEquals(0x60000, def.zAddress)
        assertEquals(0x5FF00, def.xAddress)
        assertEquals(4, def.columns)
    }

    @Test
    fun `free-editable DataSource 4 axis decodes virtual breakpoints and BinWriter writes Z only`() {
        // 3 consecutive 16-bit LE raw values [400, 800, 1200] zero-padded to 4 * 3 = 12 bytes, factor 0.25 -> [100, 200, 300]
        val packedValues = ByteArray(12).also { b ->
            val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            bb.putShort(0, 400.toShort())
            bb.putShort(2, 800.toShort())
            bb.putShort(4, 1200.toShort())
        }
        val intern = Wire().apply {
            flag(false); i32(1)
            flag(false); i32(-1); str(""); flag(false); str("Free-editable axis curve")
            i32(3); i32(0); i32(3); i32(2); i32(10); i32(0); str("FREE_CURVE")
            bytes(9 + 48); flag(false); flag(false); flag(false); flag(false)
            i32(3); i32(1); bytes(8); i32(2)
            str(""); wValue(this, "%", 0.5, 0.0)
            i32(0x100); i32(0x106); i32(0x400); bytes(28)
            writeV2Axis(this, source = 4, values = packedValues, type = 3, width = 2, addr = 0, factor = 0.25, offset = 0.0)
            writeV2Axis(this, source = 0, values = ByteArray(0))
            bytes(6); i32(3); i32(1); bytes(63); u8(1); u8(1); u8(1)
        }.toByteArray()

        val (_, defs) = KpV2Parser.parse(intern)
        val def = defs.single()
        assertEquals("FREE_CURVE", def.name)
        assertEquals(-1, def.xAddress, "Virtual free-editable axis must not claim a BIN address")
        val td = KpDefinitionAdapter.toTableDefinition(def)
        assertTrue(td.xAxis!!.isVirtual)

        val binBytes = ByteArray(0x400).also { b ->
            val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            bb.putShort(0x100, 20)
            bb.putShort(0x102, 40)
            bb.putShort(0x104, 60)
        }
        val parsed = BinParser.parseToList(binBytes.inputStream(), listOf(td)).single().second
        assertEquals(listOf(100.0, 200.0, 300.0), parsed.xAxis.toList())
        assertEquals(listOf(10.0, 20.0, 30.0), parsed.zAxis[0].toList())

        val tmp = File.createTempFile("kp-free-axis", ".bin")
        try {
            tmp.writeBytes(binBytes)
            val edited = Map3d(parsed).apply { zAxis[0][1] = 200.0 }
            BinWriter.write(tmp, td, edited)
            val after = tmp.readBytes()
            val changed = binBytes.indices.filter { binBytes[it] != after[it] }
            assertEquals(listOf(0x102, 0x103), changed, "Only Z cell[1] bytes may change on virtual-axis write")
            val reread = BinParser.parseToList(after.inputStream(), listOf(td)).single().second
            assertEquals(listOf(100.0, 200.0, 300.0), reread.xAxis.toList())
            assertEquals(200.0, reread.zAxis[0][1], 1e-9)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `framing-skew guards reject bad term2 prefix and disagreeing cross-map imageSize`() {
        fun twoMapStream(imgSize1: Int, imgSize2: Int, term2First: List<Int> = listOf(1, 1, 1)): ByteArray = Wire().apply {
            flag(false); i32(2)
            for ((idx, imgSz) in listOf(imgSize1, imgSize2).withIndex()) {
                flag(false); i32(-1); str(""); flag(false); str("Map $idx")
                i32(2); i32(0); i32(3); i32(2); i32(10); i32(0); str("M$idx")
                bytes(9 + 48); flag(false); flag(false); flag(false); flag(false)
                i32(1); i32(1); bytes(8); i32(2)
                str(""); wValue(this, "%", 1.0, 0.0)
                i32(0x100 + idx * 16); i32(0x102 + idx * 16); i32(imgSz); bytes(28)
                writeV2Axis(this, source = 0, values = ByteArray(0))
                writeV2Axis(this, source = 0, values = ByteArray(0))
                bytes(6); i32(1); i32(1); bytes(63)
                val t = if (idx == 0) term2First else listOf(1, 1, 1)
                t.forEach { u8(it) }
            }
        }.toByteArray()

        assertEquals(2, KpV2Parser.parse(twoMapStream(1024, 1024)).second.size)
        assertFailsWith<IllegalArgumentException>("Disagreeing ImageSize must fail as framing skew") {
            KpV2Parser.parse(twoMapStream(1024, 2048))
        }
        assertFailsWith<IllegalArgumentException>("Term2 prefix not {1, 1} must fail as framing skew") {
            KpV2Parser.parse(twoMapStream(1024, 1024, term2First = listOf(0, 1, 1)))
        }
    }

    /** Each reader that lists records itself, not through the legacy scan, holding [maps] of (name, z address). */
    private fun newReaderContainers(maps: List<Pair<String, Int>>): Map<String, ByteArray> {
        fun v1OrHybrid(w: Wire, hybrid: Boolean) = maps.forEach { (name, addr) ->
            writeV1OrHybridMap(w, name, "Desc", addr, cols = 3, rows = 1, xAddr = 0x100, yAddr = 0, hybrid = hybrid)
        }
        val v1 = Wire().apply {
            str("WinOLS File", nul = true); i32(116); i32(0); bytes(0x5c - 24)
            str("t.kp"); str("OLS 5.0 (Windows)")
            bytes(30); i32(-1); bytes(163); i32(-1); bytes(29 + 144); i32(-1)
            bytes(4 + 4 + 12)
            str("p"); bytes(16); str("v"); bytes(16); i32(1)
            i32(maps.size); v1OrHybrid(this, hybrid = false); bytes(16)
        }.toByteArray()
        val hybrid = Wire().apply { flag(false); i32(maps.size); v1OrHybrid(this, hybrid = true) }.toByteArray()
        fun ols5(headerId: Int) = wrapZipContainer(headerId, 50000, Wire().apply {
            flag(false); i32(maps.size)
            maps.forEach { (name, addr) ->
                writeOls5Map(this, headerId, name, "Desc", addr, cols = 3, rows = 1, xAddr = 0x100, marked = false)
            }
        }.toByteArray())
        return mapOf(
            "1xx" to v1,
            "hybrid 245" to wrapZipContainer(245, 0, hybrid),
            "503" to ols5(503),
            "859" to ols5(859),
        )
    }

    @Test
    fun `an AR or RS4 note is not part of the name on the 1xx, hybrid, 5xx and 8xx readers`() {
        val maps = listOf(
            "KFPBRK (AR 1E3B0)" to 0x200,
            "KFURL (RS4 1C2C2)" to 0x300,
            "KFPBRK (AR 1F000)" to 0x400, // a later copy: the first record of the name counts
            "KFZW 16" to 0x500,
        )
        for ((series, container) in newReaderContainers(maps)) {
            val (hints, defs) = parseContainer(container)
            assertEquals(listOf("KFPBRK", "KFURL", "KFZW 16"), hints.map { it.name }, series)
            assertEquals(listOf("KFPBRK", "KFURL", "KFZW 16"), defs.map { it.name }, series)
            // An AR note gives the address the map is known by; an RS4 note is another car's address.
            assertEquals(listOf(0x1E3B0, 0x300, 0x500), hints.map { it.arAddress }, series)
            assertEquals(listOf(0x1E3B0, 0x300, 0x500), defs.map { it.arAddress }, series)
            assertEquals(listOf(0x200, 0x300, 0x500), defs.map { it.zAddress }, series)
            assertTrue(defs.none { it.addressNote || it.tableDefinition!!.kpAddressNote }, series)
            assertEquals(defs.map { it.name }, defs.map { it.tableDefinition!!.tableName }, series)
        }
    }

    /** One 1x3 record of a standard v2 (292/329) stream, sound unless a parameter says otherwise. */
    private fun writeV2Map(w: Wire, name: String, addr: Int, comment: ByteArray = ByteArray(0), width: Int = 2,
                           cols: Int = 3, end: Int = addr + 6, precision: Int = 2, factor: Double = 0.5,
                           imageSize: Int = 0x10000, term: List<Int> = listOf(1, 1, 1)) = w.apply {
        flag(false); i32(-1)
        i32(comment.size); if (comment.isNotEmpty()) { raw(comment); u8(0) }
        flag(false); str("Desc")
        i32(3); i32(0); i32(3); i32(width); i32(10); i32(0); str(name)
        bytes(9 + 48); flag(false); flag(false); flag(false); flag(false)
        i32(cols); i32(1); bytes(8); i32(precision)
        str(""); wValue(this, "%", factor, 0.0)
        i32(addr); i32(end); i32(imageSize); bytes(28)
        writeV2Axis(this, source = 1, values = ByteArray(0))
        writeV2Axis(this, source = 0, values = ByteArray(0))
        bytes(6); i32(cols); i32(1); bytes(63); term.forEach { u8(it) }
    }

    /** Bytes the legacy scan reads as a record named "KFLEG (AR 1C000)", to sit in a map's comment. */
    private val legacyRecord: ByteArray = Wire().apply {
        i32(80); bytes(28)
        raw("KFLEG (AR 1C000)".toByteArray()); bytes(80 - 32 - 16)
    }.toByteArray()

    @Test
    fun `one odd record in a 292 or 329 file costs no other map and none that was read before`() {
        fun container(headerId: Int, comment: ByteArray, odd: Wire.() -> Unit) =
            wrapZipContainer(headerId, 4096, Wire().apply {
                flag(false); i32(3)
                writeV2Map(this, "FIRST", 0x200, comment = comment)
                odd()
                writeV2Map(this, "LAST", 0x400)
            }.toByteArray())

        // Each odd record, and whether it still describes a map that can be opened.
        val cases: List<Triple<String, Boolean, Wire.() -> Unit>> = listOf(
            Triple("another image size", true) { writeV2Map(this, "ODD", 0x300, imageSize = 0x20000) },
            Triple("factor above 1e9", true) { writeV2Map(this, "ODD", 0x300, factor = 1e12) },
            Triple("precision out of range", true) { writeV2Map(this, "ODD", 0x300, precision = 20) },
            Triple("clear term bytes", true) { writeV2Map(this, "ODD", 0x300, term = listOf(0, 0, 0)) },
            Triple("factor not a number", false) { writeV2Map(this, "ODD", 0x300, factor = Double.NaN) },
            Triple("width out of range", false) { writeV2Map(this, "ODD", 0x300, width = 16) },
            Triple("dimensions out of range", false) {
                writeV2Map(this, "ODD", 0x300, cols = 9000, end = 0x300 + 18000)
            },
            Triple("empty map with a byte span", false) { writeV2Map(this, "ODD", 0x300, cols = 0) },
        )
        for ((case, readable, odd) in cases) {
            for (headerId in listOf(292, 329)) {
                for (comment in listOf(ByteArray(0), legacyRecord)) {
                    val label = "$case, $headerId, legacy hits: ${comment.isNotEmpty()}"
                    val (hints, defs) = parseContainer(container(headerId, comment, odd))
                    // Beside legacy hits only counted definitions are added, so an unreadable record is not listed.
                    val listed = listOfNotNull("FIRST", "LAST", "ODD".takeIf { readable || comment.isEmpty() })
                    assertTrue(hints.map { it.name }.containsAll(listed), "$label: $hints")
                    assertEquals(comment.isNotEmpty(), hints.any { it.name == "KFLEG" }, label)
                    val expected = listOfNotNull("FIRST", "LAST", "ODD".takeIf { readable })
                    assertEquals(expected, defs.map { it.name }, label)
                }
            }
        }
    }
}
