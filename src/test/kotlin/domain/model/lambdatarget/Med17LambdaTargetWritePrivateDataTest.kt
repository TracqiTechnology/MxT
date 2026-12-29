package domain.model.lambdatarget

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.draft.WriteTarget
import di.MxTKoin
import domain.model.boostrequest.Ds1Fuel
import domain.model.med17.Med17Checksum
import domain.port.BinWriteOutcome
import domain.session.CarFlowService
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.screens.lambdatarget.LambdaTargetViewModel
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.math.abs

@RequiresPrivateTestData
class Med17LambdaTargetWritePrivateDataTest {

    @TempDir
    lateinit var tmp: File

    /**
     * Independent linear equation (`phys = raw * scale + offset`) parsed directly from an XDF
     * equation string without calling `BinParser`, `BinWriter`, or `EquationEvaluator`.
     */
    private data class LinearEquation(val scale: Double, val offset: Double) {
        fun toPhysical(raw: Long): Double = raw.toDouble() * scale + offset
        fun toRaw(physical: Double): Double = (physical - offset) / scale
    }

    /**
     * Writer's present rounding mode (truncation toward zero). Kept in one named place so any
     * future switch to nearest-integer rounding (#591) updates one line.
     */
    private fun roundToRawCount(rawFloat: Double): Long = rawFloat.toLong()

    private fun parseLinearEquation(equation: String, varId: String = "X"): LinearEquation {
        val expr = equation.trim().ifEmpty { varId }
        class Parser(private val xVal: Double) {
            private var pos = 0
            private fun skipWs() {
                while (pos < expr.length && expr[pos].isWhitespace()) pos++
            }
            fun parse(): Double {
                val result = parseExpr()
                skipWs()
                require(pos == expr.length) { "Unexpected trailing token at $pos in equation '$equation'" }
                return result
            }
            private fun parseExpr(): Double {
                var value = parseTerm()
                while (true) {
                    skipWs()
                    when {
                        pos < expr.length && expr[pos] == '+' -> {
                            pos++
                            value += parseTerm()
                        }
                        pos < expr.length && expr[pos] == '-' -> {
                            pos++
                            value -= parseTerm()
                        }
                        else -> return value
                    }
                }
            }
            private fun parseTerm(): Double {
                var value = parseFactor()
                while (true) {
                    skipWs()
                    when {
                        pos < expr.length && expr[pos] == '*' -> {
                            pos++
                            value *= parseFactor()
                        }
                        pos < expr.length && expr[pos] == '/' -> {
                            pos++
                            value /= parseFactor()
                        }
                        else -> return value
                    }
                }
            }
            private fun parseFactor(): Double {
                skipWs()
                if (pos < expr.length && expr[pos] == '+') {
                    pos++
                    return parseFactor()
                }
                if (pos < expr.length && expr[pos] == '-') {
                    pos++
                    return -parseFactor()
                }
                if (pos < expr.length && expr[pos] == '(') {
                    pos++
                    val inner = parseExpr()
                    skipWs()
                    require(pos < expr.length && expr[pos] == ')') { "Unclosed '(' in equation '$equation'" }
                    pos++
                    return inner
                }
                val start = pos
                if (pos < expr.length && (expr[pos].isDigit() || expr[pos] == '.')) {
                    while (pos < expr.length && (expr[pos].isDigit() || expr[pos] == '.')) pos++
                    if (pos < expr.length && (expr[pos] == 'e' || expr[pos] == 'E')) {
                        pos++
                        if (pos < expr.length && (expr[pos] == '+' || expr[pos] == '-')) pos++
                        while (pos < expr.length && expr[pos].isDigit()) pos++
                    }
                    return expr.substring(start, pos).toDouble()
                }
                while (pos < expr.length && (expr[pos].isLetterOrDigit() || expr[pos] == '_')) pos++
                val ident = expr.substring(start, pos)
                require(ident.equals(varId, ignoreCase = true) || ident.equals("X", ignoreCase = true)) {
                    "Unsupported identifier '$ident' in equation '$equation'"
                }
                return xVal
            }
        }

        val y0 = Parser(0.0).parse()
        val y1 = Parser(1.0).parse()
        val y2 = Parser(2.0).parse()
        val scale = y1 - y0
        require(abs((y2 - y1) - scale) <= 1e-12) { "Non-linear equation '$equation'" }
        require(scale != 0.0 && scale.isFinite() && y0.isFinite()) { "Degenerate equation '$equation'" }
        return LinearEquation(scale = scale, offset = y0)
    }

    private fun cellOffset(axis: AxisDefinition, r: Int, c: Int): Int {
        require(!axis.isFloat) { "Float axes not supported in integer byte oracle" }
        val size = maxOf(1, axis.sizeBits / 8)
        val minorSkip = maxOf(0, axis.minorStrideBits / 8)
        val elementStep = size + minorSkip
        val rows = maxOf(axis.rowCount, 1)
        val cols = maxOf(axis.columnCount, 1)
        val minRowBytes = if (axis.isColumnMajor) rows * elementStep else cols * elementStep
        val rowSize = if (!axis.isColumnMajor && axis.majorStrideBits > 0) {
            maxOf(minRowBytes, axis.majorStrideBits / 8)
        } else {
            minRowBytes
        }
        return if (axis.isColumnMajor) {
            axis.address + c * rowSize + r * elementStep
        } else {
            axis.address + r * rowSize + c * elementStep
        }
    }

    private fun readRawCount(axis: AxisDefinition, bytes: ByteArray, offset: Int): Long {
        val size = maxOf(1, axis.sizeBits / 8)
        var unsigned = 0L
        for (k in 0 until size) {
            val b = if (axis.lsbFirst) bytes[offset + size - 1 - k] else bytes[offset + k]
            unsigned = (unsigned shl 8) or (b.toLong() and 0xFFL)
        }
        if (!axis.isSigned) return unsigned
        val signBit = 1L shl (size * 8 - 1)
        return if ((unsigned and signBit) != 0L) unsigned - (1L shl (size * 8)) else unsigned
    }

    private fun writeRawCount(axis: AxisDefinition, bytes: ByteArray, offset: Int, rawCount: Long) {
        val size = maxOf(1, axis.sizeBits / 8)
        for (k in 0 until size) {
            val shift = if (axis.lsbFirst) k * 8 else (size - 1 - k) * 8
            bytes[offset + k] = ((rawCount ushr shift) and 0xFFL).toByte()
        }
    }

    private fun read1dAxisValues(axis: AxisDefinition, expectedCount: Int, bytes: ByteArray): DoubleArray {
        if (axis.isVirtual) {
            val byIndex = axis.axisValues.sortedBy { it.first }
            require(byIndex.size == expectedCount) { "Virtual axis count mismatch: ${byIndex.size} != $expectedCount" }
            return DoubleArray(expectedCount) { i -> byIndex[i].second.toDouble() }
        }
        val eq = parseLinearEquation(axis.equation, axis.varId)
        val size = maxOf(1, axis.sizeBits / 8)
        val step = size + maxOf(0, axis.minorStrideBits / 8)
        return DoubleArray(expectedCount) { i ->
            eq.toPhysical(readRawCount(axis, bytes, axis.address + i * step))
        }
    }

    /**
     * Patches [image] in place with the independently derived MED17 lambda-target bytes for [def]
     * from [parentBytes] and [targetLambda]:
     * - f = ((load - 100) / 50).coerceIn(0, 1)
     * - edge = row's last f == 0 cell (or 1.0 if none)
     * - new = edge + f * (targetLambda - edge)
     * - an all-1.0 RPM row in a mixed table stays byte-identical; f == 0 cells stay byte-identical.
     */
    private fun patchExpectedLambdaTable(
        image: ByteArray,
        parentBytes: ByteArray,
        def: TableDefinition,
        targetLambda: Double,
    ) {
        val z = def.zAxis
        val rows = maxOf(z.rowCount, 1)
        val cols = maxOf(z.columnCount, 1)
        val xAxis = requireNotNull(def.xAxis) { "Missing X axis on ${def.tableName}" }
        val yAxis = requireNotNull(def.yAxis) { "Missing Y axis on ${def.tableName}" }
        val xValues = read1dAxisValues(xAxis, cols, parentBytes)
        val yValues = read1dAxisValues(yAxis, rows, parentBytes)
        val rpmInRows = yValues.max() >= xValues.max()
        val rpmCount = if (rpmInRows) rows else cols
        val secCount = if (rpmInRows) cols else rows
        val loadValues = if (rpmInRows) xValues else yValues
        val zEq = parseLinearEquation(z.equation, z.varId)

        val physGrid = Array(rows) { r ->
            DoubleArray(cols) { c ->
                zEq.toPhysical(readRawCount(z, parentBytes, cellOffset(z, r, c)))
            }
        }
        val unityEps = 1e-4
        val allUnity = physGrid.all { row -> row.all { abs(it - 1.0) <= unityEps } }
        val secOrder = (0 until secCount).sortedBy { loadValues[it] }

        fun rowCol(rpmIdx: Int, secIdx: Int): Pair<Int, Int> =
            if (rpmInRows) rpmIdx to secIdx else secIdx to rpmIdx

        for (rpmIdx in 0 until rpmCount) {
            val rowAllUnity = (0 until secCount).all { secIdx ->
                val (r, c) = rowCol(rpmIdx, secIdx)
                abs(physGrid[r][c] - 1.0) <= unityEps
            }
            if (!allUnity && rowAllUnity) continue

            var edge = 1.0
            for (secIdx in secOrder) {
                val f = ((loadValues[secIdx] - 100.0) / 50.0).coerceIn(0.0, 1.0)
                if (f <= 0.0) {
                    val (r, c) = rowCol(rpmIdx, secIdx)
                    edge = physGrid[r][c]
                }
            }
            for (secIdx in secOrder) {
                val f = ((loadValues[secIdx] - 100.0) / 50.0).coerceIn(0.0, 1.0)
                if (f <= 0.0) continue
                val (r, c) = rowCol(rpmIdx, secIdx)
                val newLambda = edge + f * (targetLambda - edge)
                val expectedRaw = roundToRawCount(zEq.toRaw(newLambda))
                writeRawCount(z, image, cellOffset(z, r, c), expectedRaw)
            }
        }
    }

    /** Patches [image] in place with every point of the 1D threshold curve [def] set to [targetTempC]. */
    private fun patchExpectedThresholdCurve(
        image: ByteArray,
        def: TableDefinition,
        targetTempC: Double,
    ) {
        val z = def.zAxis
        val rows = maxOf(z.rowCount, 1)
        val cols = maxOf(z.columnCount, 1)
        val zEq = parseLinearEquation(z.equation, z.varId)
        val expectedRaw = roundToRawCount(zEq.toRaw(targetTempC))
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                writeRawCount(z, image, cellOffset(z, r, c), expectedRaw)
            }
        }
    }

    /**
     * Compare the complete draft against the independent calibration image, with only the
     * format's checksum maintenance applied to that image.
     */
    private fun assertExactBinImage(
        parentBytes: ByteArray,
        r0Bin: File,
        expectedBytes: ByteArray,
        draftBytes: ByteArray,
    ) {
        assertTrue(parentBytes.contentEquals(r0Bin.readBytes()), "Parent BIN must never be modified")
        assertEquals(parentBytes.size, draftBytes.size, "Draft BIN size must match parent")
        assertEquals(parentBytes.size, expectedBytes.size, "Expected BIN size must match parent")
        assertFalse(parentBytes.contentEquals(expectedBytes), "Expected at least one calibration byte to change")

        val expectedDraft = when (val checksum = Med17Checksum.autoFixIfSupported(
            expectedBytes,
            referenceBytes = parentBytes,
        )) {
            is Med17Checksum.AutoFixOutcome.Updated -> {
                val checksumRanges = Med17Checksum.checksumByteRanges(parentBytes)
                assertTrue(
                    expectedBytes.indices.all { index ->
                        checksum.result.bytes[index] == expectedBytes[index] || checksumRanges.any { index in it }
                    },
                    "Checksum maintenance changed bytes outside the parent's checksum fields",
                )
                assertTrue(Med17Checksum.verify(draftBytes).allValid, "MED17 checksums must be valid")
                checksum.result.bytes
            }
            Med17Checksum.AutoFixOutcome.NotApplicable,
            is Med17Checksum.AutoFixOutcome.SkippedUnsupported -> expectedBytes
        }
        assertTrue(draftBytes.contentEquals(expectedDraft), "Draft BIN differs from the expected complete image")
    }

    @Test
    fun `independent linear equation helper parses synthetic XDF equations`() {
        val tempEq = parseLinearEquation("X*0.0234375-273.15")
        assertEquals(0.0234375, tempEq.scale, 1e-12)
        assertEquals(-273.15, tempEq.offset, 1e-12)
        assertEquals(24454L, roundToRawCount(tempEq.toRaw(300.0)))

        val lamEq = parseLinearEquation("(X/1024)+0.5")
        assertEquals(1.0 / 1024.0, lamEq.scale, 1e-12)
        assertEquals(0.5, lamEq.offset, 1e-12)
        assertEquals(286L, roundToRawCount(lamEq.toRaw(0.78)))
    }

    @Test
    fun `DAZA DS1 writes threshold alone, verifies whole-BIN diff, hides threshold after 300C write, and quiet probe stays DONE`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
        val thrDef = defs.first { it.tableName.equals("KLTAIKRBTS", ignoreCase = true) || it.tableDescription.startsWith("KLTAIKRBTS") }

        val fixture = TestCarFixture(File(tmp, "med17-404e-thr"))
        try {
            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = bin,
                xdf = xdf,
                openDraft = false,
            )
            val r0Bin = requireNotNull(opened.r0Bin)
            val parentBytes = r0Bin.readBytes()

            val context = CarContext.forCar(requireNotNull(fixture.openCar))
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, context, "med17-404e-thr")
            try {
                val flow = scope.get<CarFlowService>()
                flow.start()
                val vm = scope.get<LambdaTargetViewModel> { parametersOf(context) }

                val ready = vm.uiState.await { !it.loading && it.hasAnyWritable }
                assertEquals(LambdaTargetMode.MED17_DS1, ready.mode)
                assertNotNull(ready.threshold, "DAZA stock threshold > 300C must be visible")
                assertEquals(StepStatus.NONE, flow.state.await { it.settled }.status(CalibrationStepId.LAMBDA_TARGET))

                vm.setThresholdText("300")
                val pending = vm.uiState.await { it.hasChangesToWrite }
                assertEquals("Lambda target threshold", pending.writeTitle)
                assertEquals("1 map", pending.writeWhat)

                vm.write(session.binWriter.resolveWriteTarget())
                val written = vm.uiState.await { it.writeOutcome != null && !it.isWriting }
                assertEquals(BinWriteOutcome.Success, written.writeOutcome)

                val draft = (session.binWriter.resolveWriteTarget() as WriteTarget.ToDraft).draft
                session.calibration.state.await { it.mapSource?.canonicalFile == draft.binFile.canonicalFile && !it.isRereadPending }

                val expectedImage = parentBytes.copyOf().also {
                    patchExpectedThresholdCurve(it, thrDef, 300.0)
                }
                assertExactBinImage(
                    parentBytes = parentBytes,
                    r0Bin = r0Bin,
                    expectedBytes = expectedImage,
                    draftBytes = draft.binFile.readBytes(),
                )

                // Threshold is now <= 300 °C so UI hides it, yet quiet probe MUST report DONE.
                val after = vm.uiState.await { it.threshold == null }
                assertFalse(after.hasChangesToWrite)
                val doneFlow = flow.state.await { it.status(CalibrationStepId.LAMBDA_TARGET) == StepStatus.DONE }
                assertEquals(StepStatus.DONE, doneFlow.status(CalibrationStepId.LAMBDA_TARGET))
            } finally {
                scope.close()
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `DAZA DS1 writes selected switch and all 10 switches with whole-BIN byte proof and untouched neighbours`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
        val thrDef = defs.first { it.tableName.equals("KLTAIKRBTS", ignoreCase = true) || it.tableDescription.startsWith("KLTAIKRBTS") }
        val gasDefs = (0..9).map { sw -> defs.first { it.tableDescription.startsWith("KFLBTS Gasoline $sw", ignoreCase = true) } }

        // 1) Selected switch 0 (Gasoline) + KLTAIKRBTS -> leaves Gas 1..9 and Eth 0..9 byte-identical.
        val fixtureSingle = TestCarFixture(File(tmp, "med17-404e-single"))
        try {
            val opened = fixtureSingle.openCar(family = EcuPlatform.MED17, bin = bin, xdf = xdf, openDraft = false)
            val r0Bin = requireNotNull(opened.r0Bin)
            val parentBytes = r0Bin.readBytes()
            val context = CarContext.forCar(requireNotNull(fixtureSingle.openCar))
            val (scope, session) = MxTKoin.openCarScope(fixtureSingle.koin, context, "med17-404e-single")
            try {
                val vm = scope.get<LambdaTargetViewModel> { parametersOf(context) }
                vm.uiState.await { !it.loading && it.hasAnyWritable }
                vm.selectFuel(Ds1Fuel.GASOLINE)
                vm.selectSwitch(0)
                vm.setTargetText("0.78")
                val pending = vm.uiState.await { it.hasChangesToWrite }
                assertEquals("2 maps", pending.writeWhat)

                vm.write(session.binWriter.resolveWriteTarget())
                assertEquals(BinWriteOutcome.Success, vm.uiState.await { it.writeOutcome != null && !it.isWriting }.writeOutcome)
                val draft = (session.binWriter.resolveWriteTarget() as WriteTarget.ToDraft).draft
                session.calibration.state.await { it.mapSource?.canonicalFile == draft.binFile.canonicalFile && !it.isRereadPending }

                val expectedImage = parentBytes.copyOf().also {
                    patchExpectedLambdaTable(it, parentBytes, gasDefs[0], 0.78)
                    patchExpectedThresholdCurve(it, thrDef, 300.0)
                }
                assertExactBinImage(
                    parentBytes = parentBytes,
                    r0Bin = r0Bin,
                    expectedBytes = expectedImage,
                    draftBytes = draft.binFile.readBytes(),
                )
            } finally {
                scope.close()
            }
        } finally {
            fixtureSingle.close()
        }

        // 2) All 10 switches (Gasoline) + KLTAIKRBTS -> leaves Ethanol 0..9 byte-identical.
        val fixtureAll = TestCarFixture(File(tmp, "med17-404e-all"))
        try {
            val opened = fixtureAll.openCar(family = EcuPlatform.MED17, bin = bin, xdf = xdf, openDraft = false)
            val r0Bin = requireNotNull(opened.r0Bin)
            val parentBytes = r0Bin.readBytes()
            val context = CarContext.forCar(requireNotNull(fixtureAll.openCar))
            val (scope, session) = MxTKoin.openCarScope(fixtureAll.koin, context, "med17-404e-all")
            try {
                val vm = scope.get<LambdaTargetViewModel> { parametersOf(context) }
                vm.uiState.await { !it.loading && it.hasAnyWritable }
                vm.selectFuel(Ds1Fuel.GASOLINE)
                vm.setAllSwitches(true)
                vm.setTargetText("0.77")
                val pending = vm.uiState.await { it.hasChangesToWrite && it.writeWhat == "11 maps" }
                assertEquals("Lambda target · Threshold", pending.writeTitle)

                vm.write(session.binWriter.resolveWriteTarget())
                assertEquals(BinWriteOutcome.Success, vm.uiState.await { it.writeOutcome != null && !it.isWriting }.writeOutcome)
                val draft = (session.binWriter.resolveWriteTarget() as WriteTarget.ToDraft).draft
                session.calibration.state.await { it.mapSource?.canonicalFile == draft.binFile.canonicalFile && !it.isRereadPending }

                val expectedImage = parentBytes.copyOf().also {
                    for (def in gasDefs) {
                        patchExpectedLambdaTable(it, parentBytes, def, 0.77)
                    }
                    patchExpectedThresholdCurve(it, thrDef, 300.0)
                }
                assertExactBinImage(
                    parentBytes = parentBytes,
                    r0Bin = r0Bin,
                    expectedBytes = expectedImage,
                    draftBytes = draft.binFile.readBytes(),
                )
            } finally {
                scope.close()
            }
        } finally {
            fixtureAll.close()
        }
    }

    @Test
    fun `DAZA stock definition writes all 4 stock state tables plus KLTAIKRBTS with whole-BIN byte proof`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        // Strip DS1 switch KFLBTS definitions from a temporary stock-only copy of the XDF so it opens in MED17_STOCK mode.
        val stockXdf = File(tmp, "404E_stock_only.xdf").apply {
            val raw = xdf.readText()
            val tableRegex = Regex("""<XDFTABLE\b.*?</XDFTABLE>""", setOf(RegexOption.DOT_MATCHES_ALL))
            val filtered = tableRegex.replace(raw) { m ->
                val block = m.value
                if (Regex("""KFLBTS\s+(Gasoline|Ethanol)\s+[0-9]""", RegexOption.IGNORE_CASE).containsMatchIn(block)) "" else block
            }
            writeText(filtered)
        }
        val (_, stockDefs) = XdfParser.parseToList(ByteArrayInputStream(stockXdf.readBytes()))
        val thrDef = stockDefs.first { it.tableName.equals("KLTAIKRBTS", ignoreCase = true) || it.tableDescription.startsWith("KLTAIKRBTS") }
        val stockSymbols = setOf("KFLBTS", "KFLBTSLBKO", "KFLBTSL", "KFLBTSSP", "KFLBTSVS", "KFLBTSLBSP", "KFLBTSLBVS", "KFLBTSLVS")
        val stateDefs = stockDefs.filter { def ->
            val descFirst = def.tableDescription.trim().substringBefore(' ').uppercase()
            val titleTokens = def.tableName.trim().split(Regex("""\s+""")).map { it.uppercase() }
            (descFirst in stockSymbols || titleTokens.any { it in stockSymbols }) &&
                !def.tableName.contains("AFR", ignoreCase = true) &&
                !def.tableDescription.contains("AFR", ignoreCase = true) &&
                !def.zAxis.unit.contains("AFR", ignoreCase = true)
        }.distinctBy { it.zAxis.address }
        assertEquals(4, stateDefs.size, "Expected 4 stock state KFLBTS definitions")

        val fixture = TestCarFixture(File(tmp, "med17-404e-stock"))
        try {
            val opened = fixture.openCar(family = EcuPlatform.MED17, bin = bin, xdf = stockXdf, openDraft = false)
            val r0Bin = requireNotNull(opened.r0Bin)
            val parentBytes = r0Bin.readBytes()
            val context = CarContext.forCar(requireNotNull(fixture.openCar))
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, context, "med17-404e-stock")
            try {
                val vm = scope.get<LambdaTargetViewModel> { parametersOf(context) }
                val ready = vm.uiState.await { !it.loading && it.hasAnyWritable }
                assertEquals(LambdaTargetMode.MED17_STOCK, ready.mode)
                assertEquals(4, ready.visibleTables.size)

                vm.setTargetText("0.78")
                val pending = vm.uiState.await { it.hasChangesToWrite }
                assertEquals("Lambda target · Threshold", pending.writeTitle)
                assertEquals("5 maps", pending.writeWhat)

                vm.write(session.binWriter.resolveWriteTarget())
                assertEquals(BinWriteOutcome.Success, vm.uiState.await { it.writeOutcome != null && !it.isWriting }.writeOutcome)
                val draft = (session.binWriter.resolveWriteTarget() as WriteTarget.ToDraft).draft
                session.calibration.state.await { it.mapSource?.canonicalFile == draft.binFile.canonicalFile && !it.isRereadPending }

                val expectedImage = parentBytes.copyOf().also {
                    for (def in stateDefs) {
                        patchExpectedLambdaTable(it, parentBytes, def, 0.78)
                    }
                    patchExpectedThresholdCurve(it, thrDef, 300.0)
                }
                assertExactBinImage(
                    parentBytes = parentBytes,
                    r0Bin = r0Bin,
                    expectedBytes = expectedImage,
                    draftBytes = draft.binFile.readBytes(),
                )
            } finally {
                scope.close()
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `DNWA DS1 writes target table, verifies whole-BIN diff and leaves ExhMgT_tWallMnfldCptProtn_T untouched`() {
        val xdf = PrivateTestData.file("example/med17/404H/404H_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404H/MED17_1_62_STOCK.bin")
        val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
        val gasSw0Def = defs.first { it.tableDescription.startsWith("KFLBTS Gasoline 0", ignoreCase = true) }

        val fixture = TestCarFixture(File(tmp, "med17-404h"))
        try {
            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = bin,
                xdf = xdf,
                openDraft = false,
            )
            val r0Bin = requireNotNull(opened.r0Bin)
            val parentBytes = r0Bin.readBytes()

            val context = CarContext.forCar(requireNotNull(fixture.openCar))
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, context, "med17-404h-lt")
            try {
                val vm = scope.get<LambdaTargetViewModel> { parametersOf(context) }
                val ready = vm.uiState.await { !it.loading && it.hasAnyWritable }
                assertEquals(LambdaTargetMode.MED17_DS1, ready.mode)
                assertNull(ready.threshold, "DNWA omits unverified ExhMgT_tWallMnfldCptProtn_T")

                vm.selectFuel(Ds1Fuel.GASOLINE)
                vm.selectSwitch(0)
                vm.setTargetText("0.78")
                vm.uiState.await { it.hasChangesToWrite }

                vm.write(session.binWriter.resolveWriteTarget())
                val written = vm.uiState.await { it.writeOutcome != null && !it.isWriting }
                assertEquals(BinWriteOutcome.Success, written.writeOutcome)

                val draft = (session.binWriter.resolveWriteTarget() as WriteTarget.ToDraft).draft
                session.calibration.state.await { it.mapSource?.canonicalFile == draft.binFile.canonicalFile && !it.isRereadPending }

                val expectedImage = parentBytes.copyOf().also {
                    patchExpectedLambdaTable(it, parentBytes, gasSw0Def, 0.78)
                }
                assertExactBinImage(
                    parentBytes = parentBytes,
                    r0Bin = r0Bin,
                    expectedBytes = expectedImage,
                    draftBytes = draft.binFile.readBytes(),
                )

                // The page reads the written table back: clean, and every shown cell is the independently expected count.
                val reread = vm.uiState.await { !it.hasChangesToWrite }
                val shown = reread.visibleTables.single()
                val z = gasSw0Def.zAxis
                val eq = parseLinearEquation(z.equation, z.varId)
                for (r in shown.map.zAxis.indices) {
                    for (c in shown.map.zAxis[r].indices) {
                        val expected = eq.toPhysical(readRawCount(z, expectedImage, cellOffset(z, r, c)))
                        assertTrue(abs(expected - shown.map.zAxis[r][c]) <= abs(eq.scale) / 2, "Reread cell [$r,$c] differs")
                    }
                }
                assertTrue(shown.typedCells.isEmpty(), "No edit may stay pending after the reread")
            } finally {
                scope.close()
            }
        } finally {
            fixture.close()
        }
    }

    private fun <T> StateFlow<T>.await(predicate: (T) -> Boolean): T =
        runBlocking { withTimeout(15_000) { first(predicate) } }
}
