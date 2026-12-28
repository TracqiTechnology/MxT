package domain.model.me7settings

import data.adapter.FileBinWriteGateway
import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.port.CalibrationState
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import data.model.EcuPlatform
import ecu.registry.EcuModules
import replay.SweepOracles
import java.io.File

/** The public stock M-box BIN read with one of the public definitions, and writes to a copy of it. */
internal object Me7SettingsFixture {
    val STOCK = File("binaries/me7/8D0907551M-0002.bin")
    private val pages = EcuModules.forPlatform(EcuPlatform.ME7).workflow.settingsPages
    val REV_LIMIT = pages.first { it.step == CalibrationStepId.REV_LIMIT }
    val IDLE = pages.first { it.step == CalibrationStepId.IDLE }

    val xdf: List<TableDefinition> by lazy { xdf("binaries/me7/8D0907551M-0002.xdf") }
    val xdf2017: List<TableDefinition> by lazy { xdf("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf") }
    val csv: List<TableDefinition> by lazy {
        BinParser.mergeDefinitions(emptyList(), WinOlsCsvParser.parseFile(File("example/me7/kp/8D0907551M-20190711.csv")))
    }
    val kp: List<TableDefinition> by lazy {
        val definitions = KpHintParser.parseFileFull(File("example/me7/kp/8D0907551M-20190711.kp")).second
        BinParser.mergeDefinitions(emptyList(), emptyList(), definitions)
    }

    private fun xdf(path: String) = File(path).inputStream().use { XdfParser.parseToList(it).second }

    fun gateway(definitions: List<TableDefinition>) = FileBinWriteGateway(knownDefinitionsProvider = { definitions })

    fun copy(bytes: ByteArray = STOCK.readBytes()): File =
        File.createTempFile("me7-settings-", ".bin").apply { deleteOnExit(); writeBytes(bytes) }

    fun state(definitions: List<TableDefinition>, bin: File): CalibrationState {
        val tables = bin.inputStream().use { BinParser.parseToList(it, definitions) }
        return CalibrationState(tables = tables, tableDefinitions = definitions, binFile = bin, mapSource = bin)
    }

    /** The bytes a write changed, checksums aside, by offset, as two hex digits. */
    fun changes(before: ByteArray, after: ByteArray): Map<Int, String> =
        SweepOracles.nonChecksumChangedOffsets(before, after).associateWith { "%02X".format(after[it].toInt() and 0xFF) }

    /** What [hex] at [offset] changes of [before]: the hand-derived side of [changes]. */
    fun expect(before: ByteArray, vararg regions: Pair<Int, String>): Map<Int, String> =
        regions.flatMap { (offset, hex) ->
            hex.split(" ").mapIndexed { index, byte -> offset + index to byte }
        }.filter { (offset, byte) -> before[offset].toInt() and 0xFF != byte.toInt(16) }.toMap()
}
