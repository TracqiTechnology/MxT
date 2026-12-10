package data.parser.xdf

data class TableDefinition(
    val tableName: String,
    val tableDescription: String,
    val xAxis: AxisDefinition?,
    val yAxis: AxisDefinition?,
    val zAxis: AxisDefinition,
    /**
     * True only for a WinOLS KP map whose layout came from the legacy heuristic scan rather than a counted v2 record;
     * false for counted KP definitions and for XDF, CSV, and A2L definitions. See [data.parser.kp.KpMapDefinition.addressNote].
     */
    val kpAddressNote: Boolean = false
) {
    override fun toString(): String {
        return if (tableDescription.isEmpty()) tableName
        else "$tableName: $tableDescription - ${zAxis.unit}"
    }
}
