package data.parser.bin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EquationEvaluatorTest {

    @Test
    fun `arithmetic fast path matches GraalJS bit-for-bit across calibration formulas`() {
        val cases = listOf(
            "X" to "X",
            "40.000000 * X" to "X",
            "0.750000 * X+ -48.000000" to "X",
            "0.019531 * X - 50.000000" to "X",
            "X * 0.023438" to "X",
            "X / 16384 * 100" to "X",
            "(X + 40) / 0.75" to "X",
            "(X - -48.0) / 0.75" to "X",
            "1.5e-3 * X + -2.5E+1" to "X",
            "60000000 / (X + 1)" to "X",
            "-(X * 0.5) + 12.25" to "X",
            "10.0 * RAW + 5.0" to "RAW"
        )
        val samples = doubleArrayOf(-32768.0, -128.0, -1.0, 0.0, 1.0, 42.5, 255.0, 4096.0, 65535.0)

        for ((eq, varId) in cases) {
            val fast = EquationEvaluator.tryCompileArithmetic(eq, varId)
            assertNotNull(fast, "Expected pure-Kotlin fast path for '$eq' (varId=$varId)")
            val js = EquationEvaluator.compileWithGraalJs(eq, varId)
            for (x in samples) {
                val expected = js(x)
                val actual = fast(x)
                assertEquals(
                    expected.toBits(),
                    actual.toBits(),
                    "Mismatch for '$eq' at $varId=$x: fast=$actual js=$expected"
                )
            }
        }
    }

    @Test
    fun `non-arithmetic JS expressions fall back to cached GraalJS`() {
        val jsOnly = listOf(
            "Math.sqrt(X)" to 9.0 to 3.0,
            "X > 10 ? X * 2 : X + 1" to 12.0 to 24.0,
            "X > 10 ? X * 2 : X + 1" to 4.0 to 5.0,
            "X % 4" to 11.0 to 3.0,
            "0x10 + X" to 5.0 to 21.0,
            "X ** 2" to 6.0 to 36.0
        )
        for ((pair, expected) in jsOnly) {
            val (eq, input) = pair
            assertNull(EquationEvaluator.tryCompileArithmetic(eq, "X"), "Expected GraalJS fallback for '$eq'")
            assertEquals(expected, EquationEvaluator.evaluate(input, eq, "X"), 1e-12, "Failed for '$eq' at $input")
            // Second call exercises the cached GraalJS function without recompilation.
            assertEquals(expected, EquationEvaluator.evaluate(input, eq, "X"), 1e-12, "Cached call failed for '$eq'")
        }
    }

    @Test
    fun `evaluateArray applies equation to every element and handles identity`() {
        val input = doubleArrayOf(0.0, 10.0, 100.0)
        assertTrue(EquationEvaluator.evaluateArray(input, "X", "X") === input)
        assertTrue(EquationEvaluator.evaluateArray(input, " ", "X") === input)

        val out = EquationEvaluator.evaluateArray(input, "0.75 * X - 48", "X")
        assertEquals(listOf(-48.0, -40.5, 27.0), out.toList())
    }
}
