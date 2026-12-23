package replay

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals

/** The numbers here are made up. */
class PublicLogTest {
    @Test
    fun `no value of a private file is left in a failure`() {
        for ((said, shown) in listOf(
            "Expected <12.5>, actual <-3.25E-4>." to "Expected <#>, actual <#>.",
            "expected: <[[0.012345]]> but was: <[[0.5]]>" to "expected: <[[#]]> but was: <[[#]]>",
            "[12.5, 13.25, 40.5]" to "[#, #, #]",
            "[7] and [7, 8]" to "[#] and [#, #]",
            "shows 1,234.5 but the BIN holds 1234" to "shows # but the BIN holds #",
            "gave 12psi, 14.7psi and 30%" to "gave #psi, #psi and #%",
            "first at 0x1da23" to "first at #",
            "(1, 2)" to "(#, #)",
        )) assertEquals(shown, PublicLog.blank(said), said)
    }

    @Test
    fun `the car, the map and the cell stay`() {
        assertEquals("MED17 404H OTS stage-2x-980cc more: KFZW2[3][12] is #, not #; KFPBRK[4] is #",
            PublicLog.blank("MED17 404H OTS stage-2x-980cc more: KFZW2[3][12] is 21.75, not 22; KFPBRK[4] is 1.5", "MED17 404H OTS stage-2x-980cc more"))
    }

    @Test
    fun `only the session's own lines are printed`() {
        val seen = ByteArrayOutputStream(); val was = System.out
        System.setOut(PrintStream(seen, true, "UTF-8"))
        try {
            PublicLog.only(listOf("STEP ")) { println("NOTE: 'SOME MAP' is at 0x1234"); println("STEP a car: ignition"); print("no line end") }
            println("after")
        } finally { System.setOut(was) }
        assertEquals(listOf("STEP a car: ignition", "after"), seen.toString("UTF-8").trim().lines())
    }
}
