package domain.session

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.ldrpid.IlimitChannels
import domain.model.ldrpid.IlimitMaps
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import domain.model.pidgains.SteadyGainMaps
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot
import ecu.api.EcuMapCatalog

fun resolvePidGainMaps(
    tables: List<FlowTable>,
    catalog: EcuMapCatalog,
    hack5120: Boolean,
    assigned: (CalibrationMapSlot) -> FlowTable?,
): Pair<List<PidGainEntry>, Map<String, EcuMapCatalog.NormalizedPidMap>> {
    val entries = buildList {
        // Dynamic P: ME7/MED9 LDRQ0DY, or MED17 KFLDRQ0.
        val q0 = resolveScaledView(assigned(CalibrationMapSlot.KFLDRQ0), tables, hack5120)
        val dy0 = Me7ProtectionMaps.resolve(tables, Me7MapSpec.LDRQ0DY, hack5120)
            ?: tables.firstOrNull { (d, m) -> SteadyGainMaps.matchesSymbol(d, "LDRQ0DY") && m.zAxis.any { it.isNotEmpty() } }
        when {
            dy0 != null -> add(PidGainEntry(dy0.first.tableName.trim(), PidGainRole.DYNAMIC_P, dy0))
            q0 != null -> add(PidGainEntry("KFLDRQ0", PidGainRole.DYNAMIC_P, q0))
        }
        // Dynamic I: 2D KFLDRQ1 or 1D LDRQ1DY (load-step I-gain).
        val q1 = resolveScaledView(assigned(CalibrationMapSlot.KFLDRQ1), tables, hack5120)
        val dy1 = Me7ProtectionMaps.resolve(tables, Me7MapSpec.LDRQ1DY, hack5120)
            ?: tables.firstOrNull { (d, m) -> SteadyGainMaps.matchesSymbol(d, "LDRQ1DY") && m.zAxis.any { it.isNotEmpty() } }
        when {
            q1 != null -> add(PidGainEntry("KFLDRQ1", PidGainRole.DYNAMIC_I, q1))
            dy1 != null -> add(PidGainEntry(dy1.first.tableName.trim(), PidGainRole.DYNAMIC_I, dy1))
        }
        // Dynamic D: KFLDRQ2.
        val q2 = resolveScaledView(assigned(CalibrationMapSlot.KFLDRQ2), tables, hack5120)
            ?: Me7ProtectionMaps.resolve(tables, Me7MapSpec.KFLDRQ2, hack5120)
        if (q2 != null) add(PidGainEntry("KFLDRQ2", PidGainRole.DYNAMIC_D, q2))
    }

    val norm = catalog.normalizeOptimizerMaps(
        mapList = tables,
        kfldimxPair = null,
        kfurlPair = null,
        kfldrq0Pair = entries.firstOrNull { it.role == PidGainRole.DYNAMIC_P && it.table.second.xAxis.size > 1 && it.table.second.yAxis.size > 1 }?.table,
        kfldrq1Pair = entries.firstOrNull { it.role == PidGainRole.DYNAMIC_I && it.table.second.xAxis.size > 1 && it.table.second.yAxis.size > 1 }?.table,
        kfldrq2Pair = entries.firstOrNull { it.role == PidGainRole.DYNAMIC_D }?.table,
        hack5120 = hack5120,
        autoDetect5120FromBin = false,
        preferExplicitPairs = true
    )
    val normalizedPidMaps = buildMap {
        for (entry in entries) {
            val nm = when (entry.role) {
                PidGainRole.DYNAMIC_P -> if (entry.table.second.xAxis.size > 1 && entry.table.second.yAxis.size > 1) norm.kfldrq0 else null
                PidGainRole.DYNAMIC_I -> if (entry.table.second.xAxis.size > 1 && entry.table.second.yAxis.size > 1) norm.kfldrq1 else null
                PidGainRole.DYNAMIC_D -> norm.kfldrq2
            }
            if (nm != null && nm.forAnalysis != null) put(entry.symbol, nm)
        }
    }

    return entries to normalizedPidMaps
}

private fun resolveScaledView(
    chosen: FlowTable?,
    tables: List<FlowTable>,
    hack5120: Boolean
): FlowTable? {
    if (chosen == null) return null
    val (def, _) = chosen
    val addr = def.zAxis.address
    val name = def.tableName.trim()
    val sameAddrViews = tables.filter { (d, m) ->
        d.tableName.trim().equals(name, ignoreCase = true) &&
            d.zAxis.address == addr &&
            m.zAxis.any { it.isNotEmpty() } &&
            !Me7ProtectionMaps.isAxisOrPointerTable(d)
    }
    if (sameAddrViews.size <= 1) return chosen
    return if (hack5120) {
        sameAddrViews.minByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: Double.POSITIVE_INFINITY } ?: chosen
    } else {
        sameAddrViews.maxByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: 0.0 } ?: chosen
    }
}

fun calculateDynamicPidOptimizer(
    values: Map<Header, List<Double>>,
    entries: List<PidGainEntry>,
    normalizedPidMaps: Map<String, EcuMapCatalog.NormalizedPidMap>,
    drl: Map3d,
    imx: Map3d,
    family: EcuPlatform,
    writer: BinWriteGateway,
    ilimitMaps: IlimitMaps = IlimitMaps.EMPTY,
    ilimitChannels: IlimitChannels = IlimitChannels.EMPTY,
    runFileKfldimxByRow: List<Map3d?> = emptyList(),
    dutyStepPct: Double = 0.005,
    minThrottleAngle: Double = 80.0,
): domain.model.optimizer.PidGainOptimizer.PidOptimizationResult? {
    fun normFor(role: PidGainRole): EcuMapCatalog.NormalizedPidMap? =
        entries.firstOrNull { it.role == role }?.let { normalizedPidMaps[it.symbol] }

    fun gain(role: PidGainRole) = entries.firstOrNull {
        it.role == role && (role == PidGainRole.DYNAMIC_D || role == PidGainRole.DYNAMIC_I ||
            (it.table.second.xAxis.size > 1 && it.table.second.yAxis.size > 1))
    }?.let { entry ->
        val (definition, map) = entry.table
        val norm = normalizedPidMaps[entry.symbol]
        val analysis = norm?.forAnalysis ?: map
        val zScale = norm?.zScale ?: 1.0
        PidGainMap(analysis, writer.encodableRange(definition.zAxis)?.endInclusive?.times(zScale))
    }
    val rawOpt = optimizePidGains(
        values = values,
        q0 = gain(PidGainRole.DYNAMIC_P),
        q1 = gain(PidGainRole.DYNAMIC_I),
        q2 = gain(PidGainRole.DYNAMIC_D),
        kfldrl = drl,
        kfldimx = imx,
        platform = family,
        ilimitMaps = ilimitMaps,
        ilimitChannels = ilimitChannels,
        runFileKfldimxByRow = runFileKfldimxByRow,
        dutyStepPct = dutyStepPct,
        minThrottleAngle = minThrottleAngle,
    )
    val normP = normFor(PidGainRole.DYNAMIC_P)
    val normI = normFor(PidGainRole.DYNAMIC_I)
    val normD = normFor(PidGainRole.DYNAMIC_D)
    val denormOpt = rawOpt?.copy(
        suggestedKfldrq0 = rawOpt.suggestedKfldrq0?.let { normP?.writeDenormalize(it) ?: it },
        suggestedKfldrq1 = rawOpt.suggestedKfldrq1?.let { normI?.writeDenormalize(it) ?: it },
        suggestedKfldrq2 = rawOpt.suggestedKfldrq2?.let { normD?.writeDenormalize(it) ?: it },
        kfldrq0Delta = rawOpt.kfldrq0Delta?.let { normP?.denormalizeDelta(it) ?: it },
        kfldrq1Delta = rawOpt.kfldrq1Delta?.let { normI?.denormalizeDelta(it) ?: it },
        kfldrq2Delta = rawOpt.kfldrq2Delta?.let { normD?.denormalizeDelta(it) ?: it },
        kfldrq1UpperLimits = rawOpt.kfldrq1UpperLimits?.let { normI?.writeDenormalize(it) ?: it },
    )
    return denormOpt
}
