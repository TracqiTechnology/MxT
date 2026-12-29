package ui.screens.pressuresensors

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.med17.highestSensorReadingMbar
import data.parser.csv.WithheldCsvMap
import domain.model.med17.PressureSensorConstant
import domain.model.med17.PressureSensorConstant.Factor
import domain.model.med17.PressureSensorConstant.LowerVoltage
import domain.model.med17.PressureSensorConstant.Offset
import domain.model.med17.PressureSensorConstant.SensorType
import domain.model.med17.PressureSensorConstant.UpperVoltage
import domain.model.med17.PressureSensorKey
import domain.model.med17.PressureSensorPosition.BeforeThrottle
import domain.model.med17.PressureSensorPosition.Manifold
import domain.model.med17.pressureSensorStorageRefusal
import domain.model.med17.resolvePressureSensors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PressureSensorsModelTest {
    @Test
    fun analogSensorsReadTheirOwnElectricalAndStoredLimit() {
        val definition = resolvePressureSensors(analogTables())
        assertNull(definition.issue)
        assertEquals(8, definition.definitions.size)
        assertTrue(definition.definitions.none { it.tableName in LIMITS })
        // Before the throttle: 750 * 4.5 - 40 = 3335, limit 3150. Manifold: 900 * 4.0 - 600 = 3000, limit 2875.
        val thr = assertNotNull(definition.reading(BeforeThrottle))
        val manifold = assertNotNull(definition.reading(Manifold))
        assertEquals(listOf(3335.0, 3150.0), listOf(thr.top, thr.highest))
        assertEquals(listOf(3000.0, 2875.0), listOf(manifold.top, manifold.highest))
        assertTrue(thr.limitBelowTop && manifold.limitBelowTop)
        assertEquals(2875.0, highestSensorReadingMbar(analogTables()))
    }

    @Test
    fun withoutLimitsTheConstantsAloneSayTheTopAndNothingIsMissing() {
        val tables = analogTables().filterNot { it.first.tableName in LIMITS }
        val definition = resolvePressureSensors(tables)
        assertTrue(definition.missing.isEmpty())
        assertEquals(3000.0, highestSensorReadingMbar(tables))
        assertFalse(assertNotNull(definition.reading(Manifold)).limitBelowTop)
    }

    @Test
    fun stockDigitalSensorsAnswerTheirConstantsTop() {
        // 0.8056640625 * 3896 - 140.625, below the stored 3125.
        assertEquals(2998.2421875, highestSensorReadingMbar(sentTables()))
    }

    @Test
    fun aWriteTakesOnlyTheChangedConstantsAndNeverALimit() {
        val definition = resolvePressureSensors(analogTables())
        assertEquals(emptyList(), definition.writes(emptyMap()))
        // The file's own offset typed back changes nothing.
        assertEquals(emptyList(), definition.writes(mapOf(PressureSensorKey(Manifold, Offset) to -600.0)))
        val typed = mapOf(
            PressureSensorKey(Manifold, Factor) to 1250.0,
            PressureSensorKey(Manifold, Offset) to -625.0,
            PressureSensorKey(Manifold, UpperVoltage) to 4.8,
            PressureSensorKey(BeforeThrottle, LowerVoltage) to 0.5,
        )
        assertEquals(
            mapOf("PIntkVUs_facCnvnSlopAdc_C" to 1250.0, "PIntkVUs_pADCVltgTrfPresOfs_C" to -625.0,
                "PIntkVUs_uThresMax_C" to 4.8, "PThrVlvUs_uThresMin_C" to 0.5),
            definition.writes(typed).written(),
        )
        // 1250 * 4.8 - 625 = 5375, far above the stored 2875.
        val manifold = assertNotNull(definition.reading(Manifold, typed))
        assertEquals(listOf(5375.0, 2875.0), listOf(manifold.top, manifold.highest))
    }

    @Test
    fun digitalSensorsWriteEightWithTheManifoldPairAlike() {
        val definition = resolvePressureSensors(sentTables())
        assertEquals(8, definition.definitions.size)
        assertEquals(2, definition.fields(Manifold).single { it.key.constant == Factor }.symbols.size)
        assertEquals(1, definition.fields(BeforeThrottle).single { it.key.constant == Factor }.symbols.size)
        // 863 and -1322 counts of the definition's own scaling.
        val factor = 1.053466796875
        val offset = -103.28125
        val typed = listOf(Manifold, BeforeThrottle).flatMap {
            listOf(PressureSensorKey(it, Factor) to factor, PressureSensorKey(it, Offset) to offset,
                PressureSensorKey(it, SensorType) to 7.0)
        }.toMap()
        val written = definition.writes(typed).written()
        assertEquals(8, written.size)
        for (name in listOf("PThrVlvUs_facCnvnSlopSentB1_C", "PIntkVUs_facCnvnSlopSentB1_C", "PIntkVUs_facPSentSnsrCnvn_C")) {
            assertEquals(factor, written[name])
        }
        for (name in listOf("PThrVlvUs_pCnvnOffsSentB1_C", "PIntkVUs_pCnvnOffsSentB1_C", "PIntkVUs_ofsPSentSnsrCnvn_C")) {
            assertEquals(offset, written[name])
        }
        assertEquals(7.0, written["PIntkVUs_numSentSnsrIdn_C"])
        assertEquals(7.0, written["PThrVlvUs_numSentSnsrIdn_C"])
        assertTrue(written.keys.none { it in LIMITS })
    }

    @Test
    fun aPairThatDiffersIsSaidAndOneValueSetsBoth() {
        val tables = sentTables().map { (definition, map) ->
            definition to if (definition.tableName == "PIntkVUs_facPSentSnsrCnvn_C") scalar(1.25) else map
        }
        val definition = resolvePressureSensors(tables)
        val field = definition.fields(Manifold).single { it.key.constant == Factor }
        assertTrue(field.differs)
        assertEquals(0.8056640625, field.value)
        // The first one's own value: only the second changes.
        assertEquals(mapOf("PIntkVUs_facPSentSnsrCnvn_C" to 0.8056640625),
            definition.writes(mapOf(field.key to 0.8056640625)).written())
    }

    @Test
    fun aDefinitionWithoutTheSecondPairStillWritesTheFirstAndCountsWhatIsMissing() {
        val tables = sentTables().filterNot { "PSentSnsrCnvn" in it.first.tableName }
        val definition = resolvePressureSensors(tables)
        assertNull(definition.issue)
        assertEquals(2, definition.missingAt(Manifold).size)
        assertEquals(6, definition.definitions.size)
        assertEquals(mapOf("PIntkVUs_facCnvnSlopSentB1_C" to 1.25),
            definition.writes(mapOf(PressureSensorKey(Manifold, Factor) to 1.25)).written())
    }

    @Test
    fun aMissingLowerLimitOrSensorTypeLeavesItsRowOutAndKeepsTheRest() {
        val analog = resolvePressureSensors(analogTables().filterNot { it.first.tableName == "PIntkVUs_uThresMin_C" })
        assertNull(analog.issue)
        assertEquals(listOf("PIntkVUs_uThresMin_C is not in this definition"), analog.missingAt(Manifold))
        assertTrue(analog.fields(Manifold).none { it.key.constant == LowerVoltage })
        assertEquals(7, analog.definitions.size)

        val sent = resolvePressureSensors(sentTables().filterNot { it.first.tableName == "PThrVlvUs_numSentSnsrIdn_C" })
        assertNull(sent.issue)
        assertTrue(sent.fields(BeforeThrottle).none { it.key.constant == SensorType })
        assertEquals(7, sent.definitions.size)
    }

    @Test
    fun everyMissingOrAmbiguousConstantIsNamedAndOnlyNoneAtAllClosesThePage() {
        val tables = analogTables()
        for ((definition, _) in tables.filterNot { it.first.tableName in LIMITS }) {
            val partial = resolvePressureSensors(tables.filterNot { it.first == definition })
            assertNull(partial.issue)
            assertEquals(setOf(definition.tableName), partial.missing.keys)

            val duplicate = definition.copy(zAxis = definition.zAxis.copy(address = 200))
            val ambiguous = resolvePressureSensors(tables + (duplicate to scalar(1.0)))
            assertEquals("${definition.tableName} is ambiguous", ambiguous.missing[definition.tableName])
        }
        val withheld = resolvePressureSensors(
            tables.filterNot { it.first.tableName == "PIntkVUs_uThresMin_C" },
            withheld = listOf(WithheldCsvMap("PIntkVUs_uThresMin_C", "no scaling")),
        )
        assertEquals("PIntkVUs_uThresMin_C: no scaling", withheld.missing["PIntkVUs_uThresMin_C"])
        assertNotNull(resolvePressureSensors(tables.filter { it.first.tableName in LIMITS }).issue)
        val mixed = tables + (table("PThrVlvUs_facCnvnSlopSentB1_C", 300, "-") to scalar(1.0))
        assertNotNull(resolvePressureSensors(mixed).issue)
        assertNull(highestSensorReadingMbar(mixed))
    }

    @Test
    fun whatCannotBeStoredIsRefusedAndNeverClamped() {
        val analog = resolvePressureSensors(analogTables())
        fun refused(constant: PressureSensorConstant, value: Double, reason: String) {
            val typed = mapOf(PressureSensorKey(Manifold, constant) to value)
            assertEquals(reason, analog.refusal(typed))
            assertNull(analog.writes(typed))
        }
        refused(Factor, 0.0, "Manifold factor above 0")
        refused(Factor, 0.001, "Manifold factor cannot be stored")
        refused(Factor, 1e9, "Manifold factor cannot be stored")
        refused(Offset, -1e9, "Manifold offset cannot be stored")
        refused(UpperVoltage, 0.2, "Manifold upper limit above lower")
        refused(LowerVoltage, 4.5, "Manifold upper limit above lower")

        val sent = resolvePressureSensors(sentTables())
        val key = PressureSensorKey(BeforeThrottle, SensorType)
        for (value in listOf(7.5, -1.0, 5000.0)) {
            assertEquals("Before the throttle sensor type is a whole number from 0 to 4095", sent.refusal(mapOf(key to value)))
        }
        val invalid = analogTables().mapIndexed { index, (definition, map) ->
            definition to if (index == 0) scalar(Double.NaN) else map
        }
        assertNull(highestSensorReadingMbar(invalid))
    }

    @Test
    fun voltageLimitsAreComparedAsTheFileWouldHoldThem() {
        val analog = resolvePressureSensors(analogTables())
        fun limits(lower: Double, upper: Double) = mapOf(
            PressureSensorKey(Manifold, LowerVoltage) to lower,
            PressureSensorKey(Manifold, UpperVoltage) to upper,
        )
        // At 0.001 V a count both of these are count 1000.
        assertEquals("Manifold upper limit above lower", analog.refusal(limits(1.0001, 1.0004)))
        assertNull(analog.writes(limits(1.0001, 1.0004)))
        // A count apart: 1000 and 1001.
        assertNull(analog.refusal(limits(1.0, 1.001)))
        assertEquals(mapOf("PIntkVUs_uThresMax_C" to 1001L, "PIntkVUs_uThresMin_C" to 1000L),
            analog.writes(limits(1.0, 1.001)).written().mapValues { Math.round(it.value * 1000) })
        // Against the file's own other limit too: its lower one is 0.25 V, count 250.
        assertEquals("Manifold upper limit above lower",
            analog.refusal(mapOf(PressureSensorKey(Manifold, UpperVoltage) to 0.2504)))
    }

    @Test
    fun scalarGuardRejectsSharedAxisAndOneByteOverlapButPermitsAdjacentStorage() {
        val sensor = analogTables().first().first
        val storage = sensor.zAxis.address
        val adjacent = table("adjacent", storage + 2, "-")
        val overlap = table("overlap", storage + 1, "-")
        val sharedAxis = adjacent.copy(xAxis = sensor.zAxis.copy(id = "x"))
        assertNull(pressureSensorStorageRefusal(listOf(sensor), listOf(sensor, adjacent)))
        assertTrue(pressureSensorStorageRefusal(listOf(sensor), listOf(sensor, overlap)).orEmpty().contains("overlap"))
        assertTrue(pressureSensorStorageRefusal(listOf(sensor), listOf(sensor, sharedAxis)).orEmpty().contains("x storage"))
    }

    companion object {
        private val LIMITS = setOf("PVDMX", "PSRMX")

        private fun List<Pair<TableDefinition, Map3d>>?.written(): Map<String, Double> =
            assertNotNull(this).associate { it.first.tableName to it.second.zAxis.single().single() }

        fun analogTables(): List<Pair<TableDefinition, Map3d>> {
            val values = listOf(
                Triple("PThrVlvUs_facCnvnSlopAdc_C", "hPa/V", 750.0),
                Triple("PThrVlvUs_pADCVltgTrfPresOfs_C", "hPa", -40.0),
                Triple("PVDMX", "hPa", 3150.0),
                Triple("PIntkVUs_facCnvnSlopAdc_C", "hPa/V", 900.0),
                Triple("PIntkVUs_pADCVltgTrfPresOfs_C", "hPa", -600.0),
                Triple("PSRMX", "hPa", 2875.0),
                Triple("PThrVlvUs_uThresMax_C", "V", 4.5),
                Triple("PIntkVUs_uThresMax_C", "V", 4.0),
                Triple("PThrVlvUs_uThresMin_C", "V", 0.2),
                Triple("PIntkVUs_uThresMin_C", "V", 0.25),
            )
            return values.mapIndexed { index, (symbol, unit, value) ->
                val base = table(symbol, 16 + index * 4, unit)
                val axis = base.zAxis.copy(
                    type = if ("Ofs" in symbol) 1 else 0,
                    equation = when (unit) {
                        "hPa/V" -> "0.025 * X"
                        "hPa" -> "0.078125 * X"
                        else -> "0.001 * X"
                    },
                )
                base.copy(zAxis = axis) to scalar(value)
            }
        }

        fun sentTables(): List<Pair<TableDefinition, Map3d>> {
            val factor = 0.8056640625
            val offset = -140.625
            val signals = listOf(
                Triple("PThrVlvUs_facCnvnSlopSentB1_C", "hPa/count", factor),
                Triple("PThrVlvUs_pCnvnOffsSentB1_C", "hPa", offset),
                Triple("PThrVlvUs_numSentSnsrIdn_C", "-", 5.0),
                Triple("PVDMX", "hPa", 3125.0),
                Triple("PIntkVUs_facCnvnSlopSentB1_C", "hPa/count", factor),
                Triple("PIntkVUs_pCnvnOffsSentB1_C", "hPa", offset),
                Triple("PIntkVUs_facPSentSnsrCnvn_C", "hPa/count", factor),
                Triple("PIntkVUs_ofsPSentSnsrCnvn_C", "hPa", offset),
                Triple("PIntkVUs_numSentSnsrIdn_C", "-", 5.0),
                Triple("PSRMX", "hPa", 3125.0),
            )
            return signals.mapIndexed { index, (symbol, unit, value) ->
                val base = table(symbol, 16 + index * 4, unit)
                val axis = base.zAxis.copy(
                    type = if ("Offs" in symbol || "_ofs" in symbol) 1 else 0,
                    equation = when (unit) {
                        "hPa/count" -> "0.001220703125 * X"
                        "hPa" -> "0.078125 * X"
                        else -> "X"
                    },
                )
                base.copy(zAxis = axis) to scalar(value)
            }
        }

        private fun table(name: String, address: Int, unit: String) = TableDefinition(
            name, "", null, null, AxisDefinition("z", 0, address, 1, 16, 1, 1, unit, "X", "X", emptyList()),
        )

        private fun scalar(value: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))
    }
}
