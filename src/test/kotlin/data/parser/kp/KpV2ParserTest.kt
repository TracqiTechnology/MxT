package data.parser.kp

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.*

class KpV2ParserTest {
    private class Wire {
        val out = ByteArrayOutputStream()
        fun bytes(n: Int) { out.write(ByteArray(n)) }
        fun flag(value: Boolean = false) { out.write(if (value) 1 else 0) }
        fun int(value: Int) { out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()) }
        fun double(value: Double) { out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(value).array()) }
        fun string(value: String, rawBytes: ByteArray? = null) {
            val bytes = rawBytes ?: value.toByteArray(Charsets.ISO_8859_1)
            int(bytes.size)
            if (bytes.isNotEmpty()) { out.write(bytes); flag() }
        }
        fun value(factor: Double, offset: Double, unit: String = "%", unitBytes: ByteArray? = null) {
            string(""); string(unit, unitBytes); double(factor); double(offset)
        }
        fun axis(
            source: Int,
            mirrored: Boolean = false,
            reciprocal: Boolean = false,
            flagWordBytes: ByteArray? = null,
            reciprocalPad: Int = 0,
        ) {
            value(0.5, -10.0); int(source); int(64); int(2); int(2); int(10)
            val fw = flagWordBytes ?: byteArrayOf(
                if (mirrored) 1 else 0,
                if (reciprocal) 1 else 0,
                0,
                0,
            )
            require(fw.size == 4)
            out.write(fw)
            bytes(9); out.write(reciprocalPad); int(2); flag(true); int(0); int(0); int(-1)
        }
        fun map(
            address: Int,
            cols: Int,
            rows: Int = 1,
            source: Int = 1,
            mirrored: Boolean = false,
            reciprocal: Boolean = false,
            flagWordBytes: ByteArray? = null,
            trailer: List<Int> = listOf(1, 1, 1),
            name: String = "TEST",
            endAddress: Int = address + cols * rows * 2,
            unitBytes: ByteArray? = null,
        ) {
            flag(); int(-1); string(""); flag(); string("Synthetic signed offset")
            int(if (cols > 1) 3 else 2); int(0); int(2); int(2); int(10); int(0); string(name)
            bytes(57); flag(); flag(true); flag(); flag(); int(cols); int(rows); bytes(12)
            value(0.25, -48.0, unitBytes = unitBytes); int(address); int(endAddress); int(1024); bytes(28)
            axis(source, mirrored, reciprocal, flagWordBytes); axis(0); bytes(6); int(cols); int(rows); bytes(63)
            trailer.forEach { out.write(it) }
        }
    }
    private fun fixture(
        count: Int = 1,
        cols: Int = 1,
        source: Int = 1,
        mirrored: Boolean = false,
        reciprocal: Boolean = false,
        trailer: List<Int> = listOf(1, 1, 1),
        names: List<String> = List(count) { "TEST" },
    ): ByteArray = Wire().apply {
        flag(); int(count)
        repeat(count) {
            map(
                address = 128 + it * 32,
                cols = cols,
                source = source,
                mirrored = mirrored,
                reciprocal = reciprocal,
                trailer = trailer,
                name = names[it],
            )
        }
    }.out.toByteArray()

    @Test
    fun `explicit encoding survives adapter without legacy assumptions`() {
        val (_, definitions) = KpV2Parser.parse(fixture(cols = 3))
        val table = KpDefinitionAdapter.toTableDefinition(definitions.single())
        assertTrue(table.zAxis.isSigned)
        assertFalse(table.zAxis.lsbFirst)
        assertEquals("0.25 * X + -48.0", table.zAxis.equation)
        assertTrue(table.xAxis!!.isSigned)
        assertFalse(table.xAxis!!.lsbFirst)
        assertEquals("0.5 * X + -10.0", table.xAxis!!.equation)
    }

    @Test
    fun `unsupported physical axis modes remain hints`() {
        for (source in listOf(0, 2, 3, 4, 5)) {
            val (hints, definitions) = KpV2Parser.parse(fixture(cols = 3, source = source))
            assertEquals(1, hints.size)
            assertTrue(definitions.isEmpty())
        }
        assertTrue(KpV2Parser.parse(fixture(cols = 3, mirrored = true)).second.isEmpty())
    }

    @Test
    fun `conflicting same-name maps are not silently selected`() {
        val (hints, definitions) = KpV2Parser.parse(fixture(count = 2))
        assertEquals(2, hints.size)
        assertTrue(definitions.isEmpty())
    }

    @Test
    fun `malformed and truncated streams never return partial definitions`() {
        val full = fixture(count = 2)
        for (length in listOf(0, 4, 20, full.size / 2, full.size - 1)) {
            assertFailsWith<IllegalArgumentException> { KpV2Parser.parse(full.copyOf(length)) }
        }
        assertFailsWith<IllegalArgumentException> { KpV2Parser.parse(full + byteArrayOf(0)) }
        val count = full.copyOf().apply { repeat(4) { this[it + 1] = 0x7f } }
        assertFailsWith<IllegalArgumentException> { KpV2Parser.parse(count) }
    }

    @Test
    fun `record trailer flags may be clear, but must be flags`() {
        // The ME7 551M KP has records ending 1, 1, 0.
        assertEquals(1, KpV2Parser.parse(fixture(cols = 3, trailer = listOf(1, 1, 0))).second.size)
        assertFails { KpV2Parser.parse(fixture(cols = 3, trailer = listOf(1, 1, 2))) }
    }

    @Test
    fun `unnamed entries are read past and left out`() {
        val (hints, definitions) = KpV2Parser.parse(fixture(count = 2, cols = 3, names = listOf("", "TEST")))
        assertEquals(listOf("TEST"), hints.map { it.name })
        assertEquals(listOf("TEST"), definitions.map { it.name })
    }

    @Test
    fun `v2 axis flag word decodes reciprocal and backwards bytes without failing sibling maps`() {
        val blob = Wire().apply {
            flag(); int(3)
            // Byte 1 = 1 (Reciprocal ticked on WinOLS 292/329 -> flag word 00 01 00 00)
            map(address = 128, cols = 3, source = 1, reciprocal = true, name = "RECIP_AXIS")
            // Both bytes 0 and 1 = 1 (Backwards + Reciprocal -> flag word 01 01 00 00)
            map(address = 160, cols = 3, source = 1, mirrored = true, reciprocal = true, name = "BOTH_AXIS")
            // Valid sibling map after both reciprocal records must still produce a writable definition
            map(address = 192, cols = 3, source = 1, name = "NORMAL_MAP")
        }.out.toByteArray()

        val (hints, definitions) = KpV2Parser.parse(blob)
        assertEquals(listOf("BOTH_AXIS", "NORMAL_MAP", "RECIP_AXIS"), hints.map { it.name })
        assertEquals(listOf("NORMAL_MAP"), definitions.map { it.name })

        // Corrupt flag byte (2) in either byte 0 or byte 1 must still reject the stream
        for (badWord in listOf(byteArrayOf(2, 0, 0, 0), byteArrayOf(0, 2, 0, 0))) {
            val badBlob = Wire().apply {
                flag(); int(1)
                map(address = 128, cols = 3, source = 1, flagWordBytes = badWord, name = "BAD_FLAG")
            }.out.toByteArray()
            assertFails { KpV2Parser.parse(badBlob) }
        }
    }

    @Test
    fun `zero-dim stub record stays a hint without aborting sibling maps, while nonzero span fails`() {
        val validStubStream = Wire().apply {
            flag(); int(2)
            map(address = 128, cols = 0, rows = 0, endAddress = 128, name = "AXIS_STUB")
            map(address = 160, cols = 3, rows = 1, name = "REAL_MAP")
        }.out.toByteArray()

        val (hints, definitions) = KpV2Parser.parse(validStubStream)
        assertEquals(listOf("AXIS_STUB", "REAL_MAP"), hints.map { it.name })
        assertEquals(listOf("REAL_MAP"), definitions.map { it.name })

        val badStubStream = Wire().apply {
            flag(); int(1)
            map(address = 128, cols = 0, rows = 1, endAddress = 136, name = "BAD_STUB")
        }.out.toByteArray()
        assertFailsWith<IllegalArgumentException> { KpV2Parser.parse(badStubStream) }
    }

    @Test
    fun `strings decode with ISO-8859-15`() {
        // 0xA4 is '€' in ISO-8859-15 (and '¤' in ISO-8859-1); 0xFC is 'ü' in both.
        val blob = Wire().apply {
            flag(); int(1)
            map(address = 128, cols = 1, unitBytes = byteArrayOf(0xA4.toByte(), 0xFC.toByte()), name = "EURO_UNIT")
        }.out.toByteArray()

        val (_, definitions) = KpV2Parser.parse(blob)
        assertEquals("€ü", definitions.single().units)
    }
}
