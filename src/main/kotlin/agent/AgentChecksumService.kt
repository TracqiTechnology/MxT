package agent

import agent.AgentJson.errorObj
import agent.AgentJson.okObj
import agent.AgentJson.str
import domain.model.me7.Me7Checksum
import domain.model.med17.Med17Checksum
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.Locale

/**
 * Native Bosch ME7.1/ME7.5 checksum verification & repair (`mxt_checksum`) for [MxTAgentEngine].
 * Enforces immutability of finished/base revisions via [MxTAgentEngine.draftService.lockedReason].
 */
internal object AgentChecksumService {

    fun checksum(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val action = (args.str("action") ?: "verify").lowercase(Locale.ROOT)
        val explicitPath = args.str("bin_path")
        val inputFile = when {
            explicitPath != null -> File(explicitPath)
            engine.activeDraft != null -> engine.activeDraft!!.binFile
            engine.standaloneDraftBin != null -> engine.standaloneDraftBin!!
            engine.activeBinFile != null -> engine.activeBinFile!!
            else -> return errorObj(
                "No BIN file specified and no ECU BIN or draft is currently loaded.",
                code = "no_bin"
            )
        }
        if (!inputFile.isFile) {
            return errorObj("BIN file not found: ${inputFile.absolutePath}", code = "file_not_found")
        }

        val isMed17FullFlash = Med17Checksum.isFullFlashFile(inputFile)

        return when (action) {
            "verify", "check" -> {
                if (isMed17FullFlash) {
                    val report = Med17Checksum.verifyFile(inputFile)
                    med17ChecksumReportJson(
                        action = "verify",
                        inputPath = inputFile.absolutePath,
                        outputPath = null,
                        report = report,
                        fixedBlocks = 0,
                        bytesModified = 0,
                        cvnPreserved = null,
                    )
                } else {
                    val report = Me7Checksum.verifyFile(inputFile)
                    checksumReportJson(
                        action = "verify",
                        inputPath = inputFile.absolutePath,
                        outputPath = null,
                        report = report,
                        fixedBlocks = 0,
                        bytesModified = 0,
                    )
                }
            }
            "fix", "correct", "repair" -> {
                val outputFile = args.str("output_path")?.let { File(it) } ?: inputFile
                val canonicalOut = runCatching { outputFile.canonicalFile }.getOrElse { outputFile.absoluteFile }
                val canonicalBase = engine.baseBinFile?.let { f -> runCatching { f.canonicalFile }.getOrElse { f.absoluteFile } }
                val canonicalDraft = (engine.activeDraft?.binFile ?: engine.standaloneDraftBin)?.let { f ->
                    runCatching { f.canonicalFile }.getOrElse { f.absoluteFile }
                }
                val storeLocked = engine.draftService.lockedReason(outputFile)
                val isRevisionBin = canonicalOut.parentFile?.name.equals("revisions", ignoreCase = true)
                val isProtectedBase = canonicalBase != null && canonicalOut == canonicalBase && canonicalOut != canonicalDraft
                if (storeLocked != null || isRevisionBin || isProtectedBase) {
                    return errorObj(
                        storeLocked
                            ?: "Refusing to overwrite immutable base/revision BIN in place (${outputFile.absolutePath}). " +
                            "Pass output_path to write a new file or fix the open draft BIN instead.",
                        code = "immutable_bin"
                    )
                }
                if (isMed17FullFlash) {
                    val explicitRefPath = args.str("reference_path")
                    val canonicalIn = runCatching { inputFile.canonicalFile }.getOrElse { inputFile.absoluteFile }
                    val canonicalActive = engine.activeBinFile?.let { f -> runCatching { f.canonicalFile }.getOrElse { f.absoluteFile } }
                    val belongsToOpenCar = (canonicalDraft != null && canonicalIn == canonicalDraft) ||
                        (canonicalActive != null && canonicalIn == canonicalActive) ||
                        (canonicalBase != null && canonicalIn == canonicalBase)
                    val refFile: File? = when {
                        explicitRefPath != null -> {
                            val rf = File(explicitRefPath)
                            if (!rf.isFile) {
                                return errorObj(
                                    "Reference BIN file not found: ${rf.absolutePath}",
                                    code = "file_not_found"
                                )
                            }
                            rf
                        }
                        belongsToOpenCar -> engine.baseBinFile?.takeIf { it.isFile }
                        else -> null
                    }
                    val result = engine.binWriteGateway.fixMed17ChecksumFile(
                        inputFile = inputFile,
                        outputFile = outputFile,
                        referenceFile = refFile,
                    )
                    med17ChecksumReportJson(
                        action = "fix",
                        inputPath = inputFile.absolutePath,
                        outputPath = outputFile.absolutePath,
                        report = result.after,
                        fixedBlocks = result.fixedBlocks,
                        bytesModified = result.bytesModified,
                        cvnPreserved = result.cvnPreserved,
                        beforeInvalidBlocks = result.before.invalidBlocks,
                    )
                } else {
                    val result = engine.binWriteGateway.fixMe7ChecksumFile(inputFile, outputFile)
                    checksumReportJson(
                        action = "fix",
                        inputPath = inputFile.absolutePath,
                        outputPath = outputFile.absolutePath,
                        report = result.after,
                        fixedBlocks = result.fixedBlocks,
                        bytesModified = result.bytesModified,
                        beforeInvalidBlocks = result.before.invalidBlocks,
                    )
                }
            }
            else -> errorObj("Unknown checksum action '$action'. Use 'verify' or 'fix'.", code = "invalid_action")
        }
    }

    private fun med17ChecksumReportJson(
        action: String,
        inputPath: String,
        outputPath: String?,
        report: Med17Checksum.Med17ChecksumReport,
        fixedBlocks: Int,
        bytesModified: Int,
        cvnPreserved: Boolean?,
        beforeInvalidBlocks: Int? = null,
    ): JsonObject = okObj {
        put("action", action)
        put("platform", "MED17")
        put("bin_path", inputPath)
        if (outputPath != null) put("output_path", outputPath)
        put("file_size", report.fileSize)
        put("supported", report.supported)
        if (report.unsupportedReason != null) put("unsupported_reason", report.unsupportedReason)
        put("all_valid", report.allValid)
        put("total_blocks", report.totalBlocks)
        put("invalid_blocks", report.invalidBlocks)
        if (beforeInvalidBlocks != null) put("before_invalid_blocks", beforeInvalidBlocks)
        put("fixed_blocks", fixedBlocks)
        put("bytes_modified", bytesModified)
        report.cvnHex?.let { put("cvn", it) }
        if (cvnPreserved != null) put("cvn_preserved", cvnPreserved)
        putJsonObject("swe") {
            put("valid", report.sweStructures.count { it.valid })
            put("total", report.sweStructures.size)
            putJsonArray("blocks") {
                report.sweBlocks.forEach { blk ->
                    addJsonObject {
                        put("name", blk.name)
                        put("range", String.format(Locale.ROOT, "0x%06X..0x%06X", blk.binStart, blk.binEnd))
                        put("reserved", blk.reserved)
                        put("valid", blk.structures.all { it.valid })
                    }
                }
            }
        }
        putJsonObject("sum16") {
            put("valid", report.checkableSum16Descriptors.count { it.valid })
            put("total", report.checkableSum16Descriptors.size)
        }
        put("summary", report.formatSummary())
    }

    private fun checksumReportJson(
        action: String,
        inputPath: String,
        outputPath: String?,
        report: Me7Checksum.Me7ChecksumReport,
        fixedBlocks: Int,
        bytesModified: Int,
        beforeInvalidBlocks: Int? = null,
    ): JsonObject = okObj {
        put("action", action)
        put("bin_path", inputPath)
        if (outputPath != null) put("output_path", outputPath)
        put("file_size", report.fileSize)
        put("supported", report.supported)
        if (report.unsupportedReason != null) put("unsupported_reason", report.unsupportedReason)
        // A warning names a part of the file that was not checked, so the file is not all valid.
        put("all_valid", report.allValid && report.warnings.isEmpty())
        if (report.warnings.isNotEmpty()) putJsonArray("warnings") { report.warnings.forEach { add(it) } }
        put("total_blocks", report.totalBlocks)
        put("invalid_blocks", report.invalidBlocks)
        if (beforeInvalidBlocks != null) put("before_invalid_blocks", beforeInvalidBlocks)
        put("fixed_blocks", fixedBlocks)
        put("bytes_modified", bytesModified)
        report.crcTableOffset?.let { put("crc_table_offset", String.format(Locale.ROOT, "0x%05X", it)) }
        report.monitoringMultipointTableOffset?.let {
            put("monitoring_multipoint_table_offset", String.format(Locale.ROOT, "0x%05X", it))
        }
        report.multipointTableOffset?.let { put("multipoint_table_offset", String.format(Locale.ROOT, "0x%05X", it)) }
        if (report.romsysBlocks.isNotEmpty()) {
            putJsonObject("romsys") {
                put("valid", report.romsysBlocks.count { it.valid })
                put("total", report.romsysBlocks.size)
                putJsonArray("blocks") {
                    report.romsysBlocks.forEach { rs ->
                        addJsonObject {
                            put("name", rs.name)
                            put("offset", String.format(Locale.ROOT, "0x%05X", rs.storedOffset))
                            put("stored", String.format(Locale.ROOT, "0x%08X", rs.stored))
                            put("calculated", String.format(Locale.ROOT, "0x%08X", rs.calculated))
                            put("valid", rs.valid)
                        }
                    }
                }
            }
        }
        putJsonObject("crc32") {
            put("valid", report.crcBlocks.count { it.valid })
            put("total", report.crcBlocks.size)
            putJsonArray("blocks") {
                report.crcBlocks.forEach { b ->
                    addJsonObject {
                        put("offset", String.format(Locale.ROOT, "0x%05X", b.storedOffset))
                        put("range", String.format(Locale.ROOT, "0x%05X..0x%05X", b.rangeStart, b.rangeEndInclusive))
                        put("stored", String.format(Locale.ROOT, "0x%08X", b.stored))
                        put("calculated", String.format(Locale.ROOT, "0x%08X", b.calculated))
                        put("valid", b.valid)
                    }
                }
            }
        }
        report.mainChecksum?.let { m ->
            putJsonObject("main_checksum") {
                put("offset", String.format(Locale.ROOT, "0x%05X", m.storedOffset))
                put("stored", String.format(Locale.ROOT, "0x%08X", m.stored))
                put("complement", String.format(Locale.ROOT, "0x%08X", m.storedComplement))
                put("calculated", String.format(Locale.ROOT, "0x%08X", m.calculated))
                put("valid", m.valid)
            }
        }
        if (report.monitoringMultipointBlocks.isNotEmpty()) {
            putJsonObject("monitoring_multipoint") {
                put("valid", report.monitoringMultipointBlocks.count { it.valid })
                put("total", report.monitoringMultipointBlocks.size)
                if (report.invalidMonitoringMultipointBlocks.isNotEmpty()) {
                    putJsonArray("invalid_entries") {
                        report.invalidMonitoringMultipointBlocks.forEach { mp ->
                            addJsonObject {
                                put("table_offset", String.format(Locale.ROOT, "0x%05X", mp.tableOffset))
                                put("range", String.format(Locale.ROOT, "0x%05X..0x%05X", mp.rangeStart, mp.rangeEndInclusive))
                                put("stored", String.format(Locale.ROOT, "0x%08X", mp.stored))
                                put("calculated", String.format(Locale.ROOT, "0x%08X", mp.calculated))
                            }
                        }
                    }
                }
            }
        }
        putJsonObject("multipoint") {
            put("valid", report.multipointBlocks.count { it.valid })
            put("total", report.multipointBlocks.size)
            if (report.invalidMultipointBlocks.isNotEmpty()) {
                putJsonArray("invalid_entries") {
                    report.invalidMultipointBlocks.take(16).forEach { mp ->
                        addJsonObject {
                            put("table_offset", String.format(Locale.ROOT, "0x%05X", mp.tableOffset))
                            put("range", String.format(Locale.ROOT, "0x%05X..0x%05X", mp.rangeStart, mp.rangeEndInclusive))
                            put("stored", String.format(Locale.ROOT, "0x%08X", mp.stored))
                            put("calculated", String.format(Locale.ROOT, "0x%08X", mp.calculated))
                        }
                    }
                }
            }
        }
        put("summary", report.formatSummary())
    }
}
