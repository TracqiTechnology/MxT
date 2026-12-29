package domain.port

import data.model.EcuPlatform
import data.parser.a2l.EcuEntry
import data.parser.xdf.TableDefinition
import data.sniffer.SignatureDatabase
import data.sniffer.SniffResult
import data.sniffer.SnifferState
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** Domain port for standalone A2L -> ECU and A2L -> XDF utility screens. */
interface A2lToolsGateway {
    data class A2lEcuBuildResult(
        val compuMethodCount: Int,
        val measurementCount: Int,
        val entries: List<EcuEntry>,
        /** MEASUREMENTs left out of [measurementCount] because no address of theirs could be read. */
        val measurementsWithoutAddress: Int = 0,
    )

    fun parseA2lForEcu(file: File): A2lEcuBuildResult

    fun writeEcuAndDefaultCfgs(
        entries: List<EcuEntry>,
        ecuFile: File,
        partNumber: String,
        swNumber: String,
        engineId: String,
    ): Triple<File, File, Pair<Int, Int>>

    fun generateXdf(tableDefinitions: List<TableDefinition>, title: String): String
}

/** Domain port for the RAM Address Sniffer utility screen. */
interface RamSnifferGateway {
    val state: StateFlow<SnifferState>

    suspend fun buildFromDamos(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase
    suspend fun buildFromEcu(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase
    suspend fun buildFromA2l(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase
    suspend fun sniff(targetBin: File, db: SignatureDatabase): List<SniffResult>
    fun exportToEcuAndCfg(
        results: List<SniffResult>,
        db: SignatureDatabase,
        ecuFile: File,
        partNumber: String,
        swNumber: String,
        engineId: String,
    ): Pair<Int, File>
}
