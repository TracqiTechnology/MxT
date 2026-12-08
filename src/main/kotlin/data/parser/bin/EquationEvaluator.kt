package data.parser.bin

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.script.Compilable
import javax.script.Invocable
import javax.script.ScriptContext
import javax.script.ScriptEngine
import javax.script.ScriptEngineManager

/**
 * Evaluates XDF / BIN axis conversion equations with IEEE-754 binary64 semantics.
 *
 * Almost every automotive calibration equation is pure arithmetic over a single
 * variable (`0.75 * X - 48`, `40 * X`, `(X + 40) / 0.75`, `0.019531 * X+ -50.0`).
 * Those compile once into a small lock-free expression evaluator cached by
 * `(varId, equation)` — bit-for-bit identical to JavaScript `Number` arithmetic
 * without starting or locking GraalJS.
 *
 * Arbitrary JavaScript expressions (`Math.sqrt(X)`, ternaries, bitwise ops, hex
 * literals, etc.) fall back to a lazily-initialized GraalJS engine where each
 * unique equation is compiled once under a unique function name.
 */
internal object EquationEvaluator {

    private val cache = ConcurrentHashMap<Pair<String, String>, (Double) -> Double>()
    private val jsCounter = AtomicLong(0)

    private val graalEngine: ScriptEngine by lazy {
        ScriptEngineManager().getEngineByName("graal.js")
    }

    fun compile(equation: String, varId: String = "X"): (Double) -> Double {
        val trimmed = equation.trim()
        if (trimmed.isBlank() || trimmed == varId) return { it }
        return cache.computeIfAbsent(varId to trimmed) { (variable, expr) ->
            tryCompileArithmetic(expr, variable) ?: compileWithGraalJs(expr, variable)
        }
    }

    fun evaluate(value: Double, equation: String, varId: String = "X"): Double =
        compile(equation, varId)(value)

    fun evaluateArray(rawValues: DoubleArray, equation: String, varId: String = "X"): DoubleArray {
        val trimmed = equation.trim()
        if (trimmed.isBlank() || trimmed == varId) return rawValues
        val fn = compile(trimmed, varId)
        return DoubleArray(rawValues.size) { i -> fn(rawValues[i]) }
    }

    /**
     * Direct GraalJS evaluation exposed to tests so parity with the pure-Kotlin
     * arithmetic evaluator can be verified across the full XDF equation corpus.
     */
    internal fun compileWithGraalJs(expr: String, varId: String): (Double) -> Double {
        val engine = graalEngine
        val fnName = "__mxt_eq_${jsCounter.incrementAndGet()}"
        synchronized(engine) {
            val compiled = (engine as Compilable).compile("function $fnName($varId) { return $expr }")
            compiled.eval(compiled.engine.getBindings(ScriptContext.ENGINE_SCOPE))
        }
        return { value ->
            synchronized(engine) {
                val result = (engine as Invocable).invokeFunction(fnName, value) as? Number
                    ?: throw IllegalArgumentException("Equation did not return a number: $expr")
                result.toDouble()
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────
    // Pure-Kotlin IEEE-754 recursive-descent arithmetic compiler
    // ─────────────────────────────────────────────────────────────────────

    internal fun tryCompileArithmetic(expr: String, varId: String): ((Double) -> Double)? {
        val parser = ArithmeticParser(expr, varId)
        val node = parser.parseExpression() ?: return null
        if (!parser.isAtEnd()) return null
        return specialize(node)
    }

    private sealed interface Expr {
        fun eval(x: Double): Double
    }

    private class Const(val value: Double) : Expr {
        override fun eval(x: Double): Double = value
    }

    private object Var : Expr {
        override fun eval(x: Double): Double = x
    }

    private class Neg(val operand: Expr) : Expr {
        override fun eval(x: Double): Double = -operand.eval(x)
    }

    private class Add(val left: Expr, val right: Expr) : Expr {
        override fun eval(x: Double): Double = left.eval(x) + right.eval(x)
    }

    private class Sub(val left: Expr, val right: Expr) : Expr {
        override fun eval(x: Double): Double = left.eval(x) - right.eval(x)
    }

    private class Mul(val left: Expr, val right: Expr) : Expr {
        override fun eval(x: Double): Double = left.eval(x) * right.eval(x)
    }

    private class Div(val left: Expr, val right: Expr) : Expr {
        override fun eval(x: Double): Double = left.eval(x) / right.eval(x)
    }

    /**
     * Specialize the highest-frequency calibration shapes into flat lambdas while
     * preserving the exact left-to-right IEEE-754 operation order of the AST.
     */
    private fun specialize(node: Expr): (Double) -> Double = when (node) {
        is Const -> {
            val c = node.value
            { c }
        }
        Var -> { x -> x }
        is Mul -> when {
            node.left is Const && node.right === Var -> {
                val a = node.left.value
                { x -> a * x }
            }
            node.left === Var && node.right is Const -> {
                val a = node.right.value
                { x -> x * a }
            }
            else -> { x -> node.eval(x) }
        }
        is Div -> when {
            node.left === Var && node.right is Const -> {
                val a = node.right.value
                { x -> x / a }
            }
            node.left is Sub && node.left.left === Var && node.left.right is Const && node.right is Const -> {
                val b = node.left.right.value
                val a = node.right.value
                { x -> (x - b) / a }
            }
            node.left is Add && node.left.left === Var && node.left.right is Const && node.right is Const -> {
                val b = node.left.right.value
                val a = node.right.value
                { x -> (x + b) / a }
            }
            else -> { x -> node.eval(x) }
        }
        is Add -> when {
            node.left is Mul && node.left.left is Const && node.left.right === Var && node.right is Const -> {
                val a = node.left.left.value
                val b = node.right.value
                { x -> a * x + b }
            }
            node.left is Mul && node.left.left === Var && node.left.right is Const && node.right is Const -> {
                val a = node.left.right.value
                val b = node.right.value
                { x -> x * a + b }
            }
            node.left === Var && node.right is Const -> {
                val b = node.right.value
                { x -> x + b }
            }
            else -> { x -> node.eval(x) }
        }
        is Sub -> when {
            node.left is Mul && node.left.left is Const && node.left.right === Var && node.right is Const -> {
                val a = node.left.left.value
                val b = node.right.value
                { x -> a * x - b }
            }
            node.left is Mul && node.left.left === Var && node.left.right is Const && node.right is Const -> {
                val a = node.left.right.value
                val b = node.right.value
                { x -> x * a - b }
            }
            node.left === Var && node.right is Const -> {
                val b = node.right.value
                { x -> x - b }
            }
            else -> { x -> node.eval(x) }
        }
        else -> { x -> node.eval(x) }
    }

    private class ArithmeticParser(private val src: String, private val varId: String) {
        private var pos = 0

        fun isAtEnd(): Boolean {
            skipWhitespace()
            return pos == src.length
        }

        fun parseExpression(): Expr? {
            var left = parseTerm() ?: return null
            while (true) {
                skipWhitespace()
                if (pos >= src.length) break
                val op = src[pos]
                if (op != '+' && op != '-') break
                pos++
                val right = parseTerm() ?: return null
                left = if (op == '+') Add(left, right) else Sub(left, right)
            }
            return left
        }

        private fun parseTerm(): Expr? {
            var left = parseUnary() ?: return null
            while (true) {
                skipWhitespace()
                if (pos >= src.length) break
                val op = src[pos]
                if (op != '*' && op != '/') break
                // "**" is JS exponentiation; defer to GraalJS.
                if (op == '*' && pos + 1 < src.length && src[pos + 1] == '*') return null
                pos++
                val right = parseUnary() ?: return null
                left = if (op == '*') Mul(left, right) else Div(left, right)
            }
            return left
        }

        private fun parseUnary(): Expr? {
            skipWhitespace()
            if (pos >= src.length) return null
            return when (src[pos]) {
                '+' -> {
                    pos++
                    parseUnary()
                }
                '-' -> {
                    pos++
                    val inner = parseUnary() ?: return null
                    if (inner is Const) Const(-inner.value) else Neg(inner)
                }
                else -> parsePrimary()
            }
        }

        private fun parsePrimary(): Expr? {
            skipWhitespace()
            if (pos >= src.length) return null
            val ch = src[pos]
            if (ch == '(') {
                pos++
                val inner = parseExpression() ?: return null
                skipWhitespace()
                if (pos >= src.length || src[pos] != ')') return null
                pos++
                return inner
            }
            if (ch in '0'..'9' || ch == '.') {
                return parseNumber()
            }
            if (isIdentStart(ch)) {
                val start = pos
                pos++
                while (pos < src.length && isIdentPart(src[pos])) pos++
                val ident = src.substring(start, pos)
                // Only accept exact match on varId; function calls, Math.*, etc. fall back to GraalJS.
                return if (ident == varId) Var else null
            }
            return null
        }

        private fun parseNumber(): Expr? {
            val start = pos
            // Reject hex / binary / octal JS literals (0x, 0b, 0o) and let GraalJS handle them.
            if (src[pos] == '0' && pos + 1 < src.length) {
                val next = src[pos + 1]
                if (next == 'x' || next == 'X' || next == 'b' || next == 'B' || next == 'o' || next == 'O') {
                    return null
                }
            }
            var hasDigits = false
            while (pos < src.length && src[pos] in '0'..'9') {
                hasDigits = true
                pos++
            }
            if (pos < src.length && src[pos] == '.') {
                pos++
                while (pos < src.length && src[pos] in '0'..'9') {
                    hasDigits = true
                    pos++
                }
            }
            if (!hasDigits) return null
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                val expStart = pos
                while (pos < src.length && src[pos] in '0'..'9') pos++
                if (pos == expStart) return null
            }
            // Reject trailing identifier characters (e.g. BigInt `10n` or invalid token).
            if (pos < src.length && isIdentStart(src[pos])) return null
            val value = src.substring(start, pos).toDoubleOrNull() ?: return null
            return Const(value)
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun isIdentStart(ch: Char): Boolean =
            ch in 'a'..'z' || ch in 'A'..'Z' || ch == '_' || ch == '$'

        private fun isIdentPart(ch: Char): Boolean =
            isIdentStart(ch) || ch in '0'..'9'
    }
}
