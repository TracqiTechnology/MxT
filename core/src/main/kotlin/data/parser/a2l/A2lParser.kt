package data.parser.a2l

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import java.io.File
import java.nio.charset.Charset

/**
 * Parser for ASAP2/A2L files.
 *
 * Extracts COMPU_METHOD and MEASUREMENT blocks from DAMOS A2L files.
 * MED9 A2L files contain ~15,270 MEASUREMENT entries with RAM addresses,
 * data types, and conversion formulas — everything needed to generate
 * ME7Logger .ecu files.
 *
 * A MEASUREMENT's address is its ECU_ADDRESS. Files from before ASAP2 1.3 (ME7) have instead plain
 * `IF_DATA DIM_X|MCMESS <address> EXTERN|INTERN` lines; no other IF_DATA is read as an address.
 *
 * A2L files use latin-1 encoding.
 */
object A2lParser {

    private val LATIN1 = Charset.forName("ISO-8859-1")

    // COMPU_METHOD block: /begin COMPU_METHOD name "desc" ... /end COMPU_METHOD
    private val COMPU_METHOD_PATTERN = Regex(
        """/begin COMPU_METHOD\s+(\S+)\s+"((?:[^"]|"")*+)".*?/end COMPU_METHOD""",
        RegexOption.DOT_MATCHES_ALL
    )

    // COEFFS line within COMPU_METHOD (RAT_FUNC: a b c d e f)
    private val COEFFS_PATTERN = Regex(
        """(?<![A-Z_])COEFFS\s+([\d.eE+\-]+)\s+([\d.eE+\-]+)\s+([\d.eE+\-]+)\s+([\d.eE+\-]+)\s+([\d.eE+\-]+)\s+([\d.eE+\-]+)"""
    )
    // COEFFS_LINEAR line within COMPU_METHOD (LINEAR: PHYS = a * INT + b)
    private val COEFFS_LINEAR_PATTERN = Regex(
        """COEFFS_LINEAR\s+([\d.eE+\-]+)\s+([\d.eE+\-]+)"""
    )

    // Quoted strings in COMPU_METHOD block (desc, format, unit), honoring ASAP2 "" escapes
    private val QUOTED_STRING_PATTERN = Regex(""""((?:[^"]|"")*+)"""")

    // MOD_COMMON block for BYTE_ORDER and ALIGNMENT_*
    private val MOD_COMMON_PATTERN = Regex("""/begin MOD_COMMON\b(.*?)/end MOD_COMMON""", RegexOption.DOT_MATCHES_ALL)
    private val BYTE_ORDER_PATTERN = Regex("""BYTE_ORDER\s+(\S+)""")
    private val ALIGN_BYTE_PATTERN = Regex("""ALIGNMENT_BYTE\s+(\d+)""")
    private val ALIGN_WORD_PATTERN = Regex("""ALIGNMENT_WORD\s+(\d+)""")
    private val ALIGN_LONG_PATTERN = Regex("""ALIGNMENT_LONG\s+(\d+)""")
    private val ALIGN_FLOAT32_PATTERN = Regex("""ALIGNMENT_FLOAT32_IEEE\s+(\d+)""")

    // MOD_PAR block for CPU_TYPE, MEMORY_SEGMENT (FLASH vs RAM), and IF_DATA ADDRESS_MAPPING
    private val MOD_PAR_PATTERN = Regex("""/begin MOD_PAR\b(.*?)/end MOD_PAR""", RegexOption.DOT_MATCHES_ALL)
    private val CPU_TYPE_PATTERN = Regex("""CPU_TYPE\s+"((?:[^"]|"")*+)"""")
    // ME7's C16x (its Bosch files say "S80166") and MED17's TriCore.
    private val LOW_BYTE_FIRST_CPU = Regex("""80C?16[67]|C16\d|ST10|TriCore|TC1\d{3}""", RegexOption.IGNORE_CASE)
    private val MEMORY_SEGMENT_PATTERN = Regex(
        """/begin MEMORY_SEGMENT\s+\S+\s+"(?:[^"]|"")*+"\s+\S+\s+(\S+)\s+\S+\s+(0x[0-9A-Fa-f]+|\d+)\s+(0x[0-9A-Fa-f]+|\d+)(.*?)/end MEMORY_SEGMENT""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val ADDRESS_MAPPING_PATTERN = Regex(
        """ADDRESS_MAPPING\s+(0x[0-9A-Fa-f]+|\d+)\s+(0x[0-9A-Fa-f]+|\d+)\s+(0x[0-9A-Fa-f]+|\d+)"""
    )
    private val IF_DATA_BLOCK_PATTERN = Regex(
        """/begin IF_DATA\s+(\S+)(.*?)/end IF_DATA""",
        RegexOption.DOT_MATCHES_ALL
    )

    // FIX_AXIS descriptors inside AXIS_DESCR
    private val FIX_AXIS_PAR_PATTERN = Regex("""FIX_AXIS_PAR\s+([+-]?\d+)\s+([+-]?\d+)\s+(\d+)""")
    private val FIX_AXIS_PAR_DIST_PATTERN = Regex("""FIX_AXIS_PAR_DIST\s+([+-]?\d+)\s+([+-]?\d+)\s+(\d+)""")
    private val FIX_AXIS_PAR_LIST_PATTERN = Regex(
        """/begin FIX_AXIS_PAR_LIST\b(.*?)/end FIX_AXIS_PAR_LIST""",
        RegexOption.DOT_MATCHES_ALL
    )

    // MEASUREMENT block
    private val MEASUREMENT_PATTERN = Regex(
        """/begin MEASUREMENT\s+(\S+)\s+"((?:[^"]|"")*+)"\s+(\S+)\s+(\S+)\s+(\S+)\s+(\S+)\s+([\d.eE+\-]+)\s+([\d.eE+\-]+)(.*?)/end MEASUREMENT""",
        RegexOption.DOT_MATCHES_ALL
    )

    private val ECU_ADDRESS_PATTERN = Regex("""ECU_ADDRESS\s+(0x[0-9A-Fa-f]+)""")
    // The old line form. Group 1 marks a `/begin IF_DATA` block, whose numbers are a protocol's own.
    private val IF_DATA_LINE_ADDRESS_PATTERN = Regex(
        """(/begin\s+)?\bIF_DATA\s+(?:DIM_X|MCMESS)\s+(0x[0-9A-Fa-f]+)\s+(?:EXTERN|INTERN)\b"""
    )
    private val ARRAY_SIZE_PATTERN = Regex("""ARRAY_SIZE\s+(\d+)""")
    private val BIT_MASK_PATTERN = Regex("""\bBIT_MASK\s+(0x[0-9A-Fa-f]+|\d+)""")

    // ── CHARACTERISTIC parsing ───────────────────────────────────────────────
    // /begin CHARACTERISTIC name "desc" type address recordLayout maxDiff compuMethod lo hi ... /end CHARACTERISTIC
    private val CHARACTERISTIC_PATTERN = Regex(
        """/begin CHARACTERISTIC\s+(\S+)\s+"((?:[^"]|"")*+)"\s+(\S+)\s+(0x[0-9A-Fa-f]+|\d+)\s+(\S+)\s+([\d.eE+\-]+)\s+(\S+)\s+([\d.eE+\-]+)\s+([\d.eE+\-]+)(.*?)/end CHARACTERISTIC""",
        RegexOption.DOT_MATCHES_ALL
    )
    // /begin AXIS_DESCR axisType input compuMethod count lo hi ... /end AXIS_DESCR
    private val AXIS_DESCR_PATTERN = Regex(
        """/begin AXIS_DESCR\s+(\S+)\s+(\S+)\s+(\S+)\s+(\d+)\s+([\d.eE+\-]+)\s+([\d.eE+\-]+)(.*?)/end AXIS_DESCR""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val AXIS_PTS_REF_PATTERN = Regex("""AXIS_PTS_REF\s+(\S+)""")

    // ── AXIS_PTS parsing ─────────────────────────────────────────────────────
    // /begin AXIS_PTS name "desc" address inputQty recordLayout maxDiff compuMethod count lo hi ... /end AXIS_PTS
    private val AXIS_PTS_BLOCK_PATTERN = Regex(
        """/begin AXIS_PTS\s+(\S+)\s+"((?:[^"]|"")*+)"\s+(0x[0-9A-Fa-f]+|\d+)\s+(\S+)\s+(\S+)\s+([\d.eE+\-]+)\s+(\S+)\s+(\d+)\s+([\d.eE+\-]+)\s+([\d.eE+\-]+)(.*?)/end AXIS_PTS""",
        RegexOption.DOT_MATCHES_ALL
    )

    // ── RECORD_LAYOUT parsing ────────────────────────────────────────────────
    private val RECORD_LAYOUT_PATTERN = Regex(
        """/begin RECORD_LAYOUT\s+(\S+)(.*?)/end RECORD_LAYOUT""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val FNC_VALUES_ENTRY  = Regex("""FNC_VALUES\s+(\d+)\s+(\S+)\s+(\S+)""")
    private val AXIS_PTS_X_ENTRY  = Regex("""(?<![A-Z_])AXIS_PTS_X\s+(\d+)\s+(\S+)""")
    private val AXIS_PTS_Y_ENTRY  = Regex("""(?<![A-Z_])AXIS_PTS_Y\s+(\d+)\s+(\S+)""")
    private val NO_AXIS_PTS_X_ENTRY = Regex("""NO_AXIS_PTS_X\s+(\d+)\s+(\S+)""")
    private val NO_AXIS_PTS_Y_ENTRY = Regex("""NO_AXIS_PTS_Y\s+(\d+)\s+(\S+)""")

    /** Well-known aliases for common signals. */
    val ALIASES = mapOf(
        "nmot_w" to "EngineSpeed",
        "nmot" to "EngineSpeed",
        "rl_w" to "EngineLoad",
        "rl" to "EngineLoad",
        "rlsol_w" to "EngineLoadRequested",
        "rlmax_w" to "EngineLoadCorrected",
        "rlmx_w" to "EngineLoadSpecified",
        "mshfm_w" to "MassAirFlow",
        "pvdks_w" to "BoostPressureActual",
        "pssol_w" to "ManifoldPressureRequested",
        "plsol_w" to "BoostPressureSpecified",
        "ldtvm" to "WastegateDutyCycle",
        "fr_w" to "LambdaControl",
        "fra_w" to "AdaptationPartial",
        "frm_w" to "LambdaControlAvg",
        "ti_w" to "InjectionTime",
        "ti_l" to "InjectionTimeLong",
        "wped_w" to "AccelPedalPosition",
        "wdkba" to "ThrottlePlateAngle",
        "tmot" to "CoolantTemperature",
        "tmotlin" to "CoolantTemperatureLinear",
        "tans" to "IntakeAirTemperature",
        "tanslin" to "IntakeAirTemperatureLinear",
        "wub" to "BatteryVoltage",
        "gangi" to "SelectedGear",
        "vfil_w" to "VehicleSpeed",
        "lamfa_w" to "TargetAFRDriverRequest",
        "lamsbg_w" to "AirFuelRatioRequired",
        "lamsoni_w" to "AirFuelRatioCurrent",
        "zwist_w" to "IgnitionTimingAngle",
        "zwist" to "IgnitionTimingAngle",
        "zwout" to "IgnitionTimingAngleOverall",
        "pu_w" to "AtmosphericPressure",
        "pus_w" to "AtmosphericPressure",
        "fho_w" to "AltitudeCorrectionFactor",
        "tabgm_w" to "EGTModelBeforeCat",
        "prhd_w" to "RailPressure",
        "prhdsol_w" to "RailPressureTarget",
        "prist_w" to "RailPressure",
        "prsoll_w" to "RailPressureTarget",
        "prist_u" to "RailPressure8bit",
        "B_bl" to "BrakeLight",
        "B_br" to "BrakePedal",
        "dwkr" to "IgnitionRetardKnockControl",
        "wkrm" to "AvgIgnitionRetardKnockControl",
        "uhfm_w" to "MAFVoltage",
        "dmllri_w" to "IdleSpeedPID-I",
        "dlahi_w" to "LambdaPID-I",
        "dlahp_w" to "LambdaPID-P",
        "fzabgs_w" to "CountMisfireTotal",
    )

    /** Per-cylinder array element aliases. */
    val ARRAY_ELEMENT_ALIASES = mapOf(
        ("dwkrz" to 0) to "IgnitionRetardCyl1",
        ("dwkrz" to 1) to "IgnitionRetardCyl2",
        ("dwkrz" to 2) to "IgnitionRetardCyl3",
        ("dwkrz" to 3) to "IgnitionRetardCyl4",
        ("rkrn_w" to 0) to "KnockVoltageCyl1",
        ("rkrn_w" to 1) to "KnockVoltageCyl2",
        ("rkrn_w" to 2) to "KnockVoltageCyl3",
        ("rkrn_w" to 3) to "KnockVoltageCyl4",
        ("fzabgzyl_w" to 0) to "CountMisfireCyl1",
        ("fzabgzyl_w" to 1) to "CountMisfireCyl2",
        ("fzabgzyl_w" to 2) to "CountMisfireCyl3",
        ("fzabgzyl_w" to 3) to "CountMisfireCyl4",
    )

    /** Array signals to expand to per-cylinder entries. */
    val EXPAND_ARRAYS = mapOf(
        "dwkrz" to 4,
        "rkrn_w" to 4,
        "fzabgzyl_w" to 4,
        "prista_w" to 4,
    )

    /**
     * Parse an A2L file.
     * Extracts COMPU_METHODs, MEASUREMENTs, CHARACTERISTICs, AXIS_PTS, and RECORD_LAYOUTs.
     */
    fun parse(file: File): A2lParseResult {
        val content = file.readText(LATIN1)
        return parse(content)
    }

    /**
     * Parse A2L content from a string (for testing and internal use).
     * Comments are stripped first so a commented-out `/end …` or `/begin …`
     * can't corrupt block matching on real-world A2L files.
     */
    fun parse(content: String): A2lParseResult {
        require(!content.startsWith("\u000b\u0000\u0000\u0000WinOLS File\u0000")) {
            "This is a WinOLS KP file, not an A2L. Import it through the KP map-pack workflow."
        }
        val clean          = stripComments(content)
        val modCommon      = parseModCommon(clean)
        val methods        = parseCompuMethods(clean)
        val (measurements, withoutAddress) = readMeasurements(clean)
        val recordLayouts  = parseRecordLayouts(clean)
        val axisPts        = parseAxisPts(clean)
        val characteristics = parseCharacteristics(clean)
        return A2lParseResult(
            methods, measurements, characteristics, axisPts, recordLayouts, modCommon, withoutAddress
        )
    }

    private fun parseAddressLong(token: String): Long? {
        val t = token.trim()
        return if (t.startsWith("0x", ignoreCase = true)) {
            t.substring(2).toLongOrNull(16)
        } else {
            t.toLongOrNull(10)
        }
    }

    fun parseModCommon(content: String): A2lModCommon {
        val m = MOD_COMMON_PATTERN.find(content)
        val body = m?.groupValues?.get(1).orEmpty()
        val byteOrder = BYTE_ORDER_PATTERN.find(body)?.groupValues?.get(1)?.uppercase().orEmpty()

        val modParBody = MOD_PAR_PATTERN.find(content)?.groupValues?.get(1).orEmpty()
        val cpuType = CPU_TYPE_PATTERN.find(modParBody)?.groupValues?.get(1)?.trim().orEmpty()
        val lsbFirst = when {
            // Also MSB_LAST_MSW_FIRST and MSB_FIRST_MSW_LAST, which differ in the order of a long's words only.
            byteOrder.startsWith("MSB_LAST") -> true
            byteOrder.startsWith("MSB_FIRST") -> false
            // ASAP2 pairs BIG_ENDIAN with MSB_LAST, against everyday use, and tools write it either way.
            else -> LOW_BYTE_FIRST_CPU.containsMatchIn(cpuType)
        }
        val flashMappings = mutableListOf<A2lAddressMapping>()
        val ramSegments = mutableListOf<A2lMemoryRange>()

        fun extractFlashMappingsFrom(segmentOrModParBody: String) {
            val ifDataBlocks = IF_DATA_BLOCK_PATTERN.findAll(segmentOrModParBody).toList()
            if (ifDataBlocks.isNotEmpty()) {
                // Prefer flash-file protocols (ASAP1B_KWP2000 / XCP / CANAPE) over ETK / ASAP1B_CCP
                // emulation-RAM overlay mappings so non-identity ETK overlay offsets are never selected.
                val nonOverlayBlocks = ifDataBlocks.filterNot { blk ->
                    val proto = blk.groupValues[1]
                    proto.equals("ETK", ignoreCase = true) || proto.equals("ASAP1B_CCP", ignoreCase = true)
                }
                val blocksToScan = if (nonOverlayBlocks.any { ADDRESS_MAPPING_PATTERN.containsMatchIn(it.groupValues[2]) }) {
                    nonOverlayBlocks
                } else {
                    ifDataBlocks.filterNot { it.groupValues[1].equals("ETK", ignoreCase = true) }
                }
                for (blk in blocksToScan) {
                    for (am in ADDRESS_MAPPING_PATTERN.findAll(blk.groupValues[2])) {
                        val orig = parseAddressLong(am.groupValues[1]) ?: continue
                        val mapped = parseAddressLong(am.groupValues[2]) ?: continue
                        val len = parseAddressLong(am.groupValues[3]) ?: continue
                        if (len > 0L && orig != mapped) {
                            flashMappings += A2lAddressMapping(orig, mapped, len)
                        }
                    }
                }
            } else {
                for (am in ADDRESS_MAPPING_PATTERN.findAll(segmentOrModParBody)) {
                    val orig = parseAddressLong(am.groupValues[1]) ?: continue
                    val mapped = parseAddressLong(am.groupValues[2]) ?: continue
                    val len = parseAddressLong(am.groupValues[3]) ?: continue
                    if (len > 0L && orig != mapped) {
                        flashMappings += A2lAddressMapping(orig, mapped, len)
                    }
                }
            }
        }

        if (modParBody.isNotEmpty()) {
            var sawSegment = false
            for (seg in MEMORY_SEGMENT_PATTERN.findAll(modParBody)) {
                sawSegment = true
                val memType = seg.groupValues[1]
                val segAddr = parseAddressLong(seg.groupValues[2]) ?: continue
                val segLen = parseAddressLong(seg.groupValues[3]) ?: continue
                val segBody = seg.groupValues[4]
                if (memType.equals("RAM", ignoreCase = true)) {
                    if (segLen > 0L) ramSegments += A2lMemoryRange(segAddr, segLen)
                    continue
                }
                extractFlashMappingsFrom(segBody)
            }
            if (!sawSegment) {
                extractFlashMappingsFrom(modParBody)
            }
        }

        if (m == null && cpuType.isEmpty() && flashMappings.isEmpty() && ramSegments.isEmpty()) {
            return A2lModCommon()
        }

        return A2lModCommon(
            lsbFirst = lsbFirst,
            alignmentByte = ALIGN_BYTE_PATTERN.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 1,
            alignmentWord = ALIGN_WORD_PATTERN.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 1,
            alignmentLong = ALIGN_LONG_PATTERN.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 1,
            alignmentFloat32 = ALIGN_FLOAT32_PATTERN.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 1,
            cpuType = cpuType,
            addressMappings = flashMappings,
            ramSegments = ramSegments,
        )
    }

    /**
     * Remove ASAP2 block (`/* … */`) and line (`//`) comments, preserving any
     * that appear inside quoted strings (A2L LongIdentifiers). Comment bodies are
     * replaced with a space so surrounding tokens stay separated.
     */
    fun stripComments(content: String): String {
        val out = StringBuilder(content.length)
        var i = 0
        val n = content.length
        var inStr = false
        while (i < n) {
            val c = content[i]
            if (inStr) {
                out.append(c)
                if (c == '\\' && i + 1 < n) { out.append(content[i + 1]); i += 2; continue }
                if (c == '"') inStr = false
                i++
            } else when {
                c == '"' -> { inStr = true; out.append(c); i++ }
                c == '/' && i + 1 < n && content[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < n && !(content[i] == '*' && content[i + 1] == '/')) i++
                    i += 2
                    out.append(' ')
                }
                c == '/' && i + 1 < n && content[i + 1] == '/' -> {
                    while (i < n && content[i] != '\n') i++
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    fun parseCompuMethods(content: String): Map<String, A2lCompuMethod> {
        val methods = mutableMapOf<String, A2lCompuMethod>()

        for (m in COMPU_METHOD_PATTERN.findAll(content)) {
            val name = m.groupValues[1]
            val desc = m.groupValues[2].replace("\"\"", "\"")
            val block = m.value

            // Unit is the 3rd quoted string (index 2); format is 2nd (index 1)
            val quotedStrings = QUOTED_STRING_PATTERN.findAll(block)
                .map { it.groupValues[1].replace("\"\"", "\"") }.toList()
            val unit = if (quotedStrings.size > 2) quotedStrings[2] else ""
            val formatStr = if (quotedStrings.size > 1) quotedStrings[1] else ""

            val coeffsMatch = COEFFS_PATTERN.find(block)
            val linearMatch = if (coeffsMatch == null) COEFFS_LINEAR_PATTERN.find(block) else null
            val coeffs = when {
                coeffsMatch != null -> {
                    val parsed = (1..6).map { coeffsMatch.groupValues[it].toDoubleOrNull() }
                    if (parsed.all { it != null && it.isFinite() }) {
                        DoubleArray(6) { parsed[it]!! }
                    } else {
                        doubleArrayOf(0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
                    }
                }
                linearMatch != null -> {
                    // COEFFS_LINEAR a b: PHYS = a * INT + b  ==>  INT = (1*PHYS - b) / a
                    val a = linearMatch.groupValues[1].toDoubleOrNull()
                    val b = linearMatch.groupValues[2].toDoubleOrNull()
                    if (a != null && b != null && a.isFinite() && b.isFinite() && a != 0.0) {
                        doubleArrayOf(0.0, 1.0, -b, 0.0, 0.0, a)
                    } else {
                        doubleArrayOf(0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
                    }
                }
                else -> doubleArrayOf(0.0, 1.0, 0.0, 0.0, 0.0, 1.0)  // identity
            }

            methods[name] = A2lCompuMethod(
                name = name,
                description = desc,
                unit = unit,
                coeffs = coeffs,
                formatStr = formatStr
            )
        }

        return methods
    }

    /** ECU_ADDRESS, else the number on the IF_DATA lines; null if there is none or the lines disagree. */
    private fun measurementAddress(body: String): Long? {
        ECU_ADDRESS_PATTERN.find(body)?.let { return parseAddressLong(it.groupValues[1]) }
        return IF_DATA_LINE_ADDRESS_PATTERN.findAll(body)
            .filter { it.groups[1] == null }
            .map { parseAddressLong(it.groupValues[2]) }
            .distinct()
            .singleOrNull()
    }

    fun parseMeasurements(content: String): List<A2lMeasurement> = readMeasurements(content).first

    /** The measurements, and how many MEASUREMENT blocks were left out for want of an address. */
    private fun readMeasurements(content: String): Pair<List<A2lMeasurement>, Int> {
        var withoutAddress = 0
        val measurements = mutableListOf<A2lMeasurement>()
        val seenNames = mutableSetOf<String>()

        for (m in MEASUREMENT_PATTERN.findAll(content)) {
            val name = m.groupValues[1]
            val desc = m.groupValues[2].replace("\"\"", "\"")
            val dtype = m.groupValues[3]
            val cmName = m.groupValues[4]
            val resolution = m.groupValues[5].toDoubleOrNull() ?: 0.0
            val accuracy = m.groupValues[6].toDoubleOrNull() ?: 0.0
            val lo = m.groupValues[7].toDoubleOrNull() ?: 0.0
            val hi = m.groupValues[8].toDoubleOrNull() ?: 0.0
            val rest = m.groupValues[9]

            val addr = measurementAddress(rest)
            if (addr == null) {
                withoutAddress++
                continue
            }

            val arrayMatch = ARRAY_SIZE_PATTERN.find(rest)
            val arraySize = arrayMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val bitMask = BIT_MASK_PATTERN.find(rest)?.let { parseAddressLong(it.groupValues[1])?.toInt() } ?: 0

            val sizeBytes = dataTypeToSizeBytes(dtype)

            if (arraySize > 0 && name in EXPAND_ARRAYS) {
                val count = minOf(arraySize, EXPAND_ARRAYS[name]!!)
                for (i in 0 until count) {
                    val elemName = "${name}_$i"
                    if (!seenNames.add(elemName)) continue   // skip duplicate
                    val elemAddr = addr + i * sizeBytes
                    measurements.add(
                        A2lMeasurement(
                            name = elemName,
                            description = "$desc (Zyl ${i + 1})",
                            dataType = dtype,
                            compuMethodName = cmName,
                            resolution = resolution,
                            accuracy = accuracy,
                            lowerLimit = lo,
                            upperLimit = hi,
                            ecuAddress = elemAddr,
                            arraySize = 0,
                            bitMask = bitMask
                        )
                    )
                }
            } else {
                if (!seenNames.add(name)) continue          // skip duplicate
                measurements.add(
                    A2lMeasurement(
                        name = name,
                        description = desc,
                        dataType = dtype,
                        compuMethodName = cmName,
                        resolution = resolution,
                        accuracy = accuracy,
                        lowerLimit = lo,
                        upperLimit = hi,
                        ecuAddress = addr,
                        arraySize = arraySize,
                        bitMask = bitMask
                    )
                )
            }
        }

        return measurements to withoutAddress
    }

    /**
     * Convert A2L COMPU_METHOD to ME7Logger conversion parameters.
     *
     * A2L RAT_FUNC: INT = (a·PHYS² + b·PHYS + c) / (d·PHYS² + e·PHYS + f)
     *
     * Linear (a=0, d=0, e=0): PHYS = INT·(f/b) - (c/b) → Factor=f/b, Offset=c/b, Inverse=0
     * Inverse (a=0, b=0, d=0, f=0): PHYS = c/(e·INT) → Factor=c/e, Offset=0, Inverse=1
     *
     * LIMITATION (MVP): genuinely quadratic RAT_FUNC, FORM/formula, and TAB_INTP
     * COMPU_METHODs are not supported and fall through to identity below — the map
     * then shows RAW values (unscaled). This is intentional for the current A2L→XDF
     * scope; such methods are uncommon for the calibration tables MxT targets.
     */
    fun compuToEcuConversion(cm: A2lCompuMethod): EcuConversion {
        val a = cm.coeffs[0]; val b = cm.coeffs[1]; val c = cm.coeffs[2]
        val d = cm.coeffs[3]; val e = cm.coeffs[4]; val f = cm.coeffs[5]

        // Inverse: INT = c / (e*PHYS + f) → PHYS = (c/e)/INT - (f/e)
        if (b == 0.0 && a == 0.0 && d == 0.0 && e != 0.0) {
            return EcuConversion(factor = c / e, offset = 0.0, inverse = 1, inverseOffset = f / e)
        }

        // Linear: INT = (b*PHYS + c) / f → PHYS = INT * (f/b) - (c/b)
        if (a == 0.0 && d == 0.0 && e == 0.0 && b != 0.0) {
            return EcuConversion(factor = f / b, offset = c / b, inverse = 0)
        }

        // Identity / unsupported
        return EcuConversion(factor = 1.0, offset = 0.0, inverse = 0)
    }

    /**
     * Build ME7Logger .ecu entries from parsed A2L data.
     */
    fun buildEcuEntries(
        measurements: List<A2lMeasurement>,
        methods: Map<String, A2lCompuMethod>
    ): List<EcuEntry> {
        return measurements.mapNotNull { meas ->
            val cm = methods[meas.compuMethodName] ?: return@mapNotNull null
            val (size, signed) = dataTypeToSizeSigned(meas.dataType)
            if (size > 2) return@mapNotNull null  // ME7Logger only supports 1 and 2 byte

            val conv = compuToEcuConversion(cm)
            val alias = resolveAlias(meas.name)
            // ASAP2 BIT_MASK selects bits within the 1-2 byte word; both native loggers right-shift
            // masked bits to bit 0 before applying factor/offset, matching ASAP2's default conversion.
            val widthMask = if (size == 1) 0xFF else 0xFFFF
            val rawMask = meas.bitMask and widthMask
            val bitmask = if (signed == 1 && rawMask == widthMask) 0x0000 else rawMask

            EcuEntry(
                name = meas.name,
                alias = alias,
                address = meas.ecuAddress,
                size = size,
                bitmask = bitmask,
                unit = cm.unit,
                signed = signed,
                inverse = conv.inverse,
                factor = conv.factor,
                offset = conv.offset,
                comment = meas.description
            )
        }.sortedBy { it.address }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // RECORD_LAYOUT parser
    // ─────────────────────────────────────────────────────────────────────────

    fun parseRecordLayouts(content: String): Map<String, A2lRecordLayout> {
        val result = mutableMapOf<String, A2lRecordLayout>()
        for (m in RECORD_LAYOUT_PATTERN.findAll(content)) {
            val name  = m.groupValues[1]
            val block = m.groupValues[2]

            val fncMatch  = FNC_VALUES_ENTRY.find(block)
            val axXMatch  = AXIS_PTS_X_ENTRY.find(block)
            val axYMatch  = AXIS_PTS_Y_ENTRY.find(block)
            val noXMatch  = NO_AXIS_PTS_X_ENTRY.find(block)
            val noYMatch  = NO_AXIS_PTS_Y_ENTRY.find(block)

            val isCol = fncMatch?.groupValues?.get(3)?.trim()?.startsWith("COLUMN") ?: false

            result[name] = A2lRecordLayout(
                name        = name,
                fncValues   = fncMatch?.let  { A2lLayoutEntry(it.groupValues[1].toInt(), it.groupValues[2]) },
                axisPtsX    = axXMatch?.let  { A2lLayoutEntry(it.groupValues[1].toInt(), it.groupValues[2]) },
                axisPtsY    = axYMatch?.let  { A2lLayoutEntry(it.groupValues[1].toInt(), it.groupValues[2]) },
                noAxisPtsX  = noXMatch?.let  { A2lLayoutEntry(it.groupValues[1].toInt(), it.groupValues[2]) },
                noAxisPtsY  = noYMatch?.let  { A2lLayoutEntry(it.groupValues[1].toInt(), it.groupValues[2]) },
                isColumnDir = isCol
            )
        }
        return result
    }

    // ─────────────────────────────────────────────────────────────────────────
    // AXIS_PTS parser
    // ─────────────────────────────────────────────────────────────────────────

    fun parseAxisPts(content: String): Map<String, A2lAxisPts> {
        val result = mutableMapOf<String, A2lAxisPts>()
        for (m in AXIS_PTS_BLOCK_PATTERN.findAll(content)) {
            val name        = m.groupValues[1]
            val desc        = m.groupValues[2].replace("\"\"", "\"")
            val addrStr     = m.groupValues[3]
            val inputQty    = m.groupValues[4]
            val recLayout   = m.groupValues[5]
            // group 6 = maxDiff, ignore
            val compuMethod = m.groupValues[7]
            val count       = m.groupValues[8].toIntOrNull() ?: 1

            val address = parseAddressLong(addrStr) ?: continue

            result[name] = A2lAxisPts(
                name             = name,
                description      = desc,
                address          = address,
                inputQuantity    = inputQty,
                recordLayoutName = recLayout,
                compuMethodName  = compuMethod,
                count            = count
            )
        }
        return result
    }

    // ─────────────────────────────────────────────────────────────────────────
    // CHARACTERISTIC parser
    // ─────────────────────────────────────────────────────────────────────────

    fun parseCharacteristics(content: String): List<A2lCharacteristic> {
        val result = mutableListOf<A2lCharacteristic>()
        for (m in CHARACTERISTIC_PATTERN.findAll(content)) {
            val name        = m.groupValues[1]
            val desc        = m.groupValues[2].replace("\"\"", "\"")
            val type        = m.groupValues[3]
            val addrStr     = m.groupValues[4]
            val recLayout   = m.groupValues[5]
            // group 6 = maxDiff
            val compuMethod = m.groupValues[7]
            val lo          = m.groupValues[8].toDoubleOrNull() ?: 0.0
            val hi          = m.groupValues[9].toDoubleOrNull() ?: 0.0
            val rest        = m.groupValues[10]

            val address = parseAddressLong(addrStr) ?: continue

            val axes = AXIS_DESCR_PATTERN.findAll(rest).map { ax ->
                val axType   = ax.groupValues[1]
                val inputQty = ax.groupValues[2]
                val axCm     = ax.groupValues[3]
                val count    = ax.groupValues[4].toIntOrNull() ?: 1
                val axLo     = ax.groupValues[5].toDoubleOrNull() ?: 0.0
                val axHi     = ax.groupValues[6].toDoubleOrNull() ?: 0.0
                val axRest   = ax.groupValues[7]
                val ptsRef   = AXIS_PTS_REF_PATTERN.find(axRest)?.groupValues?.get(1) ?: ""
                val fixVals  = if (axType == "FIX_AXIS") parseFixAxisValues(axRest, count) else emptyList()
                A2lAxisDescr(axType, inputQty, axCm, count, axLo, axHi, ptsRef, fixVals)
            }.toList()

            result.add(A2lCharacteristic(name, desc, type, address, recLayout, compuMethod, lo, hi, axes))
        }
        return result
    }

    private fun parseFixAxisValues(axRest: String, count: Int): List<Pair<Int, Float>> {
        val listMatch = FIX_AXIS_PAR_LIST_PATTERN.find(axRest)
        if (listMatch != null) {
            val nums = Regex("""[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?""")
                .findAll(listMatch.groupValues[1])
                .mapNotNull { it.value.toFloatOrNull() }
                .toList()
            if (nums.isNotEmpty()) return nums.take(maxOf(count, nums.size)).mapIndexed { i, v -> i to v }
        }
        val distMatch = FIX_AXIS_PAR_DIST_PATTERN.find(axRest)
        if (distMatch != null) {
            val offset = distMatch.groupValues[1].toDoubleOrNull() ?: 0.0
            val dist = distMatch.groupValues[2].toDoubleOrNull() ?: 1.0
            val n = distMatch.groupValues[3].toIntOrNull()?.takeIf { it > 0 } ?: count
            return (0 until n).map { i -> i to (offset + i * dist).toFloat() }
        }
        val parMatch = FIX_AXIS_PAR_PATTERN.find(axRest)
        if (parMatch != null) {
            val offset = parMatch.groupValues[1].toDoubleOrNull() ?: 0.0
            val shift = parMatch.groupValues[2].toIntOrNull() ?: 0
            val n = parMatch.groupValues[3].toIntOrNull()?.takeIf { it > 0 } ?: count
            val step = Math.pow(2.0, shift.toDouble())
            return (0 until n).map { i -> i to (offset + i * step).toFloat() }
        }
        return (0 until maxOf(count, 1)).map { i -> i to i.toFloat() }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // A2L → TableDefinition conversion (for use in BinParser)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Convert a list of A2L CHARACTERISTICs to [TableDefinition]s that BinParser
     * can read directly, honoring [modCommon] byte order and alignment padding.
     */
    fun toTableDefinitions(
        characteristics: List<A2lCharacteristic>,
        compuMethods: Map<String, A2lCompuMethod>,
        recordLayouts: Map<String, A2lRecordLayout>,
        axisPtsList: Map<String, A2lAxisPts>,
        modCommon: A2lModCommon = A2lModCommon()
    ): List<TableDefinition> = characteristics.mapNotNull { char ->
        characteristicToTableDef(char, compuMethods, recordLayouts, axisPtsList, modCommon)
    }

    private fun alignOffset(offset: Long, align: Int): Long {
        if (align <= 1) return offset
        val rem = offset % align
        return if (rem == 0L) offset else offset + (align - rem)
    }

    private fun characteristicToTableDef(
        char: A2lCharacteristic,
        compuMethods: Map<String, A2lCompuMethod>,
        recordLayouts: Map<String, A2lRecordLayout>,
        axisPtsList: Map<String, A2lAxisPts>,
        modCommon: A2lModCommon
    ): TableDefinition? {
        if (modCommon.isRamCharacteristic(char.address)) return null
        for (ax in char.axes) {
            if (ax.axisType == "COM_AXIS" && ax.axisPtsRef.isNotEmpty()) {
                val pts = axisPtsList[ax.axisPtsRef]
                if (pts != null && modCommon.isRamCharacteristic(pts.address)) return null
            }
        }
        val charBinAddr = modCommon.toBinOffset(char.address)
        if (charBinAddr !in 0L..0x01FF_FFFFL) return null
        val layout  = recordLayouts[char.recordLayoutName]
        val zCm     = compuMethods[char.compuMethodName]
        val zEq     = zCm?.let { buildEquation(compuToEcuConversion(it)) } ?: "X"
        val zUnit   = zCm?.unit ?: ""
        val zSigned = layout?.fncValues?.let { isSignedType(it.dataType) } ?: false
        val zFloat  = layout?.fncValues?.dataType == "FLOAT32_IEEE"
        val zBits   = layout?.fncValues?.let { dataTypeSizeBits(it.dataType) } ?: 16
        val isColMaj = layout?.isColumnDir ?: false
        val lsbFirst = modCommon.lsbFirst

        fun buildAxisDef(
            axisId: String,
            descr: A2lAxisDescr,
            xCount: Int,
            yCount: Int,
            isX: Boolean
        ): AxisDefinition {
            val count = descr.count
            val cm = compuMethods[descr.compuMethodName]
            val eq = cm?.let { buildEquation(compuToEcuConversion(it)) } ?: "X"
            val unit = cm?.unit ?: ""
            if (descr.axisType == "FIX_AXIS") {
                val vals = descr.fixAxisValues.ifEmpty { (0 until maxOf(count, 1)).map { i -> i to i.toFloat() } }
                return AxisDefinition(
                    id              = axisId,
                    type            = 0,
                    address         = 0,
                    indexCount      = count,
                    sizeBits        = 16,
                    rowCount        = 1,
                    columnCount     = count,
                    unit            = unit,
                    equation        = eq,
                    varId           = "X",
                    axisValues      = vals,
                    majorStrideBits = -32,
                    lsbFirst        = lsbFirst
                )
            }
            val axLayout = resolveAxisField(descr, layout, axisPtsList, recordLayouts, isX = isX)
            val bits = axLayout?.let { dataTypeSizeBits(it.dataType) } ?: 8
            val signed = axLayout?.let { isSignedType(it.dataType) } ?: false
            val isFloat = axLayout?.dataType == "FLOAT32_IEEE"
            val addr = resolveAxisAddress(descr, layout, charBinAddr, axisPtsList, recordLayouts, xCount, yCount, isX, modCommon)
            return makeAxis(axisId, addr, 1, count, bits, signed, unit, eq, isFloat = isFloat, lsbFirst = lsbFirst)
        }

        return when (char.type) {
            "VALUE" -> {
                val zAxis = makeAxis(
                    id = "z", address = charBinAddr.toInt(),
                    rows = 1, cols = 1, sizeBits = zBits, signed = zSigned,
                    unit = zUnit, eq = zEq, isFloat = zFloat, lsbFirst = lsbFirst
                )
                TableDefinition(char.name, char.description, null, null, zAxis)
            }

            "CURVE" -> {
                val xDescr = char.axes.getOrNull(0) ?: return null
                val xCount = xDescr.count
                val zAddr  = resolveZDataAddress(layout, charBinAddr, xCount, 1, modCommon)
                val xAxis  = buildAxisDef("x", xDescr, xCount, 1, isX = true)
                val zAxis  = makeAxis("z", zAddr, 1, xCount, zBits, zSigned, zUnit, zEq,
                    isColMaj = isColMaj, isFloat = zFloat, lsbFirst = lsbFirst)
                TableDefinition(char.name, char.description, xAxis, null, zAxis)
            }

            "MAP" -> {
                val xDescr = char.axes.getOrNull(0) ?: return null
                val yDescr = char.axes.getOrNull(1) ?: return null
                val xCount = xDescr.count
                val yCount = yDescr.count
                val zAddr  = resolveZDataAddress(layout, charBinAddr, xCount, yCount, modCommon)
                val xAxis  = buildAxisDef("x", xDescr, xCount, yCount, isX = true)
                val yAxis  = buildAxisDef("y", yDescr, xCount, yCount, isX = false)
                val zAxis  = makeAxis("z", zAddr, yCount, xCount, zBits, zSigned, zUnit, zEq,
                    isColMaj = isColMaj, isFloat = zFloat, lsbFirst = lsbFirst)
                TableDefinition(char.name, char.description, xAxis, yAxis, zAxis)
            }

            else -> null  // CUBOID, CUBE_4, CUBE_5 not yet supported
        }
    }

    /**
     * Compute the binary address of an axis (x or y) within a CHARACTERISTIC.
     * Handles both STD_AXIS (embedded in the characteristic record) and
     * COM_AXIS (separate AXIS_PTS block with its own address).
     */
    private fun resolveAxisAddress(
        descr: A2lAxisDescr,
        layout: A2lRecordLayout?,
        charBinAddress: Long,
        axisPtsList: Map<String, A2lAxisPts>,
        recordLayouts: Map<String, A2lRecordLayout>,
        xCount: Int,
        yCount: Int,
        isX: Boolean,
        modCommon: A2lModCommon
    ): Int {
        return when {
            descr.axisType == "FIX_AXIS" -> 0
            descr.axisType == "COM_AXIS" && descr.axisPtsRef.isNotEmpty() -> {
                val pts = axisPtsList[descr.axisPtsRef] ?: return 0
                val ptsLayout = recordLayouts[pts.recordLayoutName]
                computeAxisPtsDataOffset(pts, ptsLayout, modCommon)
            }
            else -> computeEmbeddedAxisOffset(charBinAddress, layout, xCount, yCount, isX, modCommon)
        }
    }

    /** Address of z-data within a CHARACTERISTIC's record. */
    private fun resolveZDataAddress(
        layout: A2lRecordLayout?,
        charBinAddress: Long,
        xCount: Int,
        yCount: Int,
        modCommon: A2lModCommon
    ): Int = computeBlockOffset(charBinAddress, layout, xCount, yCount, role = "z", modCommon = modCommon)

    /**
     * Compute the offset of the actual axis values within an AXIS_PTS block,
     * honoring MOD_COMMON alignment between NO_AXIS_PTS_X and AXIS_PTS_X.
     */
    private fun computeAxisPtsDataOffset(
        pts: A2lAxisPts,
        layout: A2lRecordLayout?,
        modCommon: A2lModCommon
    ): Int {
        val ptsBinAddress = modCommon.toBinOffset(pts.address)
        if (layout == null) return ptsBinAddress.toInt()

        data class Entry(val pos: Int, val dtype: String, val count: Int, val isTarget: Boolean)
        val entries = buildList {
            layout.noAxisPtsX?.let { add(Entry(it.position, it.dataType, 1, false)) }
            layout.axisPtsX?.let   { add(Entry(it.position, it.dataType, pts.count, true)) }
        }.sortedBy { it.pos }

        var offset = ptsBinAddress
        for (e in entries) {
            offset = alignOffset(offset, modCommon.alignmentFor(e.dtype))
            if (e.isTarget) return offset.toInt()
            offset += dataTypeToSizeBytes(e.dtype).toLong() * e.count
        }
        return ptsBinAddress.toInt()
    }

    /** Compute the offset of an embedded axis (STD_AXIS x or y) within a CHARACTERISTIC record. */
    private fun computeEmbeddedAxisOffset(
        baseAddress: Long,
        layout: A2lRecordLayout?,
        xCount: Int,
        yCount: Int,
        isX: Boolean,
        modCommon: A2lModCommon
    ): Int = computeBlockOffset(baseAddress, layout, xCount, yCount, role = if (isX) "x" else "y", modCommon = modCommon)

    /**
     * Walk the RECORD_LAYOUT in position order (with MOD_COMMON alignment padding)
     * and return the byte address of the element with [role] ("x", "y", or "z").
     */
    private fun computeBlockOffset(
        baseAddress: Long,
        layout: A2lRecordLayout?,
        xCount: Int,
        yCount: Int,
        role: String,
        modCommon: A2lModCommon = A2lModCommon()
    ): Int {
        if (layout == null) {
            return (baseAddress + when (role) {
                "x"  -> 0L
                "y"  -> xCount.toLong()
                "z"  -> xCount.toLong() + yCount.toLong()
                else -> 0L
            }).toInt()
        }

        data class Entry(val role2: String, val pos: Int, val dtype: String, val count: Int)
        val entries = buildList {
            layout.noAxisPtsX?.let { add(Entry("no_x", it.position, it.dataType, 1)) }
            layout.noAxisPtsY?.let { add(Entry("no_y", it.position, it.dataType, 1)) }
            layout.axisPtsX?.let   { add(Entry("x",    it.position, it.dataType, xCount)) }
            layout.axisPtsY?.let   { add(Entry("y",    it.position, it.dataType, yCount)) }
            layout.fncValues?.let  { add(Entry("z",    it.position, it.dataType, xCount * maxOf(yCount, 1))) }
        }.sortedBy { it.pos }

        var offset = baseAddress
        for (entry in entries) {
            offset = alignOffset(offset, modCommon.alignmentFor(entry.dtype))
            if (entry.role2 == role) return offset.toInt()
            offset += dataTypeToSizeBytes(entry.dtype).toLong() * entry.count
        }
        return baseAddress.toInt()
    }

    private fun resolveAxisField(
        descr: A2lAxisDescr,
        layout: A2lRecordLayout?,
        axisPtsList: Map<String, A2lAxisPts>,
        recordLayouts: Map<String, A2lRecordLayout>,
        isX: Boolean
    ): A2lLayoutEntry? {
        if (descr.axisType == "COM_AXIS" && descr.axisPtsRef.isNotEmpty()) {
            val ptsLayout = axisPtsList[descr.axisPtsRef]?.let { recordLayouts[it.recordLayoutName] }
            if (ptsLayout?.axisPtsX != null) return ptsLayout.axisPtsX
        }
        return if (isX) layout?.axisPtsX else layout?.axisPtsY
    }

    /** Build an AxisDefinition honoring the A2L's byte order and float flags. */
    private fun makeAxis(
        id: String,
        address: Int,
        rows: Int,
        cols: Int,
        sizeBits: Int,
        signed: Boolean,
        unit: String,
        eq: String,
        isColMaj: Boolean = false,
        isFloat: Boolean = false,
        lsbFirst: Boolean = false
    ) = AxisDefinition(
        id            = id,
        type          = (if (signed) 1 else 0) or (if (lsbFirst) 0x02 else 0) or (if (isFloat) 0x10000 else 0),
        address       = address,
        indexCount    = rows * cols,
        sizeBits      = sizeBits,
        rowCount      = rows,
        columnCount   = cols,
        unit          = unit,
        equation      = eq,
        varId         = "X",
        axisValues    = emptyList(),
        lsbFirst      = lsbFirst,
        isFloat       = isFloat,
        isColumnMajor = isColMaj
    )

    /** Build a JavaScript equation string from an EcuConversion (linear/inverse). */
    private fun buildEquation(conv: EcuConversion): String = when {
        conv.inverse == 1 && conv.inverseOffset != 0.0 -> "${conv.factor} / X - ${conv.inverseOffset}"
        conv.inverse == 1               -> "${conv.factor} / X"
        conv.factor == 1.0 && conv.offset == 0.0 -> "X"
        conv.factor == 1.0              -> "X - ${conv.offset}"
        conv.offset == 0.0              -> "X * ${conv.factor}"
        else                            -> "X * ${conv.factor} - ${conv.offset}"
    }

    private fun dataTypeSizeBits(dtype: String): Int = when (dtype) {
        "UBYTE", "SBYTE"        -> 8
        "UWORD", "SWORD"        -> 16
        "ULONG", "SLONG"        -> 32
        "FLOAT32_IEEE"          -> 32
        else                    -> 16
    }

    private fun isSignedType(dtype: String): Boolean =
        dtype.startsWith("S") || dtype == "FLOAT32_IEEE"

    // ─────────────────────────────────────────────────────────────────────────

    private fun resolveAlias(name: String): String {
        ALIASES[name]?.let { return it }
        // Check array element pattern: "dwkrz_0" → lookup (dwkrz, 0)
        val arrMatch = Regex("""^(\w+)_(\d+)$""").find(name)
        if (arrMatch != null) {
            val base = arrMatch.groupValues[1]
            val idx = arrMatch.groupValues[2].toInt()
            ARRAY_ELEMENT_ALIASES[base to idx]?.let { return it }
        }
        return ""
    }

    private fun dataTypeToSizeBytes(dtype: String): Int = when (dtype) {
        "UBYTE", "SBYTE"   -> 1
        "UWORD", "SWORD"   -> 2
        "ULONG", "SLONG"   -> 4
        "FLOAT32_IEEE"     -> 4
        else               -> 2
    }

    private fun dataTypeToSizeSigned(dtype: String): Pair<Int, Int> = when (dtype) {
        "UBYTE" -> 1 to 0
        "SBYTE" -> 1 to 1
        "UWORD" -> 2 to 0
        "SWORD" -> 2 to 1
        "ULONG" -> 4 to 0
        "SLONG" -> 4 to 1
        "FLOAT32_IEEE" -> 4 to 1
        else -> 2 to 0
    }
}

/** Result of parsing an A2L file. */
data class A2lParseResult(
    val compuMethods: Map<String, A2lCompuMethod>,
    val measurements: List<A2lMeasurement>,
    val characteristics: List<A2lCharacteristic> = emptyList(),
    val axisPts: Map<String, A2lAxisPts> = emptyMap(),
    val recordLayouts: Map<String, A2lRecordLayout> = emptyMap(),
    val modCommon: A2lModCommon = A2lModCommon(),
    /** MEASUREMENT blocks that gave no address MxT can read, so are not in [measurements]. */
    val measurementsWithoutAddress: Int = 0
) {
    /**
     * Convert all CHARACTERISTICs to TableDefinitions for use in BinParser.
     * Only VALUE, CURVE, and MAP types are supported.
     */
    fun toTableDefinitions(): List<TableDefinition> =
        A2lParser.toTableDefinitions(characteristics, compuMethods, recordLayouts, axisPts, modCommon)
}
