package data.parser.xdf

import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The MED17 "big" XDFs (every Bosch-named table of an ECU, no categories) end right after their
 * last `</XDFTABLE>`: the closing `</XDFFORMAT>` is missing from all seven. TunerPro opens them, so
 * [XdfParser] must too, while still refusing a file that was cut off inside a table or a constant.
 */
class XdfMissingRootCloseTest {

    private val head = """
        <XDFFORMAT version="1.60">
          <XDFHEADER>
            <flags>0x1</flags>
            <deftitle>Big XDF</deftitle>
            <BASEOFFSET offset="9961472" subtract="1" />
          </XDFHEADER>
    """.trimIndent()

    private val constant = """
          <XDFCONSTANT uniqueid="0x1">
            <title>Coolant limit</title>
            <EMBEDDEDDATA mmedtypeflags="0x2" mmedaddress="0x980100" mmedelementsizebits="16" />
            <units>°C</units>
            <MATH equation="X*0.1"><VAR id="X" /></MATH>
          </XDFCONSTANT>
    """.trimIndent()

    private val table = """
          <XDFTABLE uniqueid="0x2">
            <title>Duty curve</title>
            <XDFAXIS id="x"><indexcount>9</indexcount></XDFAXIS>
            <XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
            <XDFAXIS id="z">
              <EMBEDDEDDATA mmedtypeflags="0x2" mmedaddress="0x980200" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="9" />
              <units>%</units>
              <MATH equation="X/16384*100"><VAR id="X" /></MATH>
            </XDFAXIS>
          </XDFTABLE>
    """.trimIndent()

    /** CRLF line ends and a raw 0xB0 degree sign (not UTF-8), as in the real files. */
    private fun parse(xdf: String) =
        XdfParser.parseToList(ByteArrayInputStream(xdf.replace("\n", "\r\n").toByteArray(Charsets.ISO_8859_1)))

    /** Name to z address in the BIN: the XDF's address minus the header's 0x980000 base offset. */
    private val expected = mapOf("Coolant limit" to 0x100, "Duty curve" to 0x200)

    @Test
    fun `loads every map of an XDF that ends after its last table without closing the root`() {
        val (header, definitions) = parse("$head\n$constant\n$table\n")
        assertEquals("Big XDF", header.deftitle)
        assertEquals(expected, definitions.associate { it.tableName to it.zAxis.address })
    }

    @Test
    fun `loads every map of an XDF that ends after its last constant without closing the root`() {
        val (_, definitions) = parse("$head\n$table\n$constant")
        assertEquals(expected, definitions.associate { it.tableName to it.zAxis.address })
    }

    @Test
    fun `still refuses an XDF that was cut off inside a table`() {
        val whole = "$head\n$constant\n$table"
        for (lastText in listOf("<title>Duty", "mmedaddress=\"0x98", "</MATH>", "</XDFAXIS>\n</XDFTABLE")) {
            val cut = whole.substring(0, whole.lastIndexOf(lastText) + lastText.length)
            assertThrows<Exception>("cut off after $lastText") { parse(cut) }
        }
    }

    @Test
    fun `still refuses an XDF that was cut off after its header`() {
        assertThrows<Exception> { parse(head) }
    }
}
