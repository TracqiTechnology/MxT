package domain.model.me7

import data.fixtures.ContributedFixtures
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** Counts only: test reports are public. */
@Tag("contributed-fixture")
class Me7ContributedChecksumTest {

    @Test
    fun contributedImages() {
        val reports = ContributedFixtures.paths.filter { it.endsWith(".bin") }
            .map { Me7Checksum.verifyFile(ContributedFixtures.file(it)) }
        assertEquals(1, reports.size)
        assertEquals(0, reports.count { it.warnings.isNotEmpty() })
    }
}
