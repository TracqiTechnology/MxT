package domain.port

import data.parser.xdf.TableDefinition
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftRevision
import data.project.draft.DraftState
import data.project.draft.WriteTarget
import domain.model.me7.Me7Checksum
import domain.model.med17.Med17Checksum
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.LocalDate

/**
 * Unified native flash checksum verification summary for ME7 (512 KB / 1 MB) and full-flash MED17
 * (2 MB..8 MB) draft binaries. ~508 KB DS1 calibration slices are excluded by [DraftRepository.supportsNativeChecksum].
 */
data class NativeBinChecksumStatus(
    val familyLabel: String,
    val supported: Boolean,
    val allValid: Boolean,
    val totalBlocks: Int,
    val invalidBlocks: Int,
    val unsupportedReason: String?,
    val bannerValidTooltip: String,
    val bannerInvalidTooltip: String,
    val bannerUnsupportedSentence: String,
    val bannerUnsupportedTooltip: String,
    val finishValidSentence: String,
    val finishInvalidSentence: String,
    val finishUnsupportedSentence: String,
    /** Set when part of the file could not be checked, whatever [allValid] says of the rest. */
    val monitoringWarning: String? = null,
) {
    companion object {
        fun fromMe7(report: Me7Checksum.Me7ChecksumReport): NativeBinChecksumStatus {
            val warning = report.monitoringWarning
            val skipped = if (warning != null) " · monitoring block unreadable, checksum skipped" else ""
            val validBlocks = buildString {
                append("(")
                if (report.romsysBlocks.isNotEmpty()) append("${report.romsysBlocks.size} ROMSYS, ")
                append("${report.crcBlocks.size} CRC32, Main ROM, ")
                append("${report.monitoringMultipointBlocks.size + report.multipointBlocks.size} Multipoint).")
            }
            return NativeBinChecksumStatus(
                familyLabel = "ME7",
                supported = report.supported,
                allValid = report.allValid,
                totalBlocks = report.totalBlocks,
                invalidBlocks = report.invalidBlocks,
                unsupportedReason = report.unsupportedReason,
                bannerValidTooltip = if (warning == null) {
                    "ME7 checksums valid $validBlocks"
                } else {
                    "$warning Other ME7 checksums valid $validBlocks"
                },
                bannerInvalidTooltip = "ME7 checksums need update (${report.invalidBlocks}/${report.totalBlocks} blocks invalid). Click Fix or write a map to recalculate." +
                    warning?.let { " $it" }.orEmpty(),
                bannerUnsupportedSentence = "Checksums not updated · run ME7Sum before flashing",
                bannerUnsupportedTooltip = "ME7 checksums NOT auto-updated: ${report.unsupportedReason ?: "unsupported ROM layout"}. Run ME7Sum before flashing.",
                finishValidSentence = "ME7 checksums valid (${report.totalBlocks}/${report.totalBlocks} blocks verified)$skipped",
                finishInvalidSentence = "ME7 checksums invalid (${report.invalidBlocks}/${report.totalBlocks} blocks need fixing before flashing)$skipped",
                finishUnsupportedSentence = "ME7 checksums NOT auto-updated: ${report.unsupportedReason ?: "unsupported ROM layout"}. Run ME7Sum before flashing.",
                monitoringWarning = warning,
            )
        }

        fun fromMed17(report: Med17Checksum.Med17ChecksumReport): NativeBinChecksumStatus {
            val cvnSuffix = report.cvnHex?.let { " · CVN $it" }.orEmpty()
            return NativeBinChecksumStatus(
                familyLabel = "MED17",
                supported = report.supported,
                allValid = report.allValid,
                totalBlocks = report.totalBlocks,
                invalidBlocks = report.invalidBlocks,
                unsupportedReason = report.unsupportedReason,
                bannerValidTooltip = "MED17 full-flash checksums valid (${report.sweStructures.size} SWE, ${report.checkableSum16Descriptors.size} sum16LE$cvnSuffix). OBD flashing on TPROT ECUs still requires a CBOOT-capable flasher (e.g. PCMflash Module 48).",
                bannerInvalidTooltip = "MED17 full-flash checksums need update (${report.invalidBlocks}/${report.totalBlocks} blocks invalid). Click Fix or write a map to recalculate.",
                bannerUnsupportedSentence = "Checksums not updated · let flasher recalculate on write",
                bannerUnsupportedTooltip = "MED17 checksums NOT auto-updated: ${report.unsupportedReason ?: "unsupported TriCore flash layout"}.",
                finishValidSentence = "MED17 checksums valid (${report.totalBlocks}/${report.totalBlocks} blocks verified$cvnSuffix)",
                finishInvalidSentence = "MED17 checksums invalid (${report.invalidBlocks}/${report.totalBlocks} blocks need fixing before flashing)",
                finishUnsupportedSentence = "MED17 checksums NOT auto-updated: ${report.unsupportedReason ?: "unsupported TriCore flash layout"}.",
            )
        }
    }
}

/**
 * App-scoped domain port for draft revision lifecycle (`create`, `open`, `finish`, `discard`,
 * `markFlashed`, checksum verification/fix on the draft BIN, and parent log summary).
 *
 * Replaces direct UI calls to the global `Drafts` singleton.
 */
interface DraftRepository {
    val car: StateFlow<DraftCar?>
    val version: StateFlow<Long>
    val state: StateFlow<DraftState>
    val current: StateFlow<Draft?>
    val writeTarget: StateFlow<WriteTarget>

    fun stateOf(car: DraftCar): DraftState
    fun draftOf(car: DraftCar): Draft?
    fun baseRevision(car: DraftCar): DraftRevision?
    fun latest(car: DraftCar): DraftRevision?
    fun onTheCar(car: DraftCar): Int?
    fun resolveWriteTarget(): WriteTarget

    fun create(car: DraftCar, fromParent: Int? = null): Draft
    fun open(car: DraftCar): Draft?
    fun finish(car: DraftCar, name: String): DraftRevision
    fun discard(car: DraftCar): Draft?
    fun discard(car: DraftCar, expected: Draft): Draft? = if (draftOf(car) == expected) discard(car) else null
    fun discardUnreadable(carId: String): Boolean = false
    fun markFlashed(car: DraftCar, number: Int, on: LocalDate = LocalDate.now())
    fun lockedReason(file: File): String?

    /** Map names differing from the draft's parent; null if either BIN is unavailable. */
    fun changedMaps(car: DraftCar, definitions: List<TableDefinition>): List<String>? = null

    fun parentLogsOf(car: DraftCar, parentRevision: Int): List<File>?

    fun verifyMe7Checksum(binFile: File): Me7Checksum.Me7ChecksumReport? =
        if (binFile.isFile) runCatching { Me7Checksum.verifyFile(binFile) }.getOrNull() else null

    fun fixMe7Checksum(binFile: File) {
        Me7Checksum.fixFile(binFile)
    }

    fun supportsNativeChecksum(binFile: File, platformSupportsNativeChecksums: Boolean): Boolean =
        platformSupportsNativeChecksums || Med17Checksum.isFullFlashFile(binFile)

    fun verifyNativeChecksum(binFile: File): NativeBinChecksumStatus? {
        if (!binFile.isFile) return null
        return runCatching {
            if (Med17Checksum.isFullFlashFile(binFile)) {
                NativeBinChecksumStatus.fromMed17(Med17Checksum.verifyFile(binFile))
            } else {
                verifyMe7Checksum(binFile)?.let(NativeBinChecksumStatus::fromMe7)
            }
        }.getOrNull()
    }

    fun fixNativeChecksum(binFile: File, car: DraftCar? = null)
}
