package zoo

import java.io.File

/**
 * Bug zoo: each test in this package replays one past field report through the
 * replay harness. tools/bug-zoo/run-zoo.sh checks every test FAILS on the commit
 * before its fix and PASSES on the fix commit; on master they are permanent
 * regression tests. Tests only use APIs that exist at their own fix commits.
 */
internal object ZooCsv {
    /** Minimal reader for DS1 CSV logs: line 1 is a banner, line 2 the column headers. */
    fun read(file: File): Pair<List<String>, List<List<String>>> {
        val lines = file.readLines(Charsets.ISO_8859_1)
        val header = lines[1].split(',').map { it.trim() }
        val rows = lines.drop(2).map { it.split(',') }
        return header to rows
    }

    fun column(header: List<String>, label: String): Int? =
        header.indexOfFirst { it.contains("($label)") }.takeIf { it >= 0 }
}

/** Reads the bundled MED17 RS3/TTRS profile the way a user's session uses it. */
internal object ZooProfile {
    private fun json(): String {
        val names = listOf(
            "profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json",
            "profiles/MED17_162_RS3_TTRS_2_5T.me7profile.json"
        )
        for (n in names) ZooProfile::class.java.classLoader.getResource(n)?.let { return it.readText() }
        throw AssertionError("Bundled MED17 profile not found")
    }

    /** The XDF table name the profile maps [key] (e.g. "KFMIOP") to. */
    fun tableName(key: String): String {
        val text = json()
        val at = text.indexOf("\"$key\"")
        check(at >= 0) { "Profile has no $key mapping" }
        return Regex("\"tableName\"\\s*:\\s*\"([^\"]+)\"").find(text, at)!!.groupValues[1]
    }
}
