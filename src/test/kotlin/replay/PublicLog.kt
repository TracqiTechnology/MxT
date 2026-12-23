package replay

import java.io.ByteArrayOutputStream
import java.io.PrintStream

/**
 * What a MED17 session may say where anyone can read it. This repository's CI logs and test reports are public and the
 * MED17 files are not: a failure there names the car, the step, the map and the cell, and every number is left out.
 */
object PublicLog {
    val public: Boolean get() = System.getenv("CI") != null

    /** Cells stay ("KFZW[3][4]"), and so does the name of the car. Everything else with a digit of its own goes, brackets, units and hex included. */
    private val number = Regex("0[xX][0-9a-fA-F]+|(?<![\\w.])[-+]?\\d+(?:[.,]\\d+)*(?:[eE][-+]?\\d+)?")
    private val cell = Regex("(?<=[A-Za-z_\\w]|\\w\\])\\[\\d{1,3}](?:\\[\\d{1,3}])?")

    fun blank(text: String, vararg keep: String): String {
        val kept = (keep.filter { it.isNotEmpty() }.map { Regex.escape(it) } + cell.pattern).joinToString("|").toRegex()
        val out = StringBuilder(); var at = 0
        for (m in kept.findAll(text)) { out.append(number.replace(text.substring(at, m.range.first), "#")).append(m.value); at = m.range.last + 1 }
        return out.append(number.replace(text.substring(at), "#")).toString()
    }

    /** Runs [block] with standard output and error down to the lines that start with one of [lines]: the app prints names and addresses of the definition it reads. */
    fun <T> only(lines: List<String>, block: () -> T): T {
        val out = System.out; val err = System.err
        class Lines(val to: PrintStream) : ByteArrayOutputStream() {
            @Synchronized override fun flush() {
                val text = toString(Charsets.UTF_8); val end = text.lastIndexOf('\n')
                if (end < 0) return
                reset(); val rest = text.substring(end + 1).toByteArray(); write(rest, 0, rest.size)
                text.substring(0, end).lines().filter { l -> lines.any { l.startsWith(it) } }.forEach(to::println)
            }
        }
        System.setOut(PrintStream(Lines(out), true, "UTF-8")); System.setErr(PrintStream(Lines(err), true, "UTF-8"))
        try { return block() } finally { System.out.flush(); System.err.flush(); System.setOut(out); System.setErr(err) }
    }
}
