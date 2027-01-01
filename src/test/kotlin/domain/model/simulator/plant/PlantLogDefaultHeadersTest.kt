package domain.model.simulator.plant

import data.adapter.ParserLogSessionRepository
import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import domain.port.DefaultDispatcherProvider
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.assertEquals

class PlantLogDefaultHeadersTest {
    @Test
    fun `default names preserve every public example log sample`() = runBlocking {
        val root = File("example")
        val files = listOf("me7/logs", "med9/logs")
            .flatMap { File(root, it).walkTopDown().filter { f -> f.isFile && f.extension == "csv" }.toList() }
            .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
        assertEquals(16, files.size)

        val digest = MessageDigest.getInstance("SHA-256")
        ParserLogSessionRepository(DefaultDispatcherProvider, { LogHeaderConfig.DEFAULT }).use { repo ->
            for (file in files) {
                digest.update((file.relativeTo(root).invariantSeparatorsPath + "\n").toByteArray())
                repo.loadIntakeTempRows(listOf(file), if (file.relativeTo(root).startsWith("med9")) EcuPlatform.MED9 else EcuPlatform.ME7) { false }.forEach {
                    // EngineLogSample's data class text covers all fields, including RawObservations.
                    digest.update((it.sample.toString() + "\n").toByteArray())
                }
            }
        }
        // Captured from the clean production code at 0376349309498d04f47b60c67265f6d5fac25e80.
        assertEquals("14056172b43f7126124f936daf082c7b023bd384ef341c56a8150e3a3a4457ed", HexFormat.of().formatHex(digest.digest()))
    }
}
