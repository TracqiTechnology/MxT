package ui.screens.fueltrim

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Tag
import support.PrivateTestData
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Bug #6 E2E-4: the core apply-to-all flow of [FuelTrimRealWiringE2EBase] on
 * the tuned 404E Stage 1 BIN from the hash-checked private MED17 corpus, through
 * the same real wiring (ReplayHarness.open / ensureStarted; collectors never
 * stopped).
 *
 * Only @Tag("internal-fixture"), never "replay": JUnit tags are inherited and
 * add up, and only `internalFixtureTest` forwards the corpus root
 * (`mxt.internal.fixtures`). That task refuses to start without a root holding
 * mxt-fixtures/med17-corpus-v1.json, and its installPrivateTestData step
 * installs the 404E XDF and DS1 logs from the same root, so a missing corpus or
 * missing test data is a failure here, never a skip.
 */
@Tag("internal-fixture")
class FuelTrimTunedBinE2ETest : FuelTrimRealWiringE2EBase() {

    @Test
    fun `E2E-4 tuned 404E Stage 1 BIN - apply to all through the same flow`() {
        assertTrue(
            PrivateTestData.installed,
            "internalFixtureTest must install the private MED17 test data (404E XDF, DS1 logs) " +
                "from the corpus root's mxt-fixtures/med17-test-data"
        )
        wireApp(resolveTunedStage1Bin())
        runCoreApplyToAllFlow()
    }

    /**
     * Resolves the tuned Stage 1 404E BIN from the corpus root internalFixtureTest
     * passes as system property `mxt.internal.fixtures`, checked against the
     * reviewed manifest hash.
     */
    private fun resolveTunedStage1Bin(): File {
        val rootPath = assertNotNull(
            System.getProperty("mxt.internal.fixtures")?.takeIf { it.isNotBlank() },
            "mxt.internal.fixtures is not set: run through ./gradlew internalFixtureTest -PmxtInternalFixtures=…"
        )
        val root = File(rootPath)
        val manifest = File(root, "mxt-fixtures/med17-corpus-v1.json")
        assertTrue(manifest.isFile, "Private fixture manifest is missing: ${manifest.path}")

        val json = Json.parseToJsonElement(manifest.readText()).jsonObject
        assertEquals(1, json.getValue("schemaVersion").jsonPrimitive.content.toInt())
        val entry = json.getValue("tunedBinaries").jsonArray
            .map { it.jsonObject }
            .firstOrNull { item ->
                item.getValue("path").jsonPrimitive.content ==
                    "med17/OTS tunes/404E/MED17_1_62_OTS Stage 1 91 93 100 104 octane.bin"
            } ?: error("Stage 1 404E BIN missing from the corpus manifest")
        assertEquals("404E", entry.getValue("xdfVariant").jsonPrimitive.content)

        val file = File(root, entry.getValue("path").jsonPrimitive.content)
        assertTrue(file.isFile, "Tuned 404E Stage 1 BIN is missing: ${file.path}")
        val expectedSha = entry.getValue("sha256").jsonPrimitive.content
        assertEquals(expectedSha, sha256(file), "tuned BIN hash must match the reviewed manifest")
        return file
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
