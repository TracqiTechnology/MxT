package domain.model.me7

import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import replay.BinSweepPairs
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File

/** Counts only: test reports are public. */
@RequiresPrivateTestData
class Me7PrivateChecksumTest {

    @Test
    fun privateImages() {
        val manifest = Json.parseToJsonElement(File("tools/private-test-data/med17-test-data-v1.json").readText())
            .jsonObject.getValue("files").jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content }
        val swept = BinSweepPairs.all.filter { it.platform == "ME7" }.map { it.binPath }.toSet()
        val images = manifest.filter { it in swept }
        assertEquals(1, images.size)
        assertEquals(manifest.count { it.startsWith("example/me7/") && it.endsWith(".bin") }, images.size)

        val reports = images.map { Me7Checksum.verifyFile(PrivateTestData.file(it)) }
        assertEquals(1, reports.count { it.supported && it.monitoringMultipointBlocks.isNotEmpty() })
        assertEquals(0, reports.count { it.warnings.isNotEmpty() })
    }
}
