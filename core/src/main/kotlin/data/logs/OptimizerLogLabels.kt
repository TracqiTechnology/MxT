package data.logs

import java.io.File

private val revisionFolder = Regex("R[0-9]+")

/** Labels for optimizer diagnostics, qualified only when multiple inputs have the same name. */
fun optimizerLogLabels(files: List<File>): Map<File, String> = buildMap {
    for ((name, group) in files.groupBy { it.name }) {
        if (group.size == 1) {
            put(group.single(), name)
            continue
        }
        val folders = group.associateWith(::labelFolders)
        for ((file, path) in folders) {
            val depth = (1..path.size).firstOrNull { count ->
                val suffix = path.takeLast(count)
                folders.values.count { it.takeLast(count) == suffix } == 1
            } ?: path.size
            put(file, (path.takeLast(depth) + name).joinToString("/"))
        }
    }
}

private fun labelFolders(file: File): List<String> {
    val folders = file.absoluteFile.toPath().normalize().parent?.map { it.toString() }.orEmpty()
    val revision = folders.getOrNull(folders.size - 2)
    // Match the stored id for revisions/R8/logs/pull.csv, using R8/pull.csv in the diagnostic.
    return if (revision != null && revisionFolder.matches(revision) &&
        folders.getOrNull(folders.size - 3) == "revisions" && folders.last() == "logs"
    ) folders.dropLast(3) + revision else folders
}
