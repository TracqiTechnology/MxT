package replay

import java.io.File

/**
 * The 2019 551M XDF with KFZW and KFZW2 on a 16-bit load axis only. That axis, at 0x10032, is blank in a stock file, so MxT
 * reads both maps on the 8-bit loads the ECU has at 0x100FF (count 12 in the byte before), which it finds through the
 * XDF's own "Axis: Load (timing)". KFZWMS, KFDZK and KFSWKFZK are on them in the XDF as it is.
 */
object Kfzw16BitOnly {
    fun copyTo(file: File): File {
        val whole = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf").readText(Charsets.ISO_8859_1)
        var taken = 0
        val only = Regex("<XDFTABLE.*?</XDFTABLE>", RegexOption.DOT_MATCHES_ALL).replace(whole) { table ->
            val eightBit = Regex("<title>KFZW2?</title>").containsMatchIn(table.value) && "0x100FF" in table.value
            if (eightBit) taken++
            if (eightBit) "" else table.value
        }
        check(taken == 2) { "the XDF has KFZW and KFZW2 on the 8-bit loads once each, found $taken" }
        return file.also { it.writeText(only, Charsets.ISO_8859_1) }
    }
}
