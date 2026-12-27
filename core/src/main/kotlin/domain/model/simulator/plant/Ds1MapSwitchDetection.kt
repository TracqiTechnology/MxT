package domain.model.simulator.plant

/**
 * The DS1 bank and slot most WOT samples ran (all samples when no log has WOT). The two are
 * voted on as one pair, so logs on different fuels never yield a bank and slot that no log ran.
 */
fun detectDs1MapSwitchLabel(samplesByLog: List<List<EngineLogSample>>, fallbackLabel: String): String {
    val fallbackBank = if (fallbackLabel.startsWith("Ethanol", ignoreCase = true)) "Ethanol" else "Gasoline"
    val fallbackSlot = fallbackLabel.substringAfterLast(' ').toIntOrNull()?.coerceIn(0, 9) ?: 0
    val overallBank = ds1BankOf(samplesByLog.flatten())

    val slotSamples = samplesByLog.flatMap { log ->
        val bank = ds1BankOf(log) ?: overallBank ?: fallbackBank
        log.filter { it.mapSwitch in 0..9 }.map { sample -> (bank to sample.mapSwitch) to sample.isWot }
    }
    val detected = slotSamples.filter { (_, isWot) -> isWot }.ifEmpty { slotSamples }
        .groupingBy { (bankAndSlot, _) -> bankAndSlot }
        .eachCount()
        .entries
        .maxWithOrNull(compareBy<Map.Entry<Pair<String, Int>, Int>> { it.value }.thenBy { it.key.second })
        ?.key

    if (detected == null && overallBank == null) return fallbackLabel
    val (bank, slot) = detected ?: ((overallBank ?: fallbackBank) to fallbackSlot)
    return "$bank $slot"
}

/**
 * Fuel bank of [samples] by median ethanol over every sample, as [EnginePlantCalibrator.calibrate]
 * computes it, so a log's auto-detected bank and its fuel-mismatch diagnostics never disagree.
 */
private fun ds1BankOf(samples: List<EngineLogSample>): String? {
    val sorted = samples.map { it.ethanolPct }.filter { it.isFinite() && it in 0.0..100.0 }.sorted()
    if (sorted.isEmpty()) return null
    val mid = sorted.size / 2
    val median = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    return if (median >= 50.0) "Ethanol" else "Gasoline"
}
