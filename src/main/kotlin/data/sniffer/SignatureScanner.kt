package data.sniffer

/**
 * Scans an unknown BIN for signature matches to discover RAM addresses.
 *
 * For each variable in the [SignatureDatabase], matches its signatures against
 * the target binary. Multiple signatures voting for the same address increase
 * confidence. Results are validated against the platform's RAM address range.
 */
object SignatureScanner {

    /**
     * Scan a target BIN for all variables in the signature database.
     *
     * @param targetBin Raw binary content of the target ECU flash
     * @param database Signature database built from a reference BIN
     * @return List of discovered variables with addresses and confidence scores
     */
    fun scan(targetBin: ByteArray, database: SignatureDatabase): List<SniffResult> {
        val platform = database.platform
        val results = mutableListOf<SniffResult>()
        val patternIndex = BinaryPatternIndex(targetBin)

        for ((varName, signatures) in database.signatures) {
            val candidateVotes = mutableMapOf<Long, Int>()
            var totalMatches = 0

            for (signature in signatures) {
                val matches = patternIndex.findMatches(signature)
                for (matchOffset in matches) {
                    val addressBytes = extractAddressBytes(targetBin, matchOffset, signature)
                    val address = SignatureBuilder.decodeAddress(addressBytes, platform)

                    // Validate: address must be in platform's RAM range
                    if (SignatureBuilder.isRamAddress(address, platform)) {
                        candidateVotes[address] = (candidateVotes[address] ?: 0) + 1
                        totalMatches++
                    }
                }
            }

            if (candidateVotes.isEmpty()) continue

            val bestAddress = candidateVotes.maxByOrNull { it.value }!!
            val agreementCount = bestAddress.value
            val confidence = if (totalMatches > 0) agreementCount.toDouble() / totalMatches else 0.0

            results.add(
                SniffResult(
                    variableName = varName,
                    discoveredAddress = bestAddress.key,
                    confidence = confidence,
                    matchCount = totalMatches,
                    agreementCount = agreementCount,
                    candidateAddresses = candidateVotes
                )
            )
        }

        return results.sortedByDescending { it.confidence }
    }

    /**
     * Extract address bytes from a match position using the signature's wildcard indices.
     */
    private fun extractAddressBytes(bin: ByteArray, matchOffset: Int, pattern: SignaturePattern): ByteArray {
        val addressWidth = pattern.addressByteIndices.size
        val result = ByteArray(addressWidth)
        for (i in 0 until addressWidth) {
            result[i] = bin[matchOffset + pattern.addressByteIndices[i]]
        }
        return result
    }
}
