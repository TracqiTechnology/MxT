package data.logger.uds

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UdsDefaultScanRangesTest {

    @Test
    fun `DEFAULT_SCAN_RANGES covers VAG MED17 and ISO DID pages while skipping empty 65k desert`() {
        val normalized = StandardUdsDids.normalizeDidRanges(StandardUdsDids.DEFAULT_SCAN_RANGES)
        assertEquals(StandardUdsDids.DEFAULT_SCAN_RANGES, normalized, "DEFAULT_SCAN_RANGES must be pre-sorted and non-overlapping")
        val totalDids = normalized.sumOf { it.last - it.first + 1 }
        assertTrue(totalDids in 8_000..12_500, "Expected ~10.4k active VAG/ISO DIDs instead of 65,536, got $totalDids")

        fun covers(did: Int): Boolean = normalized.any { did in it }
        for (mustCover in intArrayOf(0x00FD, 0x02ED, 0x0601, 0x1010, 0x10E2, 0x10E9, 0x11F1, 0x159F, 0x1869, 0x2001, 0x2497, 0x2CD7, 0x3957, 0x3FBD, 0x4483, 0x4F3B, 0x5831, 0xF187, 0xF1DF, 0xF40C, 0xF470, 0xF601, 0xF804)) {
            assertTrue(covers(mustCover), String.format("DEFAULT_SCAN_RANGES must cover 0x%04X", mustCover))
        }
        for (mustSkip in intArrayOf(0x0010, 0x6000, 0x8000, 0xB000, 0xE000, 0xF000, 0xFFFE)) {
            assertFalse(covers(mustSkip), String.format("DEFAULT_SCAN_RANGES must skip empty page DID 0x%04X", mustSkip))
        }
    }
}
