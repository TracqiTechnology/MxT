package data.diagnostics

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import java.io.File

/**
 * Pure diagnostic report builder for "Help -> Report Issue...".
 *
 * Accepts all runtime state explicitly so it has zero references to global preference or parser
 * singletons.
 */
object DiagnosticCollector {

    private fun appVersion(): String {
        return DiagnosticCollector::class.java.getResourceAsStream("/version.txt")
            ?.bufferedReader()?.readLine()?.trim()
            ?: "dev"
    }

    /**
     * Counts every raw XDF table entry plus every merged non-XDF (CSV / KP / A2L) entry that is
     * not already in [xdfDefinitions], wherever MxT reads its axes from.
     */
    fun countMaps(
        xdfDefinitions: List<TableDefinition>,
        mergedDefinitions: List<TableDefinition>,
    ): Int {
        fun withoutAxes(definition: TableDefinition) = definition.copy(xAxis = null, yAxis = null)
        val inXdf = xdfDefinitions.mapTo(HashSet()) { withoutAxes(it) }
        return xdfDefinitions.size + mergedDefinitions.count { withoutAxes(it) !in inXdf }
    }

    fun collect(
        platform: EcuPlatform? = null,
        binFile: File? = null,
        xdfFile: File? = null,
        mapCount: Int = 0,
        profileName: String? = null,
    ): String {
        val version = appVersion()
        val os = System.getProperty("os.name", "unknown")
        val osVersion = System.getProperty("os.version", "unknown")
        val osArch = System.getProperty("os.arch", "unknown")
        val javaVersion = System.getProperty("java.version", "unknown")
        val javaVendor = System.getProperty("java.vendor", "unknown")

        val platformLabel = platform?.shortName ?: "(none)"
        val binLabel = binFile?.takeIf { it.path.isNotEmpty() }?.name ?: "(none)"
        val xdfLabel = xdfFile?.takeIf { it.path.isNotEmpty() }?.name ?: "(none)"
        val profileLabel = profileName?.takeIf { it.isNotBlank() } ?: "(none)"

        return buildString {
            appendLine("### Environment")
            appendLine("| | |")
            appendLine("|---|---|")
            appendLine("| App version | $version |")
            appendLine("| OS | $os $osVersion ($osArch) |")
            appendLine("| Java | $javaVersion ($javaVendor) |")
            appendLine("| ECU platform | $platformLabel |")
            appendLine("| BIN file | $binLabel |")
            appendLine("| XDF file | $xdfLabel |")
            appendLine("| Map count | $mapCount |")
            appendLine("| Profile | $profileLabel |")
        }.trim()
    }
}
