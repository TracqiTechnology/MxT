package domain.model.carcheck

import data.adapter.WriteCommitObservable
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.port.BinCopyRefused
import domain.port.BinWriteGateway
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import replay.RawXdf
import support.TestCarFixture
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CarCheckTest {
    @TempDir
    lateinit var dir: File

    private val stockBin = File("example/motronic/06A906018CG.bin")
    private val stockXdf = File("example/motronic/06A906018CG.xdf")

    @Test
    fun `public 06A906018CG MLHFM reads and writes back without touching the source or draft`() = runBlocking {
        val bin = stockBin.copyTo(File(dir, "source.bin"))
        val xdf = stockXdf.copyTo(File(dir, "source.xdf"))
        TestCarFixture(File(dir, "store")).use { fixture ->
            val opened = fixture.openCar(EcuPlatform.MOTRONIC, bin, xdf, openDraft = true)
            val source = bin.readBytes()
            val draft = requireNotNull(opened.draft).binFile
            val r0 = requireNotNull(opened.r0Bin)
            val draftBytes = draft.readBytes()
            val r0Bytes = r0.readBytes()
            val raw = RawXdf(xdf).tables.single()
            assertEquals("MLHFM", raw.name)
            assertEquals(1600L, raw.z.raw(source, 0, 0))
            assertEquals(6987L, raw.z.raw(source, 255, 0))

            val delegate = fixture.binWriter
            val observable = assertIs<WriteCommitObservable>(delegate)
            val count = delegate.commitCount.value
            val checksum = delegate.lastChecksumStatus.value
            val events = mutableListOf<File>()
            val copies = mutableListOf<File>()
            val writer = object : BinWriteGateway by delegate {
                override fun writeBatchToCheckCopy(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
                    copies += file
                    assertEquals(File(System.getProperty("java.io.tmpdir")).canonicalFile, file.canonicalFile.parentFile)
                    delegate.writeBatchToCheckCopy(file, writes)
                    val written = file.readBytes()
                    assertEquals(1600L, raw.z.raw(written, 0, 0))
                    assertEquals(6987L, raw.z.raw(written, 255, 0))
                }
            }
            val listener: (data.adapter.FileBinWriteGateway.WriteCommitStamp) -> Unit = { events += it.file }
            observable.addWriteCommitListener(listener)
            try {
                val definition = fixture.tables.single().first
                val result = assertIs<CarCheckResult.Checked>(checkCarMaps(draft, listOf(definition, definition), writer))
                assertEquals(mapOf(definition to MapWriteBack.WrittenBack), result.maps)
                assertEquals(1, result.writtenBack)
                assertEquals(1, copies.size, "Two steps owning MLHFM must share a single check")
                assertFalse(copies.single().exists())

                val pair = fixture.tables.single()
                val arbitraryCarFile = bin.copyTo(File(fixture.store.carDir(opened.car.id), "mxt-car-check-unsafe.bin"))
                for (protected in listOf(draft, r0, arbitraryCarFile, bin)) {
                    val protectedBefore = protected.readBytes()
                    assertFailsWith<BinCopyRefused> { delegate.writeBatchToCheckCopy(protected, listOf(pair)) }
                    assertContentEquals(protectedBefore, protected.readBytes())
                }
                assertContentEquals(source, bin.readBytes())
                assertContentEquals(draftBytes, draft.readBytes())
                assertContentEquals(r0Bytes, r0.readBytes())
                assertEquals(count, delegate.commitCount.value)
                assertEquals(checksum, delegate.lastChecksumStatus.value)
                assertTrue(events.isEmpty())
            } finally {
                observable.removeWriteCommitListener(listener)
            }
        }
    }

    @Test
    fun `the only map's refusal remains a per-map result`() = runBlocking {
        val xdf = File(dir, "only-map.xdf").apply {
            val equation = Regex("""(id="z".*?<MATH equation=")[^"]*""", RegexOption.DOT_MATCHES_ALL)
            val original = stockXdf.readText()
            assertTrue(equation.containsMatchIn(original))
            writeText(equation.replace(original) { it.groupValues[1] + "Math.sqrt(X)" })
        }
        TestCarFixture(File(dir, "store")).use { fixture ->
            fixture.openCar(EcuPlatform.MOTRONIC, stockBin, xdf)
            val definition = fixture.tables.single().first
            val result = assertIs<CarCheckResult.Checked>(checkCarMaps(stockBin, listOf(definition), fixture.binWriter))
            assertEquals(0, result.writtenBack)
            val refusal = assertIs<MapWriteBack.Failed>(result.maps.values.single()).reason
            assertTrue(refusal.startsWith("Refusing to write 'MLHFM'"), refusal)
            assertTrue(refusal.contains("non-linear or non-invertible"), refusal)
        }
    }

    @Test
    fun `a changed map byte in the verified copy is reported as a failure`() = runBlocking {
        TestCarFixture(File(dir, "store")).use { fixture ->
            fixture.openCar(EcuPlatform.MOTRONIC, stockBin, stockXdf)
            val definition = fixture.tables.single().first
            val original = stockBin.readBytes()
            val raw = RawXdf(stockXdf).tables.single()
            val delegate = fixture.binWriter
            val writer = object : BinWriteGateway by delegate {
                override fun writeBatchToCheckCopy(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
                    delegate.writeBatchToCheckCopy(file, writes)
                    RandomAccessFile(file, "rw").use { copy ->
                        val offset = checkNotNull(raw.z.address).toLong()
                        copy.seek(offset)
                        val firstByte = copy.readUnsignedByte()
                        copy.seek(offset)
                        copy.write(firstByte xor 1)
                    }
                }
            }
            val checked = assertIs<CarCheckResult.Checked>(checkCarMaps(stockBin, listOf(definition), writer))
            assertEquals(MapWriteBack.Failed("bytes changed"), checked.maps[definition])
            assertContentEquals(original, stockBin.readBytes())
        }
    }

    @Test
    fun `an equation and a partial overlap report writer refusals while another map passes`() = runBlocking {
        val bin = stockBin.copyTo(File(dir, "edited.bin"))
        val xdf = File(dir, "edited.xdf").apply {
            writeText(stockXdf.readText().replace(
                "</XDFFORMAT>",
                scalar("FGAT0", "0x6A37", "Math.sqrt(X)") +
                    scalar("KHFM", "0x7554", "X + (X > 1000 ? 1 : 0)") + "</XDFFORMAT>",
            ))
        }
        TestCarFixture(File(dir, "errors")).use { fixture ->
            fixture.openCar(EcuPlatform.MOTRONIC, bin, xdf)
            val tables = fixture.awaitCalibrationState { it.tables.size == 3 }.tables
            val before = bin.readBytes()
            val attempts = mutableListOf<List<String>>()
            val delegate = fixture.binWriter
            val writer = object : BinWriteGateway by delegate {
                override fun writeBatchToCheckCopy(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
                    attempts += writes.map { it.first.tableName }
                    delegate.writeBatchToCheckCopy(file, writes)
                }
            }
            val maps = tables.map { it.first }.associateBy { it.tableName }
            val checked = assertIs<CarCheckResult.Checked>(
                checkCarSteps(
                    bin,
                    listOf(listOf(maps.getValue("MLHFM")), listOf(maps.getValue("FGAT0"), maps.getValue("KHFM"))),
                    writer,
                ),
            )
            assertEquals(
                listOf(
                    listOf("MLHFM", "FGAT0", "KHFM"), listOf("MLHFM"),
                    listOf("FGAT0", "KHFM"), listOf("FGAT0"), listOf("KHFM"),
                ),
                attempts,
            )
            val byName = checked.maps.mapKeys { it.key.tableName }
            assertEquals(MapWriteBack.WrittenBack, byName["MLHFM"])
            assertTrue(assertIs<MapWriteBack.Failed>(byName["FGAT0"]).reason.contains("non-linear or non-invertible"))
            val overlap = assertIs<MapWriteBack.Failed>(byName["KHFM"]).reason
            assertTrue(overlap.contains("MLHFM") && overlap.contains("partial overlaps"), overlap)
            assertContentEquals(before, bin.readBytes())
        }
    }

    private fun scalar(name: String, address: String, equation: String) = """
        <XDFTABLE><title>$name</title>
          <XDFAXIS id="z">
            <EMBEDDEDDATA mmedaddress="$address" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1"/>
            <MATH equation="$equation"><VAR id="X"/></MATH>
          </XDFAXIS>
        </XDFTABLE>
    """.trimIndent()
}
