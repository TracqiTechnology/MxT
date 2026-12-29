package domain.model.fueltrim

/**
 * Parsed metadata for an rk_w (fuel trim correction) table from XDF definitions.
 *
 * MED17 DS1 has multiple rk_w tables organized by:
 * - Fuel type (Gasoline/Ethanol)
 * - Map switch index (0-9)
 * - HO variant (HO1/HO2/HO3 = homogeneous injection strategy variants)
 *
 * Table name examples from real XDFs:
 *   "Rel fuel mass fac inj type corr HO1 Gasoline 0"
 *   "Rel fuel mass fac inj type corr HO2"
 *
 * Table description examples:
 *   "InjSys_RelMCorHom1_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --"
 *   "InjSys_RelMCorHom2_MAP rl_w(%) vs nmot_w(1/min) = --"
 */
data class RkwTableMetadata(
    val tableName: String,
    val tableDescription: String,
    val fuelType: FuelType,
    val mapSwitchIndex: Int,
    val hoVariant: Int,
    val isMapSwitch: Boolean,
    val displayLabel: String
) {
    enum class FuelType { GASOLINE, ETHANOL, UNKNOWN }

    companion object {
        /**
         * Parse metadata from an XDF table name and description.
         * Returns null if the table is not an rk_w table.
         */
        fun parse(tableName: String, tableDescription: String): RkwTableMetadata? {
            if (!isRkwTable(tableName, tableDescription)) return null

            val fuelType = parseFuelType(tableName, tableDescription)
            val mapSwitchIndex = parseMapSwitchIndex(tableName, tableDescription)
            val hoVariant = parseHoVariant(tableName, tableDescription)
            // Native HO tables also use the _MAP suffix. Only a fuel-specific variant
            // belongs to a DS1 switch bank (including the E0/E100 aliases).
            val isMapSwitch = fuelType != FuelType.UNKNOWN && FuelTrimAnalyzer.isMapSwitchTable(tableDescription)

            val displayLabel = buildDisplayLabel(fuelType, mapSwitchIndex, hoVariant, isMapSwitch)

            return RkwTableMetadata(
                tableName = tableName,
                tableDescription = tableDescription,
                fuelType = fuelType,
                mapSwitchIndex = mapSwitchIndex,
                hoVariant = hoVariant,
                isMapSwitch = isMapSwitch,
                displayLabel = displayLabel
            )
        }

        /**
         * Returns `true` when the table name or description indicate an rk_w
         * (relative fuel-mass correction) table.
         *
         * Two classes of false positive are explicitly excluded — both would let
         * bulk apply write fuel-trim multipliers into non-trim data:
         *  - axis helper tables ("… HO1 x rl_w(%)", description "x axis"): their
         *    z data IS the axis breakpoints — trim-writing them corrupts the axis;
         *  - tables that merely have rk_w as an *axis* (e.g. KFLBKAPP
         *    "nmot(1/min) vs rk_w(%)"): only a "= rk_w" map-variable reference in
         *    the description counts, not any mention of rk_w.
         */
        fun isRkwTable(tableName: String, tableDescription: String): Boolean {
            // Axis helper tables are never trim targets.
            if (tableDescription.equals("x axis", ignoreCase = true) ||
                tableDescription.equals("y axis", ignoreCase = true)
            ) return false

            // Funktionsrahmen MED17.1.62 text export, lines 1362729–1362764.
            // The full definitions also list split injection (404E_big.xdf:156951–157149)
            // and port injection (404H_big.xdf:176973) under the same RelMCor prefix.
            val symbols = CORRECTION_SYMBOL.findAll("$tableName $tableDescription").toList()
            if (symbols.isNotEmpty()) {
                return symbols.all { it.groupValues[1].lowercase() in HOMOGENEOUS_MODES }
            }
            return (tableName.contains("Rel fuel mass fac inj type corr", ignoreCase = true) &&
                HO_VARIANT_PATTERN.find(tableName)?.groupValues?.get(1) in setOf("1", "2", "3")) ||
                tableDescription.contains("= rk_w", ignoreCase = true)
        }

        private val CORRECTION_SYMBOL = Regex("""RelMCor([a-z0-9]+)""", RegexOption.IGNORE_CASE)
        private val HOMOGENEOUS_MODES = setOf("hom1", "hom2", "hom3")

        private fun parseFuelType(name: String, desc: String): FuelType {
            val combined = "$name $desc"
            return when {
                combined.contains("Gasoline", ignoreCase = true) -> FuelType.GASOLINE
                combined.contains("Ethanol", ignoreCase = true) -> FuelType.ETHANOL
                combined.contains("E100", ignoreCase = true) -> FuelType.ETHANOL
                combined.contains("E0", ignoreCase = true) -> FuelType.GASOLINE
                else -> FuelType.UNKNOWN
            }
        }

        private val MAP_SWITCH_INDEX_PATTERN =
            Regex("""(?:Gasoline|Ethanol)\s+(\d)""", RegexOption.IGNORE_CASE)

        private fun parseMapSwitchIndex(name: String, desc: String): Int {
            val combined = "$name $desc"
            val match = MAP_SWITCH_INDEX_PATTERN.find(combined)
            return match?.groupValues?.get(1)?.toIntOrNull() ?: -1
        }

        private val HO_VARIANT_PATTERN =
            Regex("""(?:HO|Hom)(\d)""", RegexOption.IGNORE_CASE)

        private fun parseHoVariant(name: String, desc: String): Int {
            val combined = "$name $desc"
            val match = HO_VARIANT_PATTERN.find(combined)
            return match?.groupValues?.get(1)?.toIntOrNull() ?: 1
        }

        private fun buildDisplayLabel(
            fuelType: FuelType,
            switchIdx: Int,
            ho: Int,
            isMapSwitch: Boolean
        ): String {
            val fuel = when (fuelType) {
                FuelType.GASOLINE -> "Gasoline"
                FuelType.ETHANOL -> "Ethanol"
                FuelType.UNKNOWN -> "Unknown"
            }
            val switchPart = if (switchIdx >= 0) " $switchIdx" else ""
            val msPart = if (isMapSwitch) " (MAP switch)" else ""
            return "$fuel$switchPart \u2014 HO$ho$msPart"
        }

        /**
         * Parse all rk_w tables from a list of (name, description) pairs.
         * Non-rk_w tables are filtered out.
         */
        fun parseAll(tables: List<Pair<String, String>>): List<RkwTableMetadata> {
            return tables.mapNotNull { (name, desc) -> parse(name, desc) }
        }
    }
}
