package data.parser.a2l

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Measurements left out for want of an address are counted, so a screen can say so. */
class A2lUnreadAddressTest {

    @Test
    fun `every measurement without a readable address is counted`() {
        val result = A2lParser.parse(OLD_STYLE_A2L)

        // block_keyword, block_same_name, lines_disagree, other_interface, no_memory_word
        assertEquals(5, result.measurementsWithoutAddress)
        assertEquals(4, result.measurements.size)
    }

    @Test
    fun `a file with every address counts none`() {
        val result = A2lParser.parse(
            """
            /begin MEASUREMENT boost_now "boost" UWORD CM_raw 0 0 0 65535
                ECU_ADDRESS 0xD0001000
            /end MEASUREMENT
            """.trimIndent()
        )

        assertEquals(0, result.measurementsWithoutAddress)
    }
}
