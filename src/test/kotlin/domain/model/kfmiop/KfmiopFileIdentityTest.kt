package domain.model.kfmiop

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.kp.KpHintParser
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ui.screens.kfmiop.KfmiopAxisConvention
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class KfmiopFileIdentityTest {
    private data class Sample(val bin: String, val definition: String, val platform: EcuPlatform = EcuPlatform.ME7)

    @Test
    fun `file targets preserve every KFMIOP byte on bundled ME7 and MED9 files`(@TempDir dir: File) {
        val xdf = "me7/xdf/8D0907551M-20190711.xdf"
        val xdf16 = "me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"
        val stock = "me7/bin/8D0907551M-0002.bin"
        val samples = listOf(
            Sample(stock, xdf),
            Sample(stock, "me7/kp/8D0907551M-20190711.kp"),
            Sample("me7/bin/8D0907551M-0002 (16Bit KFZW).bin", xdf16),
            Sample("me7/bin/8D0907551M-0002 (stock MAP 5120).bin", xdf),
            Sample("me7/bin/8D0907551M-002_5120-stock_map-nyet.bin", xdf),
            Sample("me7/xdf/8D0907551M-0002 (stock MAP 5120 16Bit KFZW).bin", xdf16),
            Sample("med9/MED9_STOCK.bin", "med9/1K090711S.xdf", EcuPlatform.MED9),
        )

        for ((index, sample) in samples.withIndex()) {
            val source = File("example", sample.bin)
            val definitionsFile = File("example", sample.definition)
            val definitions = if (definitionsFile.extension == "kp") {
                val (_, definitions) = KpHintParser.parseFileFull(definitionsFile)
                BinParser.mergeDefinitions(emptyList(), emptyList(), definitions)
            } else definitionsFile.inputStream().use { XdfParser.parseToList(it).second }
            val label = "${source.name} + ${definitionsFile.name}"
            val definition = assertNotNull(definitions.firstOrNull {
                it.tableName == "KFMIOP" || it.tableName.endsWith("(KFMIOP)")
            }, label)
            val draft = source.copyTo(File(dir, "$index.bin"))
            val originalBytes = draft.readBytes()
            val fileMap = draft.inputStream().use { BinParser.parseToList(it, listOf(definition)).single().second }
            val rpmOnX = KfmiopAxisConvention.storedRpmOnX(definition, sample.platform)
            val normalized = KfmiopAxisConvention.normalize(fileMap, rpmOnX)
            val peak = normalized.zAxis.maxOf { it.max() }
            val top = normalized.xAxis.last()
            val result = assertNotNull(Kfmiop.calculateKfmiop(normalized, 100.0 * (top / peak), top), label).outputKfmiop

            val write = KfmiopAxisConvention.denormalize(result, rpmOnX)
            BinWriter.writeBatch(draft, listOf(definition to write))
            val readback = draft.readBytes()
            val firstDifference = originalBytes.indices.firstOrNull { originalBytes[it] != readback[it] }
            assertTrue(originalBytes.contentEquals(readback), "$label changed the BIN at offset $firstDifference")
            assertContentEquals(normalized.xAxis, result.xAxis, label)
            normalized.zAxis.indices.forEach { assertContentEquals(normalized.zAxis[it], result.zAxis[it], "$label, row $it") }
        }
    }
}
