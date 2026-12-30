package domain.model.ldrpid

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.boostrequest.Ds1LimitFile
import domain.model.boostrequest.LoadConversion
import domain.model.boostrequest.LoadRequestFile
import domain.model.boostrequest.RequestConditions
import domain.model.boostrequest.valueOrNull

/**
 * Maximum relative boost pressure the open calibration requests, in the pressure scale of `KFLDIMX`
 * (`physical hPa * pressureUnit`). Used so a `KFLDIMX` load axis reaches the calibration's request without
 * overflowing what the axis can store.
 */
object FileBoostRequest {
    private const val STANDARD_BARO_HPA = 1013.25
    private const val STANDARD_IAT_C = 20.0
    private const val DEFAULT_KFURL = 0.106

    fun maxRelativeMbar(
        platform: EcuPlatform,
        tables: List<Pair<TableDefinition, Map3d>>,
        selectedMaps: Map<String, MapAssignment> = emptyMap(),
        hack5120: Boolean = false,
        pressureUnit: Double = 1.0,
        baroPhysicalHpa: Double = STANDARD_BARO_HPA,
    ): Double? {
        if (tables.isEmpty() || !pressureUnit.isFinite() || pressureUnit <= 0.0) return null
        val maxPhysicalRelative = when (platform) {
            EcuPlatform.MED17 -> maxMed17RelativeMbar(tables, baroPhysicalHpa)
            EcuPlatform.ME7, EcuPlatform.MED9 -> maxLoadBasedRelativeMbar(
                platform, tables, selectedMaps, hack5120, baroPhysicalHpa
            )
            else -> null
        } ?: return null
        val scaled = maxPhysicalRelative * pressureUnit
        return scaled.takeIf { it.isFinite() && it > 0.0 }
    }

    private fun maxMed17RelativeMbar(
        tables: List<Pair<TableDefinition, Map3d>>,
        baroPhysicalHpa: Double,
    ): Double? {
        val file = Ds1LimitFile.resolve(tables)
        if (file.boost.isEmpty()) return null
        val ceilingAbs = file.ceiling.valueOrNull()?.mbar?.takeIf { it.isFinite() && it > baroPhysicalHpa }
        var maxAbs = Double.NEGATIVE_INFINITY
        for (table in file.boost.values) {
            for (r in table.rpm.indices) {
                val rawAbs = table.mbarAt(table.ratios, r, baroPhysicalHpa)
                if (!rawAbs.isFinite()) continue
                val cappedAbs = if (ceilingAbs != null) minOf(rawAbs, ceilingAbs) else rawAbs
                if (cappedAbs > maxAbs) maxAbs = cappedAbs
            }
        }
        if (!maxAbs.isFinite()) return null
        return (maxAbs - baroPhysicalHpa).takeIf { it > 0.0 }
    }

    private fun maxLoadBasedRelativeMbar(
        platform: EcuPlatform,
        tables: List<Pair<TableDefinition, Map3d>>,
        selectedMaps: Map<String, MapAssignment>,
        hack5120: Boolean,
        baroPhysicalHpa: Double,
    ): Double? {
        val file = LoadRequestFile.resolve(platform, tables, selectedMaps, hack5120)
        val ldrxn = file.ldrxn.valueOrNull() ?: return null
        val ceiling = file.ceiling.valueOrNull()
        val conversion = LoadConversion(
            file,
            RequestConditions(
                baroMbar = baroPhysicalHpa,
                intakeC = STANDARD_IAT_C,
                kfurl = DEFAULT_KFURL,
                useTableKfurl = true,
            )
        )
        var maxRel = Double.NEGATIVE_INFINITY
        for (i in ldrxn.rpm.indices) {
            val rpm = ldrxn.rpm[i]
            val load = ldrxn.values[i]
            val gauge = conversion.gaugeMbarAt(load, rpm)
            if (!gauge.isFinite()) continue
            val capped = if (ceiling != null) {
                val ceilingAbs = ceiling.ratioAt(ceiling.ratios, rpm, STANDARD_IAT_C) * baroPhysicalHpa
                if (ceilingAbs.isFinite()) minOf(gauge, ceilingAbs - baroPhysicalHpa) else gauge
            } else gauge
            if (capped > maxRel) maxRel = capped
        }
        return maxRel.takeIf { it.isFinite() && it > 0.0 }
    }
}
