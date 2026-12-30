package ecu.me7

import domain.model.CalibrationDefaults
import domain.model.platform.CalibrationPlatform
import domain.model.platform.CalibrationPlatformService
import data.parser.xdf.TableDefinition
import domain.model.simulator.coverage.SimulatorInput
import domain.model.simulator.coverage.SourcedMapCatalog
import domain.model.simulator.plant.EcuCalibrationSnapshot
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.model.kfvpdksd.Kfvpdksd
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7ProtectionMaps
import domain.model.wdkugdn.Wdkugdn
import domain.model.wdkugdn.WdkugdnInputs
import domain.port.CalibrationMapSlot
import ecu.api.EcuMapCatalog
import ecu.api.EcuMapCatalog.MapSlot
import ecu.api.EcuMapCatalog.PlatformSnapshotMaps
import ecu.api.EcuMapCatalog.SnapshotResolutionContext
import java.util.Locale

/**
 * Authoritative map catalog & snapshot resolver for Bosch ME7.x.
 */
object Me7MapCatalog : EcuMapCatalog, SourcedMapCatalog {

    override val setupSlots: List<MapSlot> = listOf(
        MapSlot("KRKTE", CalibrationMapSlot.KRKTE),
        MapSlot("MLHFM", CalibrationMapSlot.MLHFM),
        MapSlot("KFMIOP", CalibrationMapSlot.KFMIOP),
        MapSlot("KFMIRL", CalibrationMapSlot.KFMIRL),
        MapSlot("KFZWOP", CalibrationMapSlot.KFZWOP),
        MapSlot("KFZW", CalibrationMapSlot.KFZW),
        MapSlot("KFVPDKSD", CalibrationMapSlot.KFVPDKSD),
        MapSlot("WDKUGDN", CalibrationMapSlot.WDKUGDN),
        MapSlot("KFWDKMSN", CalibrationMapSlot.KFWDKMSN),
        MapSlot("KFLDRL", CalibrationMapSlot.KFLDRL),
        MapSlot("KFLDIMX", CalibrationMapSlot.KFLDIMX),
        MapSlot("KFPBRK", CalibrationMapSlot.KFPBRK),
        MapSlot("KFPBRKNW", CalibrationMapSlot.KFPBRKNW),
        MapSlot("KFPRG", CalibrationMapSlot.KFPRG),
        MapSlot("KFLDIOPU", CalibrationMapSlot.KFLDIOPU),
        MapSlot("KFFWTBR", CalibrationMapSlot.KFFWTBR),
        MapSlot("KFLDRQ0", CalibrationMapSlot.KFLDRQ0),
        MapSlot("KFLDRQ1", CalibrationMapSlot.KFLDRQ1),
        MapSlot("KFLDRQ2", CalibrationMapSlot.KFLDRQ2)
    )

    override val agentKeyMapNames: List<String> = listOf(
        "MLHFM", "KRKTE", "KFMIOP", "KFMIRL", "KFZW", "KFZWOP",
        "KFVPDKSD", "WDKUGDN", "KFLDRL", "KFLDIMX", "KFPBRK", "KFURL", "KFPRG", "LDRXN"
    )

    override fun resolveSnapshotExtras(ctx: SnapshotResolutionContext): PlatformSnapshotMaps = resolveWithSources(ctx).first

    override fun resolveWithSources(
        ctx: SnapshotResolutionContext
    ): Pair<PlatformSnapshotMaps, Map<SimulatorInput, Pair<TableDefinition, Map3d>>> {
        val sources = mutableMapOf<SimulatorInput, Pair<TableDefinition, Map3d>>()
        fun note(input: SimulatorInput, pair: Pair<TableDefinition, Map3d>?) {
            if (pair != null) sources[input] = pair
        }

        fun resolvePid1d(spec: Me7ProtectionMaps.Me7MapSpec, key: String): Map3d? {
            val pair = ctx.byProfilePair(key)
                ?: Me7ProtectionMaps.resolve(ctx.mapList, spec, hack5120 = ctx.effectiveHack5120)
                ?: ctx.symbolPair(key)
                ?: ctx.nameAnyPair(key)
                ?: return null
            val (def, m) = pair
            note(
                when (spec) {
                    Me7ProtectionMaps.Me7MapSpec.LDRQ0DY -> SimulatorInput.KFLDRQ0
                    Me7ProtectionMaps.Me7MapSpec.LDRQ1DY -> SimulatorInput.KFLDRQ1
                    else -> SimulatorInput.LDRQ1ST
                },
                pair
            )
            if (!ctx.effectiveHack5120) return m
            val zSlope = Hack5120Mode.linearSlope(def.zAxis)
            return if (zSlope != null && zSlope > 0.035) ctx.scaleZ(m, 0.5) else m
        }

        // Single authoritative ME7 physical resolution for KFLDHBN, KFURL, KFPRG, KFLDIMX, KFLDRQ0/1/2, LAMFA
        val kfldhbn = ctx.bySlot(CalibrationMapSlot.KFLDHBN)?.second
            ?: ctx.byProfile("KFLDHBN")
            ?: Me7ProtectionMaps.resolve(ctx.mapList, Me7ProtectionMaps.Me7MapSpec.KFLDHBN, hack5120 = ctx.effectiveHack5120)?.second

        val nativeKfurl = resolveNativeKfurl(ctx.mapList)
        val stockKfurlInFallback = ctx.effectiveHack5120 && nativeKfurl?.let { (definition, map) ->
            CalibrationPlatformService.me7View(definition) == CalibrationPlatform.STOCK && !hasHalvedKfurl(map)
        } == true
        val kfurlPair = ctx.bySlot(CalibrationMapSlot.KFURL)
            ?: ctx.byProfilePair("KFURL")
            ?: (if (stockKfurlInFallback) nativeKfurl else {
                CalibrationPlatformService.preferredMe7View("KFURL", ctx.mapList, ctx.effectiveHack5120) ?: nativeKfurl
            })
            ?: ctx.nameAnyPair("KFURL")
        val kfurl = kfurlPair?.let { (def, map) -> normalizeKfurl(def, map, ctx.effectiveHack5120) }

        val assignedKfprg = ctx.bySlot(CalibrationMapSlot.KFPRG) ?: ctx.byProfilePair("KFPRG")
        val kfprgPair = assignedKfprg
            ?: CalibrationPlatformService.preferredMe7View("KFPRG", ctx.mapList, ctx.effectiveHack5120)
            ?: resolveNativeKfprg(ctx.mapList)
            ?: ctx.nameAnyPair("KFPRG")
        val kfprg = kfprgPair?.let { (def, m) ->
            val view = CalibrationPlatformService.me7View(def)
            when {
                ctx.effectiveHack5120 && view != CalibrationPlatform.ME7_5120 -> ctx.scaleZ(m, 2.0)
                !ctx.effectiveHack5120 && view == CalibrationPlatform.ME7_5120 -> ctx.scaleZ(m, 0.5)
                else -> m
            }
        }

        val profImx = ctx.byProfilePair("KFLDIMX")
        val kfldimxPair = ctx.bySlot(CalibrationMapSlot.KFLDIMX)
            ?: profImx?.takeIf { !matchesSymbolName(it.first, "KFLDIMX") }
            ?: resolveKfldimx(ctx.mapList, ctx.effectiveHack5120)
            ?: profImx
            ?: ctx.name2dPair("KFLDIMX")
        val kfldimx = kfldimxPair?.let { (def, map) -> normalizeKfldimx(def, map, ctx.effectiveHack5120).first }

        val kfldrq0Pair = ctx.bySlot(CalibrationMapSlot.KFLDRQ0)
            ?: ctx.byProfilePair("KFLDRQ0")
            ?: ctx.name2dPair("KFLDRQ0")
        val kfldrq0 = kfldrq0Pair?.let { (def, map) -> normalizePid2dMap(def, map, ctx.effectiveHack5120).map }

        val kfldrq1Pair = ctx.bySlot(CalibrationMapSlot.KFLDRQ1)
            ?: ctx.byProfilePair("KFLDRQ1")
            ?: ctx.name2dPair("KFLDRQ1")
        val kfldrq1 = kfldrq1Pair?.let { (def, map) -> normalizePid2dMap(def, map, ctx.effectiveHack5120).map }

        val kfldrq2Pair = ctx.bySlot(CalibrationMapSlot.KFLDRQ2)
            ?: ctx.byProfilePair("KFLDRQ2")
            ?: Me7ProtectionMaps.resolve(ctx.mapList, Me7ProtectionMaps.Me7MapSpec.KFLDRQ2, hack5120 = ctx.effectiveHack5120)
            ?: ctx.name2dPair("KFLDRQ2")
        val kfldrq2 = kfldrq2Pair?.let { (def, map) -> normalizePid2dMap(def, map, ctx.effectiveHack5120).map }
        note(SimulatorInput.KFURL, kfurlPair)
        note(SimulatorInput.KFPRG, kfprgPair)
        note(SimulatorInput.KFLDIMX, kfldimxPair)
        note(SimulatorInput.KFLDRQ2, kfldrq2Pair)
        // The table the Lambda Target page shows: no AFR view, usable axes.
        val lamfa = Me7LambdaTargetResolver.resolveStrictLamfa(ctx.mapList, ctx.effectiveHack5120, mutableListOf())?.second

        val kftarx = ctx.symbol("KFTARX", require2d = true)
        val kffwtbr = ctx.bySlot(CalibrationMapSlot.KFFWTBR)?.second ?: ctx.symbol("KFFWTBR", require2d = true)
        val ldrq0dy = resolvePid1d(Me7ProtectionMaps.Me7MapSpec.LDRQ0DY, "LDRQ0DY")
        val ldrq1dy = resolvePid1d(Me7ProtectionMaps.Me7MapSpec.LDRQ1DY, "LDRQ1DY")
        val ldrq1st = resolvePid1d(Me7ProtectionMaps.Me7MapSpec.LDRQ1ST, "LDRQ1ST")
        note(SimulatorInput.KFLDRQ0, kfldrq0Pair)
        note(SimulatorInput.KFLDRQ1, kfldrq1Pair)
        val ldrq0s = run {
            val resolved0s = Me7ProtectionMaps.resolve(
                ctx.mapList,
                Me7ProtectionMaps.Me7MapSpec.LDRQ0S,
                hack5120 = ctx.effectiveHack5120
            ) ?: ctx.symbolPair("LDRQ0S", requireScalar = true)
                ?: ctx.nameAnyPair("LDRQ0S")
            note(SimulatorInput.LDRQ0S, resolved0s)
            val raw0s = resolved0s?.second
                ?.zAxis?.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
            val zSlope = resolved0s?.first?.let { Hack5120Mode.linearSlope(it.zAxis) }
            if (ctx.effectiveHack5120 && raw0s != null && zSlope != null && zSlope > 0.035) raw0s * 0.5 else raw0s
        }
        val kflbts = resolveNonAfrKflbts(ctx, preferSwitchLabel = null)
        val tabgbts = ctx.scalar(ctx.symbol("TABGBTS", requireScalar = true))
        val kfldrl = ctx.bySlot(CalibrationMapSlot.KFLDRL)?.second
            ?: ctx.byProfilePair("KFLDRL")?.takeIf { isPhysicallyValidKfldrl(it, ctx.mapList) }?.second
            ?: resolveKfldrl(ctx.mapList)?.second
        val kfzwPair = ctx.bySlot(CalibrationMapSlot.KFZW)
            ?: ctx.byProfilePair("KFZW")?.takeIf { isPhysicallyValidKfzw(it, ctx.mapList) }
            ?: resolveKfzw(ctx.mapList)
        val kfzw = kfzwPair?.second
        note(SimulatorInput.KFZW, kfzwPair)
        val krktePair = ctx.bySlot(CalibrationMapSlot.KRKTE)?.takeIf { ctx.scalar(it.second) != null }
            ?: ctx.byProfilePair("KRKTE")?.takeIf(::isValidKrkte)?.takeIf { ctx.scalar(it.second) != null }
            ?: ctx.byProfilePair("KRKATE")?.takeIf(::isValidKrkte)?.takeIf { ctx.scalar(it.second) != null }
            ?: resolveKrkte(ctx.mapList)
        val krkte = krktePair?.let { ctx.scalar(it.second) }
        note(SimulatorInput.KRKTE, krktePair)

        val boundaryViews = ctx.mapList.filter { (def, _) -> matchesSymbolOrExactDescription(def, "PSPVDKUG") }
        val boundaryView = boundaryViews.singleOrNull()
        val pspvdkug = when {
            boundaryViews.isEmpty() -> Wdkugdn.PSPVDKUG
            boundaryView == null -> null
            else -> {
                val (def, map) = boundaryView
                val decoded = Kfvpdksd.readPspvdkug(listOf(def.copy(tableName = "PSPVDKUG") to map))
                (decoded as? Kfvpdksd.Companion.Pspvdkug.Found)?.counts?.times(Kfvpdksd.RATIO_PER_COUNT)
            }
        }
        if (pspvdkug != null) note(SimulatorInput.PSPVDKUG, boundaryView)

        val klaf = simulatorMap(ctx, SimulatorInput.KLAF)?.let { (def, map) ->
            flowFactorCurve(map, pspvdkug)?.let { def to it }
        }
        val flow = simulatorMap(ctx, SimulatorInput.KFWDKMSN, CalibrationMapSlot.KFWDKMSN)?.let { (def, map) ->
            throttleOpeningMap(def, map)?.let { def to it }
        }
        val wdkugdn = simulatorMap(ctx, SimulatorInput.WDKUGDN, CalibrationMapSlot.WDKUGDN)?.takeIf { (def, map) ->
            isAngleMap(def, map) && (map.xAxis.size == 1 || map.yAxis.size == 1)
        }
        val kumsrl = WdkugdnInputs.kumsrl(ctx.mapList) as? WdkugdnInputs.Kumsrl.Found
        val kumsrlPair = kumsrl?.let { value -> ctx.mapList.single { it.first === value.definition } }
            ?.takeIf { it.second.zAxis.singleOrNull()?.singleOrNull() != null }
        note(SimulatorInput.KLAF, klaf)
        note(SimulatorInput.KFWDKMSN, flow)
        note(SimulatorInput.WDKUGDN, wdkugdn)
        note(SimulatorInput.KUMSRL, kumsrlPair)
        val ldorxn = simulatorMap(ctx, SimulatorInput.LDORXN)?.takeIf { (def, map) ->
            isPercent(def) && (map.xAxis.size == 1 || map.yAxis.size == 1) &&
                isGrid(map) && map.zAxis.all { row -> row.all { it > 0.0 } }
        }
        note(SimulatorInput.LDORXN, ldorxn)

        val extras = PlatformSnapshotMaps(
            kfldhbn = kfldhbn,
            kfurl = kfurl,
            kfprg = kfprg,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            kfldrq0 = kfldrq0,
            kfldrq1 = kfldrq1,
            kfldrq2 = kfldrq2,
            lamfa = lamfa,
            kftarx = kftarx,
            kffwtbr = kffwtbr,
            fwftbrta = ctx.symbol("FWFTBRTA"),
            imxAmbOffset = ctx.symbol("LDIATA"),
            imxAmbOffsetName = "LDIATA",
            ldrq0dy = ldrq0dy,
            ldrq1dy = ldrq1dy,
            ldrq1st = ldrq1st,
            ldrq0s = ldrq0s,
            krkte = krkte,
            kflbts = kflbts,
            tabgbts = tabgbts,
            kfzw = kfzw,
            kfldimxIsRelativePressure = true,
            kfldrlAuthoritative = true,
            krkteAuthoritative = true,
            lamfaAuthoritative = true,
            klaf = klaf?.second,
            kfwdkmsn = flow?.second,
            wdkugdn = wdkugdn?.second,
            kumsrl = kumsrl?.value?.takeIf { kumsrlPair != null },
            pspvdkug = pspvdkug,
            kfprgUsableForThrottle = kfprg != null && isGrid(kfprg) &&
                unambiguousKfprg(ctx, kfprgPair?.first, assignedKfprg != null),
            ldorxn = ldorxn?.second,
        )
        return extras to sources
    }

    private fun simulatorMap(
        ctx: SnapshotResolutionContext,
        input: SimulatorInput,
        slot: CalibrationMapSlot? = null,
    ): Pair<TableDefinition, Map3d>? =
        slot?.let(ctx.bySlot) ?: ctx.mapList.filter { (def, _) -> matchesSymbolOrExactDescription(def, input.boschName) }.singleOrNull()

    private fun unambiguousKfprg(ctx: SnapshotResolutionContext, chosen: TableDefinition?, assigned: Boolean): Boolean {
        if (chosen == null) return false
        fun namesKfprg(def: TableDefinition) =
            matchesSymbolOrExactDescription(def, "KFPRG") || CalibrationPlatformService.me7Symbol(def) == "KFPRG"
        if (!assigned && !namesKfprg(chosen)) return false
        return ctx.mapList.none { (def, _) ->
            val competing = if (assigned) {
                def.tableName == chosen.tableName && def.tableDescription == chosen.tableDescription && def.zAxis.unit == chosen.zAxis.unit
            } else namesKfprg(def)
            competing && (def.zAxis.address != chosen.zAxis.address ||
                def.zAxis.rowCount != chosen.zAxis.rowCount || def.zAxis.columnCount != chosen.zAxis.columnCount)
        }
    }

    private fun isPercent(def: TableDefinition): Boolean =
        def.zAxis.unit.isBlank() || "%" in def.zAxis.unit || def.zAxis.unit.equals("percent", ignoreCase = true)

    private fun isAngleMap(def: TableDefinition, map: Map3d): Boolean =
        isPercent(def) && isGrid(map) && map.zAxis.all { row -> row.all { it in 0.0..100.0 } }

    private fun flowFactorCurve(map: Map3d, boundary: Double?): Map3d? {
        if (!isGrid(map) || (map.xAxis.size != 1 && map.yAxis.size != 1)) return null
        val curve = if (map.yAxis.size == 1) map else Map3d.transpose(map)
        val ratios = curve.xAxis
        if (ratios.size < 2 || ratios.first() < 0.0 || ratios.last() > 1.0) return null
        val factors = curve.zAxis.single()
        if (factors.indices.any { factors[it] !in 0.0..1.0 || (ratios[it] < 1.0 && factors[it] == 0.0) }) return null
        return curve.takeIf { boundary == null || boundary in ratios.first()..ratios.last() }
    }

    private fun throttleOpeningMap(def: TableDefinition, map: Map3d): Map3d? {
        if (!isAngleMap(def, map) || map.xAxis.size < 2 || map.yAxis.size < 2) return null
        val xFlow = def.xAxis?.unit?.trim().equals("kg/h", ignoreCase = true)
        val yFlow = def.yAxis?.unit?.trim().equals("kg/h", ignoreCase = true)
        if (xFlow && yFlow) return null
        val rpmOnX = yFlow || (!xFlow && EcuCalibrationSnapshot.isRpmOnXAxis(map))
        val oriented = if (rpmOnX) map else Map3d.transpose(map)
        return oriented.takeIf { it.xAxis.last() >= 1000.0 && it.xAxis.first() >= 0.0 && it.yAxis.first() >= 0.0 }
    }

    private fun isGrid(map: Map3d): Boolean =
        increasing(map.xAxis) && increasing(map.yAxis) && map.zAxis.size == map.yAxis.size &&
            map.zAxis.all { row -> row.size == map.xAxis.size && row.all { it.isFinite() } }

    private fun increasing(axis: Array<Double>): Boolean =
        axis.isNotEmpty() && axis.all { it.isFinite() } && (1 until axis.size).all { axis[it] > axis[it - 1] }

    private fun scaleMapZ(m: Map3d, factor: Double): Map3d = Map3d(
        m.xAxis.copyOf(),
        m.yAxis.copyOf(),
        Array(m.zAxis.size) { r -> Array(m.zAxis[r].size) { c -> m.zAxis[r][c] * factor } }
    )

    private fun scaleMapX(m: Map3d, factor: Double): Map3d = Map3d(
        Array(m.xAxis.size) { i -> m.xAxis[i] * factor },
        m.yAxis.copyOf(),
        Array(m.zAxis.size) { r -> m.zAxis[r].copyOf() }
    )

    private fun scaleMapY(m: Map3d, factor: Double): Map3d = Map3d(
        m.xAxis.copyOf(),
        Array(m.yAxis.size) { i -> m.yAxis[i] * factor },
        Array(m.zAxis.size) { r -> m.zAxis[r].copyOf() }
    )

    private fun hasHalvedKfurl(map: Map3d): Boolean =
        map.zAxis.any { row -> row.any { it.isFinite() && it >= CalibrationDefaults.ME7_KFURL_5120_NATIVE_MAX_RANGE.start } }

    private fun normalizeKfurlWithScale(def: TableDefinition?, map: Map3d, hack5120: Boolean): Pair<Map3d, Double> {
        val view = def?.let(CalibrationPlatformService::me7View)
        // A profile can identify KFURL by an arbitrary title. Its equation still tells how it was decoded.
        val nativeScale = when (view) {
            CalibrationPlatform.STOCK -> true
            CalibrationPlatform.ME7_5120 -> false
            else -> Hack5120Mode.linearSlope(def?.zAxis)?.let {
                it > CalibrationDefaults.ME7_KFURL_5120_FACTOR_RANGE.endInclusive
            } ?: true
        }
        return when {
            hack5120 && nativeScale && hasHalvedKfurl(map) -> scaleMapZ(map, 0.5) to 0.5
            !hack5120 && view == CalibrationPlatform.ME7_5120 -> scaleMapZ(map, 2.0) to 2.0
            else -> map to 1.0
        }
    }

    private fun normalizeKfurl(def: TableDefinition?, map: Map3d, hack5120: Boolean): Map3d =
        normalizeKfurlWithScale(def, map, hack5120).first

    private data class NormalizedPid2d(val map: Map3d, val zScale: Double, val doubledLdeAxis: Boolean)

    /**
     * Normalizes 2D boost PID gain maps (`KFLDRQ0`/`KFLDRQ1`/`KFLDRQ2`) into physical mbar units
     * in 5120 mode: halves stock `0.05*X` Z-gain, and doubles whichever axis holds boost-deviation
     * `lde` (`100..420 hPa`, supporting both canonical `x=lde, y=RPM` and transposed `x=RPM, y=lde`).
     */
    private fun normalizePid2dMap(def: TableDefinition?, map: Map3d, hack5120: Boolean): NormalizedPid2d {
        if (!hack5120) return NormalizedPid2d(map, zScale = 1.0, doubledLdeAxis = false)
        var out = map
        var zScale = 1.0
        val zSlope = def?.let { Hack5120Mode.linearSlope(it.zAxis) }
        if (zSlope != null && zSlope > 0.035) {
            out = scaleMapZ(out, 0.5)
            zScale = 0.5
        }
        val xMax = out.xAxis.maxOrNull() ?: 0.0
        val yMax = out.yAxis.maxOrNull() ?: 0.0
        val xAxisSlope = def?.xAxis?.let { Hack5120Mode.linearSlope(it) }
        val yAxisSlope = def?.yAxis?.let { Hack5120Mode.linearSlope(it) }
        // Native Bosch KFLDRQ0/1/2 lde axis uses 10.0 * X (slope < 15.0); already-physical 5120 display uses 20.0 * X.
        var doubledLde = false
        out = when {
            xMax in 100.0..420.0 && (xAxisSlope == null || xAxisSlope < 15.0) -> {
                doubledLde = true
                scaleMapX(out, 2.0)
            }
            yMax in 100.0..420.0 && xMax > 1000.0 && (yAxisSlope == null || yAxisSlope < 15.0) -> {
                doubledLde = true
                scaleMapY(out, 2.0)
            }
            else -> out
        }
        return NormalizedPid2d(out, zScale = zScale, doubledLdeAxis = doubledLde)
    }

    private fun normalizePidMapForOptimizer(
        pair: Pair<TableDefinition, Map3d>?,
        hack5120: Boolean
    ): EcuMapCatalog.NormalizedPidMap {
        if (pair == null) return EcuMapCatalog.NormalizedPidMap(null, null)
        val (scaled, zScale, doubledLdeAxis) = normalizePid2dMap(pair.first, pair.second, hack5120 = hack5120)
        val xMax = scaled.xAxis.maxOrNull() ?: 0.0
        val yMax = scaled.yAxis.maxOrNull() ?: 0.0
        val transposed = xMax > 1000.0 && xMax > yMax
        val forAnalysis = if (transposed) transposeMap(scaled) else scaled
        val writeDenormalize: (Map3d) -> Map3d = { suggested ->
            val unscaledZ = if (zScale != 1.0) scaleMapZ(suggested, 1.0 / zScale) else suggested
            val unscaledAxes = if (doubledLdeAxis && unscaledZ.xAxis.isNotEmpty()) scaleMapX(unscaledZ, 0.5) else unscaledZ
            if (transposed) transposeMap(unscaledAxes) else unscaledAxes
        }
        return EcuMapCatalog.NormalizedPidMap(
            pair = pair,
            forAnalysis = forAnalysis,
            zScale = zScale,
            writeDenormalize = writeDenormalize,
            transposed = transposed,
        )
    }

    private fun transposeMap(m: Map3d): Map3d {
        val rows = m.zAxis.size
        val cols = m.zAxis.firstOrNull()?.size ?: 0
        return Map3d(
            xAxis = m.yAxis.copyOf(),
            yAxis = m.xAxis.copyOf(),
            zAxis = Array(cols) { c -> Array(rows) { r -> m.zAxis[r][c] } }
        )
    }

    /**
     * Un-halves native 5120 ME7 `KFLDIMX` boost-deviation X-axis (`0.039063 hPa/count`, slope `< 0.055`,
     * up to `1600 hPa` ECU = `3200 hPa` physical) into physical mbar for both snapshot simulation and
     * optimizer binning, paired with a write-back denormalizer (`0.5×`) preserving native BIN counts.
     */
    private fun normalizeKfldimx(def: TableDefinition?, map: Map3d, hack5120: Boolean): Pair<Map3d, (Map3d) -> Map3d> {
        if (!hack5120) return map to { it }
        val xSlope = def?.xAxis?.let { Hack5120Mode.linearSlope(it) }
        val xMax = map.xAxis.maxOrNull() ?: 0.0
        val needsDouble = xMax in 100.0..1600.0 && (xSlope == null || xSlope < 0.055)
        return if (needsDouble) {
            scaleMapX(map, 2.0) to { suggested -> scaleMapX(suggested, 0.5) }
        } else {
            map to { it }
        }
    }

    override fun normalizeOptimizerMaps(
        mapList: List<Pair<TableDefinition, Map3d>>,
        kfldimxPair: Pair<TableDefinition, Map3d>?,
        kfurlPair: Pair<TableDefinition, Map3d>?,
        kfldrq0Pair: Pair<TableDefinition, Map3d>?,
        kfldrq1Pair: Pair<TableDefinition, Map3d>?,
        kfldrq2Pair: Pair<TableDefinition, Map3d>?,
        hack5120: Boolean,
        selectedMaps: Map<String, MapAssignment>,
        autoDetect5120FromBin: Boolean,
        preferExplicitPairs: Boolean,
        kfldrlPair: Pair<TableDefinition, Map3d>?,
    ): EcuMapCatalog.OptimizerMapNormalization {
        // Honor explicit Setup slots across stock and 5120 modes for KFLDIMX, KFURL, and KFLDRQ0/1/2,
        // and auto-detect 5120 from BIN mapList unless caller explicitly gates 5120 on parsed logs.
        val effective5120 = hack5120 || (autoDetect5120FromBin && Hack5120Mode.detectHintFromBin(mapList) != null)
        val resolvedImxPair = if (preferExplicitPairs) {
            kfldimxPair
        } else {
            MapSlotResolver.resolve(selectedMaps[CalibrationMapSlot.KFLDIMX.storageKey], mapList)
                ?: resolveKfldimx(mapList, hack5120 = effective5120)
                ?: kfldimxPair
        }
        val (kfldimxForAnalysis, kfldimxWriteDenormalize) = if (resolvedImxPair != null) {
            normalizeKfldimx(resolvedImxPair.first, resolvedImxPair.second, hack5120 = effective5120)
        } else {
            null to { m: Map3d -> m }
        }

        val resolvedKfurlPair = if (preferExplicitPairs) {
            kfurlPair
        } else {
            MapSlotResolver.resolve(selectedMaps[CalibrationMapSlot.KFURL.storageKey], mapList)
                ?: kfurlPair
        }
        val (kfurlForAnalysis, kfurlZScale) = resolvedKfurlPair?.let { (def, map) ->
            normalizeKfurlWithScale(def, map, hack5120 = effective5120)
        } ?: (null to 1.0)
        val normalizeKfurlScalar: (Double, Double?) -> Double = when {
            kfurlZScale != 1.0 -> { scalar, rawAuto ->
                if ((rawAuto != null && kotlin.math.abs(scalar - rawAuto) < 1e-4) || (kfurlZScale < 1.0 && scalar > 0.17)) {
                    scalar * kfurlZScale
                } else {
                    scalar
                }
            }
            effective5120 -> { scalar, rawAuto ->
                val matchesUnscaledMap = resolvedKfurlPair != null && rawAuto != null &&
                    kotlin.math.abs(scalar - rawAuto) < 1e-4
                if (scalar > 0.17 && !matchesUnscaledMap) scalar * 0.5 else scalar
            }
            else -> { scalar, _ -> scalar }
        }

        val resolvedQ0Pair = if (preferExplicitPairs) {
            kfldrq0Pair
        } else {
            MapSlotResolver.resolve(selectedMaps[CalibrationMapSlot.KFLDRQ0.storageKey], mapList)
                ?: kfldrq0Pair
        }
        val resolvedQ1Pair = if (preferExplicitPairs) {
            kfldrq1Pair
        } else {
            MapSlotResolver.resolve(selectedMaps[CalibrationMapSlot.KFLDRQ1.storageKey], mapList)
                ?: kfldrq1Pair
        }
        val resolvedQ2Pair = if (preferExplicitPairs) {
            kfldrq2Pair
        } else {
            MapSlotResolver.resolve(selectedMaps[CalibrationMapSlot.KFLDRQ2.storageKey], mapList)
                ?: (if (effective5120) Me7ProtectionMaps.resolve(mapList, Me7ProtectionMaps.Me7MapSpec.KFLDRQ2, hack5120 = true) else null)
                ?: kfldrq2Pair
        }

        val resolvedDrlPair = if (preferExplicitPairs) {
            kfldrlPair
        } else {
            MapSlotResolver.resolve(selectedMaps[CalibrationMapSlot.KFLDRL.storageKey], mapList)
                ?: kfldrlPair
        }
        val drlRpmOnX = resolvedDrlPair != null && domain.model.simulator.plant.EcuCalibrationSnapshot.isRpmOnXAxis(resolvedDrlPair.second)

        return EcuMapCatalog.OptimizerMapNormalization(
            kfldrlPair = resolvedDrlPair,
            kfldrlForAnalysis = resolvedDrlPair?.second?.let { if (drlRpmOnX) transposeMap(it) else it },
            kfldrlWriteDenormalize = { suggested -> if (drlRpmOnX) transposeMap(suggested) else suggested },
            kfldrlTransposed = drlRpmOnX,
            kfldimxPair = resolvedImxPair,
            kfldimxForAnalysis = kfldimxForAnalysis,
            kfldimxWriteDenormalize = kfldimxWriteDenormalize,
            kfurlForAnalysis = kfurlForAnalysis,
            kfurlZScale = kfurlZScale,
            normalizeKfurlScalar = normalizeKfurlScalar,
            kfldrq0 = normalizePidMapForOptimizer(resolvedQ0Pair, hack5120 = effective5120),
            kfldrq1 = normalizePidMapForOptimizer(resolvedQ1Pair, hack5120 = effective5120),
            kfldrq2 = normalizePidMapForOptimizer(resolvedQ2Pair, hack5120 = effective5120),
        )
    }

    private fun matchesSymbolName(def: TableDefinition, symbol: String): Boolean {
        if (Me7ProtectionMaps.isAxisOrPointerTable(def)) return false
        val tn = def.tableName.trim()
        return tn.equals(symbol, ignoreCase = true) ||
            tn.startsWith("${symbol}_", ignoreCase = true) ||
            tn.startsWith("$symbol ", ignoreCase = true) ||
            tn.startsWith("$symbol(", ignoreCase = true) ||
            tn.startsWith("[$symbol]", ignoreCase = true)
    }

    private fun matchesSymbolOrExactDescription(def: TableDefinition, symbol: String): Boolean =
        matchesSymbolName(def, symbol) ||
            (!Me7ProtectionMaps.isAxisOrPointerTable(def) && def.tableDescription.trim().equals(symbol, ignoreCase = true))

    /**
     * Prefer the native Bosch KFURL definition (0.3/65536 %/hPa per count, without "2x" display
     * alias), so KFURL and KFPRG always share identical ECU pressure scale.
     */
    private fun resolveNativeKfurl(mapList: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? {
        fun isValidKfurl(d: TableDefinition, m: Map3d): Boolean {
            if (m.zAxis.isEmpty()) return false
            val maxZ = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0
            val slope = Hack5120Mode.linearSlope(d.zAxis)
            val isExact = d.tableName.trim().equals("KFURL", ignoreCase = true)
            val slopeValid = (slope != null && slope < 1e-4) || (isExact && (slope == null || slope == 1.0))
            return maxZ in 0.02..0.45 && slopeValid
        }
        val prefix = mapList.filter { (d, m) -> matchesSymbolName(d, "KFURL") && isValidKfurl(d, m) }
        val valid = prefix.ifEmpty {
            mapList.filter { (d, m) ->
                !Me7ProtectionMaps.isAxisOrPointerTable(d) &&
                    (d.tableName.contains("KFURL", ignoreCase = true) || d.tableDescription.contains("KFURL", ignoreCase = true)) &&
                    isValidKfurl(d, m)
            }
        }
        if (valid.isEmpty()) return null
        return valid.filterNot { (d, _) -> d.tableDescription.contains("2x", ignoreCase = true) }
            .ifEmpty { valid }
            .maxByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: 0.0 }
    }

    /**
     * Prefer the exact native Bosch KFPRG definition (~0.0390625 hPa per count, without "1/2"
     * display alias) so KFURL and KFPRG always share identical ECU pressure scale for WDKUGDN
     * and snapshot normalization.
     */
    private fun resolveNativeKfprg(mapList: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? {
        fun isValidKfprg(d: TableDefinition, m: Map3d): Boolean {
            if (m.zAxis.isEmpty()) return false
            val slope = Hack5120Mode.linearSlope(d.zAxis)
            return slope == null || slope >= 0.01
        }
        val prefix = mapList.filter { (d, m) -> matchesSymbolName(d, "KFPRG") && isValidKfprg(d, m) }
        val hpa = prefix.ifEmpty {
            mapList.filter { (d, m) ->
                !Me7ProtectionMaps.isAxisOrPointerTable(d) &&
                    (d.tableName.contains("KFPRG", ignoreCase = true) || d.tableDescription.contains("KFPRG", ignoreCase = true)) &&
                    isValidKfprg(d, m)
            }
        }
        if (hpa.isEmpty()) return null
        return hpa.filterNot { (d, _) -> d.tableDescription.contains("1/2", ignoreCase = true) }
            .ifEmpty { hpa }
            .minByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: Double.POSITIVE_INFINITY }
    }

    internal fun resolveNonAfrKflbts(ctx: SnapshotResolutionContext, preferSwitchLabel: String?): Map3d? {
        val btsCandidates = ctx.mapList.filter { (d, m) ->
            !ctx.isCodewordOrSwitch(d) && !ctx.isAxisView(d) && m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2 &&
                (d.tableName.startsWith("KFLBTS", ignoreCase = true) || d.tableDescription.startsWith("KFLBTS", ignoreCase = true))
        }
        val switchFiltered = if (preferSwitchLabel != null) {
            btsCandidates.filter { (d, _) -> d.tableName.contains(preferSwitchLabel, ignoreCase = true) }.ifEmpty { btsCandidates }
        } else btsCandidates
        val nonAfr = switchFiltered.filterNot { (d, m) ->
            d.tableName.contains("afr", ignoreCase = true) ||
                d.zAxis.unit.contains("afr", ignoreCase = true) ||
                (m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) > 5.0
        }.ifEmpty { switchFiltered }
        return nonAfr.firstOrNull()?.second ?: ctx.symbol(
            "KFLBTS",
            require2d = true,
            preferNameContains = preferSwitchLabel
        )
    }

    /**
     * Disambiguates dual-view ME7 `KFLDIMX` definitions (stock `0.039063*X` vs 5120-scaled
     * `(X*0.039063)*2` / `0.078125*X`): stock mode prefers native-slope non-5120 views so
     * stock BINs never read or write a 2× inflated pressure axis; 5120 mode prefers 5120 views
     * when present and falls back cleanly to native views (which [normalizeKfldimx] un-halves).
     */
    private fun resolveKfldimx(
        mapList: List<Pair<TableDefinition, Map3d>>,
        hack5120: Boolean
    ): Pair<TableDefinition, Map3d>? {
        // Exclude PSI / bar / kPa display aliases (xMax < 100 or slope < 0.01) so native hPa (0.039063*X) always wins.
        fun isValidHpaImx(d: TableDefinition, m: Map3d): Boolean {
            if (m.zAxis.size < 2 || (m.zAxis.firstOrNull()?.size ?: 0) < 2) return false
            val slope = Hack5120Mode.linearSlope(d.xAxis)
            return (m.xAxis.maxOrNull() ?: 0.0) >= 100.0 && (slope == null || slope >= 0.01)
        }
        val prefix = mapList.filter { (d, m) -> matchesSymbolName(d, "KFLDIMX") && isValidHpaImx(d, m) }
        val hpaCands = prefix.ifEmpty {
            mapList.filter { (d, m) ->
                !Me7ProtectionMaps.isAxisOrPointerTable(d) &&
                    (d.tableName.contains("KFLDIMX", ignoreCase = true) || d.tableDescription.contains("KFLDIMX", ignoreCase = true)) &&
                    isValidHpaImx(d, m)
            }
        }
        if (hpaCands.isEmpty()) return null
        fun is5120View(d: TableDefinition): Boolean {
            val slope = Hack5120Mode.linearSlope(d.xAxis)
            return (slope != null && slope >= 0.055) || d.tableName.contains("5120", ignoreCase = true)
        }
        return if (hack5120) {
            hpaCands.firstOrNull { (d, _) -> is5120View(d) } ?: hpaCands.first()
        } else {
            hpaCands.filterNot { (d, _) -> is5120View(d) }
                .ifEmpty { hpaCands }
                .minByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.xAxis) ?: Double.POSITIVE_INFINITY }
        }
    }

    private fun isAlternateMapSwitchVariant(def: TableDefinition): Boolean {
        val tn = def.tableName.trim()
        return tn.endsWith("(ADV)", ignoreCase = true) ||
            tn.endsWith("- ADV", ignoreCase = true) ||
            tn.contains("Chassis 3", ignoreCase = true) ||
            tn.contains("Map Move", ignoreCase = true) ||
            tn.contains("Map Page", ignoreCase = true) ||
            tn.contains("Sub Call", ignoreCase = true)
    }

    private fun is2d(m: Map3d): Boolean = m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2

    private fun isScalar(m: Map3d): Boolean = m.zAxis.size == 1 && (m.zAxis.firstOrNull()?.size ?: 0) == 1

    private fun isNonConstant(m: Map3d): Boolean {
        val vals = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }
        return vals.isNotEmpty() && (vals.max() - vals.min()) > 1e-3
    }

    private fun isKfldrlRangeValid(m: Map3d): Boolean {
        val vals = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }
        return vals.isNotEmpty() && vals.min() >= -5.0 && vals.max() <= 105.0
    }

    private fun isKfzwRangeValid(m: Map3d): Boolean {
        val vals = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }
        return vals.isNotEmpty() && vals.min() >= -35.0 && vals.max() <= 70.0
    }

    private fun isKrkteFlowOrInvalid(d: TableDefinition, m: Map3d): Boolean {
        val u = d.zAxis.unit.lowercase(Locale.ROOT)
        val v = m.zAxis[0][0]
        return u.contains("cc") || u.contains("lb") || u.contains("g/min") || v !in 0.001..2.0
    }

    private val KFLDRL_WORD_REGEX = Regex("""(?<![A-Za-z0-9_])KFLDRL(?:_0(?:_|\b)|(?![A-Za-z0-9_]))""", RegexOption.IGNORE_CASE)
    private val KFLDRL_DESC_PREFIX_REGEX = Regex("""^\[?KFLDRL(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE)
    private val KRKTE_WORD_REGEX = Regex("""(?<![A-Za-z0-9_])KRKA?TE(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE)
    private val KRKTE_DESC_PREFIX_REGEX = Regex("""^\[?KRKA?TE(?![A-Za-z0-9_])""", RegexOption.IGNORE_CASE)
    private val KFZW_PRIMARY_TOKEN_REGEX = Regex(
        """(?<![A-Za-z0-9_])KFZW(?:(?![A-Za-z0-9])|1(?![A-Za-z0-9])|16(?![0-9]))""",
        RegexOption.IGNORE_CASE
    )
    private val KFZW_SECONDARY_OR_DELTA_NAME_REGEX = Regex(
        """(?<![A-Za-z0-9_])(?:KFZW(?:[2-9]|_(?:0[1-9]|10(?![0-9])|[1-9](?![0-9]))|_?(?:OP|MN|WL|MS)|_U[MC])|KFDZW)""",
        RegexOption.IGNORE_CASE
    )

    private fun isSecondaryKfzwText(text: String): Boolean {
        val sec = KFZW_SECONDARY_OR_DELTA_NAME_REGEX.find(text) ?: return false
        val pri = KFZW_PRIMARY_TOKEN_REGEX.find(text) ?: return true
        return sec.range.first <= pri.range.first
    }

    private fun startsWithPrimaryKfzw(text: String): Boolean {
        val t = text.trim().trimStart('[')
        return !isSecondaryKfzwText(t) && KFZW_PRIMARY_TOKEN_REGEX.find(t)?.range?.first == 0
    }

    private fun isDirectPrimaryKfzw(d: TableDefinition): Boolean {
        if (Me7ProtectionMaps.isAxisOrPointerTable(d)) return false
        val tn = d.tableName.trim()
        if (isSecondaryKfzwText(tn)) return false
        return KFZW_PRIMARY_TOKEN_REGEX.containsMatchIn(tn) ||
            d.tableDescription.trim().equals("KFZW", ignoreCase = true)
    }

    private fun matchesPrimaryKfzw(d: TableDefinition): Boolean {
        if (Me7ProtectionMaps.isAxisOrPointerTable(d)) return false
        val tn = d.tableName.trim()
        if (isSecondaryKfzwText(tn)) return false
        return isDirectPrimaryKfzw(d) || startsWithPrimaryKfzw(d.tableDescription)
    }

    /** True when KFLDRL is calibrated (non-constant in -5..105%) or a valid constant duty (0..<99.5%, rejecting signed <0% & unsigned >=99.5% erased NOR flash). */
    private fun isNonErasedKfldrl(m: Map3d): Boolean {
        if (!isKfldrlRangeValid(m)) return false
        if (isNonConstant(m)) return true
        val vals = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }
        return vals.isNotEmpty() && vals.min() >= 0.0 && vals.max() < 99.5
    }

    /** True when KFZW is calibrated (non-constant in -35..70°) or positive locked timing (0<..<=70°, rejecting 0xFF=-0.75° erased & 0x00=0.0° zeroed flash). */
    private fun isNonErasedKfzw(m: Map3d): Boolean {
        if (!isKfzwRangeValid(m)) return false
        if (isNonConstant(m)) return true
        val vals = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }
        return vals.isNotEmpty() && vals.min() > 0.0
    }

    private fun hasNonPrimaryKfldrlName(d: TableDefinition): Boolean =
        d.tableName.contains("KFLDRL", ignoreCase = true) &&
            !KFLDRL_WORD_REGEX.containsMatchIn(d.tableName) &&
            !d.tableName.trim().startsWith("KFLDRL_", ignoreCase = true)

    private fun hasNonPrimaryKrkteName(d: TableDefinition): Boolean =
        (d.tableName.contains("KRKTE", ignoreCase = true) ||
            d.tableName.contains("KRKATE", ignoreCase = true)) &&
            !KRKTE_WORD_REGEX.containsMatchIn(d.tableName)

    private fun isPrimaryKrkteTitleOrExactDesc(d: TableDefinition): Boolean {
        if (Me7ProtectionMaps.isAxisOrPointerTable(d) || hasNonPrimaryKrkteName(d)) return false
        val tn = d.tableName.trim()
        val td = d.tableDescription.trim()
        return KRKTE_DESC_PREFIX_REGEX.containsMatchIn(tn) ||
            td.equals("KRKTE", ignoreCase = true) ||
            td.equals("KRKATE", ignoreCase = true)
    }

    private fun isSecondaryKfldrlVariant(d: TableDefinition): Boolean =
        d.tableName.trim().startsWith("KFLDRL_", ignoreCase = true) &&
            !KFLDRL_WORD_REGEX.containsMatchIn(d.tableName)

    private fun isPhysicallyValidKfldrl(
        pair: Pair<TableDefinition, Map3d>,
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Boolean {
        val (d, m) = pair
        if (!is2d(m) || isAlternateMapSwitchVariant(d) || !isNonErasedKfldrl(m)) return false
        if (isNonConstant(m)) return true
        val isZeroed = (m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) <= 1.0
        // Allow a constant non-erased KFLDRL (0% spring-only or 50% fixed-duty) only when no
        // higher-tier primary KFLDRL exists in mapList (calibrated beats all constant; fixed-duty
        // >1% beats zeroed 0..1% shadows; calibrated name-matched KFLDRL also beats zeroed shadows).
        return mapList.none { (otherDef, otherMap) ->
            otherDef !== d && is2d(otherMap) && !isAlternateMapSwitchVariant(otherDef) &&
                !hasNonPrimaryKfldrlName(otherDef) &&
                !isSecondaryKfldrlVariant(otherDef) &&
                isNonErasedKfldrl(otherMap) && (
                    (matchesSymbolOrExactDescription(otherDef, "KFLDRL") && (
                        isNonConstant(otherMap) ||
                            (isZeroed && (otherMap.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) > 1.0)
                        )) ||
                        (isZeroed && !Me7ProtectionMaps.isAxisOrPointerTable(otherDef) &&
                            KFLDRL_WORD_REGEX.containsMatchIn(otherDef.tableName) && isNonConstant(otherMap))
                    )
        }
    }

    private fun isPhysicallyValidKfzw(
        pair: Pair<TableDefinition, Map3d>,
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Boolean {
        val (d, m) = pair
        if (!is2d(m) || isAlternateMapSwitchVariant(d) || !isNonErasedKfzw(m)) return false
        if (isNonConstant(m)) return true
        // Allow a positive constant locked-timing KFZW (preserving profile axis width like MBox
        // 16-bit load) only when no calibrated primary KFZW exists in mapList.
        return mapList.none { (otherDef, otherMap) ->
            otherDef !== d && is2d(otherMap) && !isAlternateMapSwitchVariant(otherDef) &&
                isDirectPrimaryKfzw(otherDef) && isKfzwRangeValid(otherMap) && isNonConstant(otherMap)
        }
    }

    private fun isValidKrkte(pair: Pair<TableDefinition, Map3d>): Boolean =
        isScalar(pair.second) && !isAlternateMapSwitchVariant(pair.first) &&
            !isKrkteFlowOrInvalid(pair.first, pair.second)

    /**
     * Resolves primary ME7 `KFLDRL` (2D N75 duty-cycle linearization, `0..100%`), rejecting
     * `- ADV` alternate map-switching slots and unpatched/erased flash regions (e.g. Volvo
     * `2350WRHJ.xdf` `%MapSwitching` tables at `0xE8600`/`0xE8740` that decode > 105% on stock BINs).
     */
    private fun resolveKfldrl(
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Pair<TableDefinition, Map3d>? {
        val validCanonical = mapList.filter { (d, m) ->
            is2d(m) && !isAlternateMapSwitchVariant(d) &&
                !hasNonPrimaryKfldrlName(d) &&
                matchesSymbolOrExactDescription(d, "KFLDRL") &&
                isNonErasedKfldrl(m)
        }
        if (validCanonical.isNotEmpty()) {
            val primaryNames = validCanonical.filterNot { (d, _) ->
                isSecondaryKfldrlVariant(d)
            }.ifEmpty { validCanonical }
            // Within primaryNames (excluding KFLDRL_* secondary variants and erased <0% / >=99.5% NOR flash):
            // prefer calibrated non-constant tables, then non-zero locked fixed-duty (> 1.0%, over
            // blank 0x00 shadows), then intentionally zeroed 0..1% spring-only base tunes.
            val preferred = primaryNames.filter { (_, m) -> isNonConstant(m) }.ifEmpty {
                primaryNames.filter { (_, m) ->
                    (m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) > 1.0
                }.ifEmpty { primaryNames }
            }
            val bestCanonical = preferred.firstOrNull { (d, _) -> d.tableName.trim().equals("KFLDRL", ignoreCase = true) }
                ?: preferred.first()
            val bestCanonicalIsZeroed = !isNonConstant(bestCanonical.second) &&
                (bestCanonical.second.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) <= 1.0
            if (!bestCanonicalIsZeroed) return bestCanonical
            val calibratedNameFallback = mapList.firstOrNull { (d, m) ->
                !Me7ProtectionMaps.isAxisOrPointerTable(d) && !hasNonPrimaryKfldrlName(d) &&
                    KFLDRL_WORD_REGEX.containsMatchIn(d.tableName) && is2d(m) &&
                    !isAlternateMapSwitchVariant(d) && isNonErasedKfldrl(m) && isNonConstant(m)
            }
            return calibratedNameFallback ?: bestCanonical
        }
        val validFallback = mapList.filter { (d, m) ->
            !Me7ProtectionMaps.isAxisOrPointerTable(d) &&
                !hasNonPrimaryKfldrlName(d) &&
                (KFLDRL_WORD_REGEX.containsMatchIn(d.tableName) ||
                    KFLDRL_DESC_PREFIX_REGEX.containsMatchIn(d.tableDescription.trim())) &&
                isPhysicallyValidKfldrl(d to m, mapList)
        }
        val fallbackTier = validFallback.filter { (d, _) ->
            KFLDRL_WORD_REGEX.containsMatchIn(d.tableName)
        }.ifEmpty { validFallback }
        return fallbackTier.firstOrNull { (_, m) -> isNonConstant(m) }
            ?: fallbackTier.firstOrNull { (_, m) ->
                (m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) > 1.0
            }
            ?: fallbackTier.firstOrNull()
    }

    /**
     * Resolves primary ME7 `KFZW` (2D ignition timing advance, typically `-35..+70°`), excluding
     * secondary cam/monitoring/delta tables (`KFZW2/3/4`, `KFZWOP*`, `KFZW_UM`, `KFZWMN*`, `KFZWWL*`,
     * `KFDZW*`) and `- ADV` / `Chassis 3` / unpatched / erased `%MapSwitching` flash shadows.
     */
    private fun resolveKfzw(
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Pair<TableDefinition, Map3d>? {
        val valid = mapList.filter { (d, m) ->
            is2d(m) && !isAlternateMapSwitchVariant(d) && isNonErasedKfzw(m) && matchesPrimaryKfzw(d)
        }
        if (valid.isEmpty()) return null
        val tier = valid.filter { (d, _) -> isDirectPrimaryKfzw(d) }.ifEmpty { valid }
        val preferred = tier.filter { (_, m) -> isNonConstant(m) }.ifEmpty { tier }
        return preferred.firstOrNull { (d, _) -> d.tableName.trim().equals("KFZW", ignoreCase = true) }
            ?: preferred.firstOrNull { (d, _) -> matchesSymbolOrExactDescription(d, "KFZW") }
            ?: preferred.first()
    }

    /**
     * Resolves physical ME7 `KRKTE` (`ms/%` scalar), excluding injector-size display aliases
     * (e.g. `8D0907551M-20190711.xdf` defines a `cc/min` alias with `307432 * X` at the same
     * address that sorts ahead of `ms/%` alphabetically) and `- ADV` map-switch slots.
     */
    private fun resolveKrkte(
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Pair<TableDefinition, Map3d>? {
        val primary = mapList.filter { (d, m) ->
            isValidKrkte(d to m) && isPrimaryKrkteTitleOrExactDesc(d)
        }
        if (primary.isNotEmpty()) {
            val exact = primary.filter { (d, _) ->
                val tn = d.tableName.trim()
                tn.equals("KRKTE", ignoreCase = true) || tn.equals("KRKATE", ignoreCase = true)
            }.ifEmpty { primary }
            return exact.firstOrNull { (d, _) -> d.zAxis.unit.contains("ms", ignoreCase = true) }
                ?: exact.first()
        }
        val fallback = mapList.filter { (d, m) ->
            !Me7ProtectionMaps.isAxisOrPointerTable(d) &&
                !hasNonPrimaryKrkteName(d) &&
                isValidKrkte(d to m) && (
                    KRKTE_WORD_REGEX.containsMatchIn(d.tableName) ||
                        KRKTE_DESC_PREFIX_REGEX.containsMatchIn(d.tableDescription.trim())
                    )
        }
        val fallbackTier = fallback.filter { (d, _) ->
            KRKTE_WORD_REGEX.containsMatchIn(d.tableName)
        }.ifEmpty { fallback }
        return fallbackTier.firstOrNull { (d, _) -> d.zAxis.unit.contains("ms", ignoreCase = true) }
            ?: fallbackTier.firstOrNull()
    }

    private val DISPLAY_ALIAS_QUERY_REGEX = Regex(
        """(?<![a-z])(psi|afr|bar|mbar|g/sec|g/s|cc/min)(?![a-z])""",
        RegexOption.IGNORE_CASE
    )

    override fun resolveCanonicalMap(
        name: String,
        mapList: List<Pair<TableDefinition, Map3d>>,
        hack5120: Boolean
    ): Pair<TableDefinition, Map3d>? {
        val trimmed = name.trim()
        val key = trimmed.uppercase(Locale.ROOT)
        val asksDisplayAlias = DISPLAY_ALIAS_QUERY_REGEX.containsMatchIn(key)
        if (!asksDisplayAlias) {
            val exactSpec = Me7ProtectionMaps.Me7MapSpec.entries.firstOrNull { it.key == key }
            if (exactSpec != null) {
                return Me7ProtectionMaps.resolve(mapList, exactSpec, hack5120 = hack5120)
            }
            val prefixSpec = when {
                key.startsWith("LDRXN_") && !key.startsWith("LDRXNZK") -> Me7ProtectionMaps.Me7MapSpec.LDRXN
                key.startsWith("LDRXNZK_") -> Me7ProtectionMaps.Me7MapSpec.LDRXNZK
                key.startsWith("LAMFA_") && !key.startsWith("LAMFA_W") -> Me7ProtectionMaps.Me7MapSpec.LAMFA
                key.startsWith("KFLDHBN_") -> Me7ProtectionMaps.Me7MapSpec.KFLDHBN
                key.startsWith("KFLBTS_") -> Me7ProtectionMaps.Me7MapSpec.KFLBTS
                key.startsWith("KFDLULS_") -> Me7ProtectionMaps.Me7MapSpec.KFDLULS
                else -> null
            }
            if (prefixSpec != null) {
                val exactNamed = mapList.filter { (d, _) -> d.tableName.trim().equals(trimmed, ignoreCase = true) }
                if (exactNamed.isNotEmpty()) {
                    return Me7ProtectionMaps.resolve(exactNamed, prefixSpec, hack5120 = hack5120)
                }
            }
        }
        return when (key) {
            "MLHFM" -> {
                val cands = mapList.filter { (d, m) ->
                    matchesSymbolName(d, "MLHFM") && m.zAxis.isNotEmpty()
                }
                if (cands.isEmpty()) null
                else {
                    val curves = cands.filter { (_, m) ->
                        m.zAxis.size > 1 || (m.zAxis.firstOrNull()?.size ?: 0) > 1
                    }.ifEmpty { cands }
                    val kgH = curves.filterNot { (d, _) ->
                        d.tableDescription.contains("g/sec", ignoreCase = true) ||
                            d.tableName.contains("g/sec", ignoreCase = true) ||
                            d.zAxis.unit.contains("g/s", ignoreCase = true)
                    }.ifEmpty { curves }
                    kgH.maxByOrNull { (_, m) -> m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0 }
                }
            }
            "KRKTE", "KRKATE" -> resolveKrkte(mapList)
            "KFMIOP" -> resolvePrimarySymbolMap(mapList, "KFMIOP", require2d = true, excludeTokens = listOf("KFMIOPS"))
            "KFMIRL" -> resolvePrimarySymbolMap(mapList, "KFMIRL", require2d = true, excludeTokens = listOf("KFMIRLS"))
            "KFZWOP" -> resolvePrimarySymbolMap(mapList, "KFZWOP", require2d = true, excludeTokens = listOf("KFZWOP2"))
            "KFVPDKSD" -> resolvePrimarySymbolMap(mapList, "KFVPDKSD", require2d = true, excludeTokens = listOf("KFVPDKSDU"))
            "WDKUGDN" -> resolvePrimarySymbolMap(mapList, "WDKUGDN", require2d = false)
            "KFPBRK" -> resolvePrimarySymbolMap(mapList, "KFPBRK", require2d = true, excludeTokens = listOf("KFPBRKNW"))
            "KFPBRKNW" -> resolvePrimarySymbolMap(mapList, "KFPBRKNW", require2d = true)
            "KFLDRL" -> resolveKfldrl(mapList)
            "KFZW" -> resolveKfzw(mapList)
            "KFLDIMX" -> resolveKfldimx(mapList, hack5120 = hack5120)
            "KFURL" -> resolveNativeKfurl(mapList)
            "KFPRG" -> resolveNativeKfprg(mapList)
            else -> null
        }
    }

    private fun resolvePrimarySymbolMap(
        mapList: List<Pair<TableDefinition, Map3d>>,
        symbol: String,
        require2d: Boolean,
        excludeTokens: List<String> = emptyList(),
    ): Pair<TableDefinition, Map3d>? {
        val wordRe = Regex("""(?<![A-Za-z0-9_])${Regex.escape(symbol)}(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
        val descPrefixRe = Regex("""^\[?${Regex.escape(symbol)}(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
        val cands = mapList.filter { (d, m) ->
            if (Me7ProtectionMaps.isAxisOrPointerTable(d) || isAlternateMapSwitchVariant(d) || m.zAxis.isEmpty()) return@filter false
            if (require2d && !is2d(m)) return@filter false
            val combined = "${d.tableName} ${d.tableDescription}"
            if (excludeTokens.any { ex -> combined.contains(ex, ignoreCase = true) }) return@filter false
            matchesSymbolOrExactDescription(d, symbol) ||
                wordRe.containsMatchIn(d.tableName) ||
                descPrefixRe.containsMatchIn(d.tableDescription.trim())
        }
        if (cands.isEmpty()) return null
        val calibrated = cands.filter { (_, m) -> isNonConstant(m) }.ifEmpty { cands }
        return calibrated.firstOrNull { (d, _) -> d.tableName.trim().equals(symbol, ignoreCase = true) }
            ?: calibrated.firstOrNull { (d, _) -> matchesSymbolOrExactDescription(d, symbol) }
            ?: calibrated.first()
    }
}
