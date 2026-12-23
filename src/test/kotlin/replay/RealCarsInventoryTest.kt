package replay

import org.junit.jupiter.api.Tag
import support.RequiresPrivateTestData
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every BIN and every definition in the repository, the private test data and (with `-PtuneCars=corpus` or `all`) the
 * private corpus is driven by a tuning session, or is named in [RealCars.leftOut] with the reason it cannot be. A new
 * file, or a car dropped from the list, fails here. Files are compared by content: some are kept in two places.
 */
@Tag("real-tune")
@RequiresPrivateTestData
class RealCarsInventoryTest {

    @Test
    fun `every BIN and definition is tuned, or says why not`() {
        val withCorpus = System.getProperty("mxt.tune.cars", "bundled") != "bundled"
        val root = ReplayTestBase.PROJECT_ROOT
        val internal = System.getProperty("mxt.internal.fixtures")?.let(::File)
        val places = listOf("example", "binaries", "src/test/resources").map { File(root, it) } +
            listOfNotNull(internal?.let { if (withCorpus) it else File(it, "mxt-fixtures/med17-test-data") })
        val driven = (BinSweepPairs.all + if (withCorpus) RealCars.corpus else emptyList()).flatMap { listOf(it.bin, it.xdf) }.map(::hash).toSet()

        val files = places.flatMap { place ->
            place.walkTopDown().onEnter { it.name !in setOf(".git", "build", ".gradle") }
                .filter { it.isFile && it.extension.lowercase() in setOf("bin", "ori", "xdf", "kp") }
        }
        assertTrue(files.size >= 30, "only ${files.size} BINs and definitions found under $places")
        val forgotten = files.filter { it.name !in RealCars.leftOut && hash(it) !in driven }
        assertEquals(emptyList(), forgotten.map { it.path }, "no tuning session loads these")
    }

    private fun hash(file: File): String = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
}
