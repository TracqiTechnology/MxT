package data.parser.xdf

data class TableDefinition(
    val tableName: String,
    val tableDescription: String,
    val xAxis: AxisDefinition?,
    val yAxis: AxisDefinition?,
    val zAxis: AxisDefinition,
    /** Set only for a WinOLS KP map whose own name carries an "(AR …)" note; see [data.parser.kp.KpMapDefinition]. */
    val kpAddressNote: Boolean = false
) {
    override fun toString(): String {
        return if (tableDescription.isEmpty()) tableName
        else "$tableName: $tableDescription - ${zAxis.unit}"
    }
}
