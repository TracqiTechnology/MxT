package data.parser.xdf

import data.parser.winols.WinOlsScale
import org.jdom2.*
import org.jdom2.input.SAXBuilder
import java.io.*

/**
 * Pure stateless TunerPro XDF XML parser.
 * Reactive XDF loading is owned by [data.repository.StoreCalibrationRepository].
 */
object XdfParser {
    // ── Element / attribute name constants ────────────────────────────────
    private const val XDF_HEADER_TAG          = "XDFHEADER"
    private const val XDF_CONSTANT_TAG        = "XDFCONSTANT"
    private const val XDF_TABLE_TAG           = "XDFTABLE"
    private const val XDF_AXIS_TAG            = "XDFAXIS"
    private const val XDF_LABEL_TAG           = "LABEL"
    private const val XDF_EMBEDDED_TAG        = "EMBEDDEDDATA"
    private const val XDF_MATH_TAG            = "MATH"
    private const val XDF_VAR_TAG             = "VAR"
    private const val XDF_TABLE_TITLE_TAG     = "title"
    private const val XDF_TABLE_DESCRIPTION_TAG = "description"
    private const val XDF_ID_TAG              = "id"
    private const val XDF_INDEX_TAG           = "index"
    private const val XDF_VALUE_TAG           = "value"
    private const val XDF_INDEX_COUNT_TAG     = "indexcount"
    private const val XDF_UNITS_TAG           = "units"
    private const val XDF_DECIMAL_PL_TAG      = "decimalpl"
    private const val XDF_MIN_TAG             = "min"
    private const val XDF_MAX_TAG             = "max"
    private const val XDF_EMBED_INFO_TAG      = "embedinfo"
    private const val XDF_CATEGORY_TAG        = "CATEGORY"
    private const val XDF_CATEGORY_MEM_TAG    = "CATEGORYMEM"
    private const val XDF_BASEOFFSET_TAG      = "BASEOFFSET"
    private const val XDF_DEFAULTS_TAG        = "DEFAULTS"
    private const val XDF_DEFTITLE_TAG        = "deftitle"
    private const val XDF_AUTHOR_TAG          = "author"

    // EMBEDDEDDATA attributes
    private const val XDF_TYPE_FLAG           = "mmedtypeflags"
    private const val XDF_ADDRESS_TAG         = "mmedaddress"
    private const val XDF_SIZE_BITS_TAG       = "mmedelementsizebits"
    private const val XDF_ROW_COUNT_TAG       = "mmedrowcount"
    private const val XDF_COLUMN_COUNT_TAG    = "mmedcolcount"
    private const val XDF_MAJOR_STRIDE_TAG    = "mmedmajorstridebits"
    private const val XDF_MINOR_STRIDE_TAG    = "mmedminorstridebits"
    private const val XDF_EQUATION_TAG        = "equation"

    // ─────────────────────────────────────────────────────────────────────
    // Private helpers
    // ─────────────────────────────────────────────────────────────────────

    private fun parseInt(value: String?): Int {
        val trimmed = value?.trim()?.trimEnd(']', '}', ')') ?: return 0
        if (trimmed.isEmpty()) return 0
        // Explicit hex prefix only — never let Long.decode treat leading-zero decimals as octal!
        return if (trimmed.startsWith("0x", ignoreCase = true) || trimmed.startsWith("-0x", ignoreCase = true)) {
            val neg = trimmed.startsWith("-")
            val hex = trimmed.substring(if (neg) 3 else 2)
            val parsed = hex.toLongOrNull(16) ?: return 0
            (if (neg) -parsed else parsed).toInt()
        } else {
            trimmed.toLongOrNull(10)?.toInt() ?: 0
        }
    }

    private fun parseDouble(value: String?): Double =
        value?.trim()?.replace(',', '.')?.toDoubleOrNull() ?: Double.NaN

    private fun normalizeUniqueId(id: String?): String {
        val trimmed = id?.trim() ?: return ""
        if (trimmed.isEmpty()) return ""
        val parsed = if (trimmed.startsWith("0x", ignoreCase = true)) {
            trimmed.substring(2).toLongOrNull(16)
        } else {
            trimmed.toLongOrNull(10)
        }
        return if (parsed != null) "0x${parsed.toString(16).lowercase(java.util.Locale.ROOT)}"
        else trimmed.lowercase(java.util.Locale.ROOT)
    }

    private fun Attribute?.intOrDefault(default: Int = 0): Int =
        if (this == null) default else parseInt(value)

    // ─────────────────────────────────────────────────────────────────────

    /** Hardened JDOM2 SAXBuilder blocking DOCTYPE declarations and external XML entities (XXE). */
    private fun secureSaxBuilder(): SAXBuilder = SAXBuilder().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        setExpandEntities(false)
    }

    /**
     * Parses an XDF input stream and returns the header and sorted table definitions
     * without touching singleton state.  Visible to tests.
     *
     * Two-pass approach for linked axes (embedinfo type="3"):
     *  1. Parse all XDFTABLE/XDFCONSTANT elements, track uniqueid and axis links.
     *  2. Resolve type-3 linked axes by copying the linked table's z-axis definition
     *     into the referencing table's x or y axis.
     */
    private val XDF_CLOSE_TAG_REGEX = Regex("</XDFFORMAT>", RegexOption.IGNORE_CASE)

    /**
     * Some TunerPro / Dyno Spectrum XDFs (e.g. MED17 DTC XDFs) contain a premature
     * `</XDFFORMAT>` tag in the middle of the file followed by additional tables/constants
     * and a second closing `</XDFFORMAT>` at EOF. TunerPro's lenient parser accepts these;
     * when multiple closing tags exist, strip only the earlier ones and keep the final one.
     */
    private fun repairPrematureRootClose(xml: String): String? {
        val matches = XDF_CLOSE_TAG_REGEX.findAll(xml).toList()
        if (matches.size < 2) return null
        val lastRange = matches.last().range
        val sb = StringBuilder(xml.length)
        var cursor = 0
        for (m in matches) {
            if (m.range == lastRange) break
            sb.append(xml, cursor, m.range.first)
            cursor = m.range.last + 1
        }
        sb.append(xml, cursor, xml.length)
        return sb.toString()
    }

    /**
     * The MED17 "big" XDFs (every Bosch-named table of an ECU) end right after their last table,
     * with no `</XDFFORMAT>` at all. TunerPro accepts them, so close the root here. Only a file
     * whose last text closes a table or a constant qualifies: a copy cut off inside one is still
     * refused.
     */
    private fun repairMissingRootClose(xml: String): String? {
        val end = xml.trimEnd()
        val endsOnWholeElement = end.endsWith("</$XDF_TABLE_TAG>", ignoreCase = true) ||
            end.endsWith("</$XDF_CONSTANT_TAG>", ignoreCase = true)
        return if (endsOnWholeElement && !XDF_CLOSE_TAG_REGEX.containsMatchIn(xml)) "$end</XDFFORMAT>" else null
    }

    fun parseToList(inputStream: InputStream): Pair<XdfHeader, List<TableDefinition>> {
        val bytes = inputStream.readAllBytes()
        val bytesNoUtf8Bom = if (
            bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) bytes.copyOfRange(3, bytes.size) else bytes

        fun buildFromBytes(): Document = secureSaxBuilder().build(ByteArrayInputStream(bytes))
        fun buildIso(): Document = secureSaxBuilder().build(InputStreamReader(ByteArrayInputStream(bytesNoUtf8Bom), Charsets.ISO_8859_1))

        val document = try {
            buildFromBytes()
        } catch (e: Exception) {
            val isXmlOrEncodingError = e.cause is org.xml.sax.SAXParseException ||
                e is org.xml.sax.SAXParseException ||
                e is org.jdom2.input.JDOMParseException ||
                e is IOException ||
                e.cause is IOException
            if (!isXmlOrEncodingError) throw e
            try {
                // TunerPro XDF files are often Windows-1252 encoded; ISO-8859-1 accepts every byte value.
                buildIso()
            } catch (isoError: Exception) {
                val xml = String(bytesNoUtf8Bom, Charsets.ISO_8859_1)
                val repaired = repairPrematureRootClose(xml) ?: repairMissingRootClose(xml) ?: throw isoError
                secureSaxBuilder().build(StringReader(repaired))
            }
        }
        return parseDocument(document)
    }

    private fun parseDocument(document: Document): Pair<XdfHeader, List<TableDefinition>> {
        val rootElement = document.rootElement

        val header = parseHeader(rootElement.getChild(XDF_HEADER_TAG))

        // ── Pass 1: parse all tables ─────────────────────────────────────
        val parsedTables = mutableListOf<ParsedTable>()
        val constants    = mutableListOf<TableDefinition>()
        val uniqueIdMap  = mutableMapOf<String, TableDefinition>()

        for (element in rootElement.children) {
            when (element.name) {
                XDF_TABLE_TAG -> {
                    val parsed = parseTable(element, header) ?: continue
                    parsedTables.add(parsed)
                    val normId = normalizeUniqueId(parsed.uniqueId)
                    if (normId != "0x0" && normId.isNotBlank()) {
                        uniqueIdMap[normId] = parsed.definition
                    }
                }
                XDF_CONSTANT_TAG -> parseConstant(element, header)?.let { constants.add(it) }
            }
        }

        // ── Pass 2: resolve type-3 linked axes ──────────────────────────
        val definitions = mutableListOf<TableDefinition>()
        for (parsed in parsedTables) {
            var def = parsed.definition
            if (parsed.axisLinks.isNotEmpty()) {
                var xAxis = def.xAxis
                var yAxis = def.yAxis
                for ((axisId, linkId) in parsed.axisLinks) {
                    val linkedTable = uniqueIdMap[normalizeUniqueId(linkId)] ?: continue
                    val linkedZ = linkedTable.zAxis
                    val originalAxis = if (axisId == "x") def.xAxis else def.yAxis
                    val resolvedAxis = resolveLinkedAxis(axisId, originalAxis, linkedZ)
                    when (axisId) {
                        "x" -> xAxis = resolvedAxis
                        "y" -> yAxis = resolvedAxis
                    }
                }
                def = def.copy(xAxis = xAxis, yAxis = yAxis)
            }
            definitions.add(def)
        }
        definitions.addAll(constants)

        definitions.sortBy { it.toString() }
        return header to definitions
    }

    /**
     * Creates an axis definition for a linked (type-3) axis by using the linked
     * table's z-axis for address, encoding, equation, and units.  The original
     * axis provides the indexCount (number of breakpoints).
     */
    private fun resolveLinkedAxis(
        axisId: String,
        originalAxis: AxisDefinition?,
        linkedZ: AxisDefinition
    ): AxisDefinition {
        val indexCount = originalAxis?.indexCount?.takeIf { it > 0 }
            ?: maxOf(linkedZ.rowCount, linkedZ.columnCount, linkedZ.indexCount)
        return AxisDefinition(
            id              = axisId,
            type            = linkedZ.type,
            address         = linkedZ.address,
            indexCount      = indexCount,
            sizeBits        = linkedZ.sizeBits,
            rowCount        = linkedZ.rowCount,
            columnCount     = linkedZ.columnCount,
            unit            = linkedZ.unit,
            equation        = linkedZ.equation,
            varId           = linkedZ.varId,
            axisValues      = linkedZ.axisValues,
            majorStrideBits = 0,   // NOT virtual — we want BinParser to read from address
            minorStrideBits = linkedZ.minorStrideBits,
            lsbFirst        = linkedZ.lsbFirst,
            isFloat         = linkedZ.isFloat,
            isColumnMajor   = linkedZ.isColumnMajor,
            decimalPl       = linkedZ.decimalPl,
            min             = linkedZ.min,
            max             = linkedZ.max,
            categories      = originalAxis?.categories ?: linkedZ.categories
        )
    }

    // ─────────────────────────────────────────────────────────────────────
    // Header parsing
    // ─────────────────────────────────────────────────────────────────────

    private fun parseHeader(headerEl: Element?): XdfHeader {
        if (headerEl == null) return XdfHeader()

        var deftitle = ""
        var description = ""
        var author = ""
        var baseOffsetValue = 0
        var baseOffsetSubtract = false
        var defaultSizeBits = 8
        var defaultSigDigits = 2
        var defaultLsbFirst = true
        var defaultSigned = false
        var defaultFloat = false
        val categories = mutableMapOf<Int, String>()

        for (child in headerEl.children) {
            when (child.name) {
                XDF_DEFTITLE_TAG -> deftitle = child.textTrim
                "description"   -> description = child.textTrim
                XDF_AUTHOR_TAG  -> author = child.textTrim
                XDF_BASEOFFSET_TAG -> {
                    baseOffsetValue    = parseInt(child.getAttributeValue("offset"))
                    baseOffsetSubtract = child.getAttributeValue("subtract") == "1"
                }
                XDF_DEFAULTS_TAG -> {
                    defaultSizeBits  = child.getAttributeValue("datasizeinbits")?.toIntOrNull()?.takeIf { it >= 8 } ?: 8
                    defaultSigDigits = child.getAttributeValue("sigdigits")?.toIntOrNull() ?: 2
                    defaultLsbFirst  = child.getAttributeValue("lsbfirst") != "0"
                    defaultSigned    = child.getAttributeValue("signed") == "1"
                    defaultFloat     = child.getAttributeValue("float") == "1"
                }
                XDF_CATEGORY_TAG -> {
                    val idx  = parseInt(child.getAttributeValue(XDF_INDEX_TAG))
                    val name = child.getAttributeValue("name") ?: ""
                    categories[idx] = name
                }
            }
        }

        return XdfHeader(
            deftitle             = deftitle,
            description          = description,
            author               = author,
            baseOffsetValue      = baseOffsetValue,
            baseOffsetSubtract   = baseOffsetSubtract,
            defaultSizeBits      = defaultSizeBits,
            defaultSigDigits     = defaultSigDigits,
            defaultLsbFirst      = defaultLsbFirst,
            defaultSigned        = defaultSigned,
            defaultFloat         = defaultFloat,
            categories           = categories
        )
    }

    // ─────────────────────────────────────────────────────────────────────
    // EMBEDDEDDATA parsing helper — returns a partial AxisDefinition that
    // will be merged with the parent XDFAXIS children.
    // ─────────────────────────────────────────────────────────────────────

    private data class EmbedData(
        val type: Int,
        val hasTypeFlags: Boolean,
        val rawAddress: Int,
        val sizeBits: Int,
        val rowCount: Int,
        val columnCount: Int,
        val majorStrideBits: Int,
        val minorStrideBits: Int,
        val lsbFirst: Boolean?,   // null = inherit from DEFAULTS
        val isFloat: Boolean?,    // null = inherit from DEFAULTS
        val isColumnMajor: Boolean?
    )

    private fun parseEmbedData(el: Element, header: XdfHeader): EmbedData {
        val typeFlags     = parseInt(el.getAttributeValue(XDF_TYPE_FLAG))
        val rawAddress    = parseInt(el.getAttributeValue(XDF_ADDRESS_TAG))
        val rawSizeBits   = el.getAttributeValue(XDF_SIZE_BITS_TAG)?.toIntOrNull()
        val sizeBits      = if (rawSizeBits != null && rawSizeBits >= 8) rawSizeBits else header.defaultSizeBits
        val rowCount      = maxOf(0, el.getAttributeValue(XDF_ROW_COUNT_TAG)?.toIntOrNull() ?: 0)
        val columnCount   = maxOf(0, el.getAttributeValue(XDF_COLUMN_COUNT_TAG)?.toIntOrNull() ?: 0)
        val majorStride   = el.getAttributeValue(XDF_MAJOR_STRIDE_TAG)?.trim()?.toIntOrNull() ?: 0
        val minorStride   = maxOf(0, el.getAttributeValue(XDF_MINOR_STRIDE_TAG)?.trim()?.toIntOrNull() ?: 0)

        // Decode mmedtypeflags bitfield (TunerPro XDF spec)
        // bit 0 (0x01) = signed, bit 1 (0x02) = lsb-first, bit 2 (0x04) = column-major,
        // bit 16 (0x10000) = IEEE-754 float (also accept legacy 0x08 only if bit 16 absent? No, standard is 0x10000)
        val hasTypeFlags  = el.getAttribute(XDF_TYPE_FLAG) != null
        val lsbFirst      = if (hasTypeFlags) (typeFlags and 0x02) != 0 else null
        val isFloat       = if (hasTypeFlags) (typeFlags and 0x10000) != 0 else null
        val isColumnMajor = if (hasTypeFlags) (typeFlags and 0x04) != 0 else null

        return EmbedData(
            type            = typeFlags,
            hasTypeFlags    = hasTypeFlags,
            rawAddress      = rawAddress,
            sizeBits        = sizeBits,
            rowCount        = rowCount,
            columnCount     = columnCount,
            majorStrideBits = majorStride,
            minorStrideBits = minorStride,
            lsbFirst        = lsbFirst,
            isFloat         = isFloat,
            isColumnMajor   = isColumnMajor
        )
    }

    // ─────────────────────────────────────────────────────────────────────
    // XDFAXIS parsing
    // ─────────────────────────────────────────────────────────────────────

    private data class AxisAccumulator(
        var type: Int = 0,
        var hasTypeFlags: Boolean = false,
        var rawAddress: Int = 0,
        var sizeBits: Int = 0,
        var rowCount: Int = 0,
        var columnCount: Int = 0,
        var majorStrideBits: Int = 0,
        var minorStrideBits: Int = 0,
        var lsbFirstOverride: Boolean? = null,
        var isFloatOverride: Boolean? = null,
        var isColumnMajorOverride: Boolean? = null,
        var indexCount: Int = 0,
        var units: String = "-",
        var equation: String = "X",
        var varId: String = "X",
        var decimalPl: Int = 2,
        var min: Double = Double.NaN,
        var max: Double = Double.NaN,
        val axisValues: MutableList<Pair<Int, Float>> = mutableListOf(),
        /** embedinfo type="3" linkobjid — axis data comes from another table's z-axis */
        var linkedObjectId: String? = null
    )

    private fun parseAxisElement(axisEl: Element, header: XdfHeader): Pair<String, AxisAccumulator> {
        val axisId = axisEl.getAttributeValue(XDF_ID_TAG) ?: "z"
        val acc = AxisAccumulator()

        for (child in axisEl.children) {
            when (child.name) {
                XDF_INDEX_COUNT_TAG -> acc.indexCount  = child.textTrim.toIntOrNull() ?: 0
                XDF_UNITS_TAG       -> acc.units       = child.textTrim.ifEmpty { "-" }
                XDF_DECIMAL_PL_TAG  -> acc.decimalPl   = child.textTrim.toIntOrNull() ?: 2
                XDF_MIN_TAG         -> acc.min         = parseDouble(child.textTrim)
                XDF_MAX_TAG         -> acc.max         = parseDouble(child.textTrim)
                XDF_EMBEDDED_TAG    -> {
                    val ed = parseEmbedData(child, header)
                    acc.type                = ed.type
                    acc.hasTypeFlags        = ed.hasTypeFlags
                    acc.rawAddress          = ed.rawAddress
                    acc.sizeBits            = ed.sizeBits
                    acc.rowCount            = ed.rowCount
                    acc.columnCount         = ed.columnCount
                    acc.majorStrideBits     = ed.majorStrideBits
                    acc.minorStrideBits     = ed.minorStrideBits
                    acc.lsbFirstOverride    = ed.lsbFirst
                    acc.isFloatOverride     = ed.isFloat
                    acc.isColumnMajorOverride = ed.isColumnMajor
                }
                XDF_MATH_TAG -> {
                    acc.equation = child.getAttributeValue(XDF_EQUATION_TAG) ?: "X"
                    for (varEl in child.children) {
                        if (varEl.name == XDF_VAR_TAG) {
                            acc.varId = varEl.getAttributeValue(XDF_ID_TAG) ?: "X"
                        }
                    }
                }
                XDF_LABEL_TAG -> {
                    val index = parseInt(child.getAttributeValue(XDF_INDEX_TAG))
                    val rawVal = child.getAttributeValue(XDF_VALUE_TAG)?.trim()?.replace(',', '.')
                    val value = rawVal?.toFloatOrNull() ?: 0f
                    acc.axisValues.add(index to value)
                }
                XDF_EMBED_INFO_TAG -> {
                    val linkType = child.getAttributeValue("type")?.toIntOrNull() ?: 0
                    if (linkType == 3) {
                        acc.linkedObjectId = child.getAttributeValue("linkobjid")
                    }
                }
            }
        }

        return axisId to acc
    }

    private fun accToAxisDef(
        id: String,
        acc: AxisAccumulator,
        header: XdfHeader,
        tableCategories: List<Int>
    ): AxisDefinition {
        val resolvedAddress = header.resolveAddress(acc.rawAddress)
        val effectiveType      = if (acc.hasTypeFlags) acc.type else if (header.defaultSigned) (acc.type or 0x01) else acc.type
        val effectiveLsbFirst  = acc.lsbFirstOverride  ?: header.defaultLsbFirst
        val effectiveIsFloat   = acc.isFloatOverride   ?: header.defaultFloat
        val effectiveColMajor  = acc.isColumnMajorOverride ?: false

        return AxisDefinition(
            id              = id,
            type            = effectiveType,
            address         = resolvedAddress,
            indexCount      = acc.indexCount,
            sizeBits        = if (acc.sizeBits == 0) header.defaultSizeBits else acc.sizeBits,
            rowCount        = acc.rowCount,
            columnCount     = acc.columnCount,
            unit            = acc.units,
            equation        = acc.equation.ifBlank { "X" },
            varId           = acc.varId.ifBlank { "X" },
            axisValues      = acc.axisValues.sortedBy { it.first },
            majorStrideBits = acc.majorStrideBits,
            minorStrideBits = acc.minorStrideBits,
            lsbFirst        = effectiveLsbFirst,
            isFloat         = effectiveIsFloat,
            isColumnMajor   = effectiveColMajor,
            decimalPl       = acc.decimalPl,
            min             = acc.min,
            max             = acc.max,
            categories      = tableCategories
        )
    }

    // ─────────────────────────────────────────────────────────────────────
    // XDFTABLE
    // ─────────────────────────────────────────────────────────────────────

    /** Intermediate result from parsing a single XDFTABLE element. */
    private data class ParsedTable(
        val definition: TableDefinition,
        val uniqueId: String,
        /** axisId ("x" or "y") → linkobjid for type-3 linked axes */
        val axisLinks: Map<String, String>
    )

    private val FACTOR = Regex("""\s*(\d*\.\d+)\s*\*\s*X\s*""")

    private fun withExactFactor(map: String, z: AxisDefinition): AxisDefinition {
        val written = FACTOR.matchEntire(z.equation)?.groupValues?.get(1)?.toDouble() ?: return z
        val exact = WinOlsScale.exact(map, written)
        return if (exact == written) z else z.copy(equation = "${exact.toBigDecimal().toPlainString()} * X")
    }

    private fun parseTable(el: Element, header: XdfHeader): ParsedTable? {
        val uniqueId         = el.getAttributeValue("uniqueid") ?: "0x0"
        var tableName        = ""
        var tableDescription = ""
        val tableCategories  = mutableListOf<Int>()
        val axisAccumulators = mutableMapOf<String, AxisAccumulator>()

        for (child in el.children) {
            when (child.name) {
                XDF_TABLE_TITLE_TAG     -> tableName        = child.textTrim
                XDF_TABLE_DESCRIPTION_TAG -> tableDescription = child.textTrim
                XDF_CATEGORY_MEM_TAG    -> tableCategories.add(parseInt(child.getAttributeValue("category")))
                XDF_AXIS_TAG            -> {
                    val (id, acc) = parseAxisElement(child, header)
                    axisAccumulators[id] = acc
                }
            }
        }

        val zAcc = axisAccumulators["z"] ?: return null   // z is mandatory
        val xAcc = axisAccumulators["x"]
        val yAcc = axisAccumulators["y"]

        // TunerPro exports standalone 1D axis-view XDFTABLEs (e.g. 404E / 404H 'x axis' views) with
        // y.indexcount=1, x.indexcount=N alongside z.mmedrowcount=N, mmedcolcount=N. Clamp the 1-point
        // dimension on z so BinParser/BinWriter treat the view as 1xN (or Nx1), never NxN bleeding into
        // adjacent 2D calibration tables.
        if (xAcc != null && yAcc != null) {
            if (yAcc.indexCount == 1 && xAcc.indexCount > 1 &&
                zAcc.rowCount == xAcc.indexCount && zAcc.columnCount == xAcc.indexCount
            ) {
                zAcc.rowCount = 1
            } else if (xAcc.indexCount == 1 && yAcc.indexCount > 1 &&
                zAcc.columnCount == yAcc.indexCount && zAcc.rowCount == yAcc.indexCount
            ) {
                zAcc.columnCount = 1
            }
        }

        val cats = tableCategories.toList()
        val xAxisDef = xAcc?.let { accToAxisDef("x", it, header, cats) }
        val yAxisDef = yAcc?.let { accToAxisDef("y", it, header, cats) }
        val zAxisDef = accToAxisDef("z", zAcc, header, cats).let { z -> if (WinOlsScale.isKfurl(tableName)) withExactFactor(tableName, z) else z }

        // Collect type-3 axis links
        val links = mutableMapOf<String, String>()
        xAcc?.linkedObjectId?.let { links["x"] = it }
        yAcc?.linkedObjectId?.let { links["y"] = it }

        val def = TableDefinition(tableName, tableDescription, xAxisDef, yAxisDef, zAxisDef)
        return ParsedTable(def, uniqueId, links)
    }

    // ─────────────────────────────────────────────────────────────────────
    // XDFCONSTANT
    // ─────────────────────────────────────────────────────────────────────

    private fun parseConstant(el: Element, header: XdfHeader): TableDefinition? {
        var tableName        = ""
        var tableDescription = ""
        val tableCategories  = mutableListOf<Int>()
        var acc              = AxisAccumulator()

        for (child in el.children) {
            when (child.name) {
                XDF_TABLE_TITLE_TAG       -> tableName        = child.textTrim
                XDF_TABLE_DESCRIPTION_TAG -> tableDescription = child.textTrim
                XDF_UNITS_TAG             -> acc.units        = child.textTrim.ifEmpty { "-" }
                XDF_DECIMAL_PL_TAG        -> acc.decimalPl    = child.textTrim.toIntOrNull() ?: 2
                XDF_CATEGORY_MEM_TAG      -> tableCategories.add(parseInt(child.getAttributeValue("category")))
                XDF_EMBEDDED_TAG          -> {
                    val ed = parseEmbedData(child, header)
                    acc.type             = ed.type
                    acc.hasTypeFlags     = ed.hasTypeFlags
                    acc.rawAddress       = ed.rawAddress
                    acc.sizeBits         = ed.sizeBits
                    acc.majorStrideBits  = ed.majorStrideBits
                    acc.minorStrideBits  = ed.minorStrideBits
                    acc.lsbFirstOverride = ed.lsbFirst
                    acc.isFloatOverride  = ed.isFloat
                    acc.isColumnMajorOverride = ed.isColumnMajor
                }
                XDF_MATH_TAG -> {
                    acc.equation = child.getAttributeValue(XDF_EQUATION_TAG) ?: "X"
                    for (varEl in child.children) {
                        if (varEl.name == XDF_VAR_TAG) acc.varId = varEl.getAttributeValue(XDF_ID_TAG) ?: "X"
                    }
                }
            }
        }

        val cats = tableCategories.toList()
        val zAxisDef = accToAxisDef("z", acc, header, cats)
        return TableDefinition(tableName, tableDescription, null, null, zAxisDef)
    }
}
