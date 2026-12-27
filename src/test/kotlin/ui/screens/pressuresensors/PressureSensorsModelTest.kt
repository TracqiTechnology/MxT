package ui.screens.pressuresensors

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.med17.highestSensorReadingMbar
import domain.model.med17.pressureSensorPresets
import domain.model.med17.pressureSensorRanges
import domain.model.med17.pressureSensorStorageRefusal
import domain.model.med17.resolvePressureSensors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PressureSensorsModelTest {
    @Test
    fun customAnalogUsesEachSensorsOwnElectricalAndPhysicalLimit() {
        val tables = analogTables()
        val definition = resolvePressureSensors(tables)
        assertEquals(listOf(3, 4, 5), pressureSensorRanges(tables))
        assertNull(definition.matchedPreset(pressureSensorPresets(definition)))
        assertEquals(listOf(3150.0, 2875.0), definition.readings().map { it?.highest })
        assertEquals(2875.0, highestSensorReadingMbar(tables))
    }

    @Test
    fun analogFiveBarWritesSixValuesAndMatchesAtStoredPrecision() {
        val tables = analogTables()
        val definition = resolvePressureSensors(tables)
        val five = pressureSensorPresets(definition).single { it.bar == 5 }
        val writes = assertNotNull(definition.writes(five))
        val expected = listOf(1250.0, -625.0, 5100.0, 1250.0, -625.0, 5100.0)
        assertEquals(expected, writes.map { it.second.zAxis.single().single() })
        val reread = resolvePressureSensors(tables.map { before -> writes.singleOrNull { it.first == before.first } ?: before })
        assertEquals(5, reread.matchedPreset(pressureSensorPresets(reread))?.bar)
        val changed = writes.mapIndexed { index, (def, map) ->
            if (index == 2) def to scalar(5099.921875) else def to map
        }
        val oneCountAway = resolvePressureSensors(changed)
        assertNull(oneCountAway.matchedPreset(pressureSensorPresets(oneCountAway)))
    }

    @Test
    fun sentSheetsWriteBothManifoldLinesAndUseFactoryValuesOnlyFromTheOriginal() {
        val original = sentTables()
        val factory = resolvePressureSensors(original)
        assertEquals(listOf(4), pressureSensorRanges(original))
        assertEquals(listOf(3, 4), pressureSensorRanges(original, original))
        val presets = pressureSensorPresets(factory, factory)
        assertEquals(3, factory.matchedPreset(presets)?.bar)
        val four = presets.single { it.bar == 4 }
        val writes = assertNotNull(factory.writes(four))
        val factor = 1.053466796875
        val offset = -103.28125
        val values = writes.associate { it.first.tableName to it.second.zAxis.single().single() }
        assertEquals(10, values.size)
        for (prefix in listOf("PThrVlvUs", "PIntkVUs")) {
            assertEquals(factor, values["${prefix}_facCnvnSlopSentB1_C"])
            assertEquals(offset, values["${prefix}_pCnvnOffsSentB1_C"])
            assertEquals(7.0, values["${prefix}_numSentSnsrIdn_C"])
        }
        assertEquals(factor, values["PIntkVUs_facPSentSnsrCnvn_C"])
        assertEquals(offset, values["PIntkVUs_ofsPSentSnsrCnvn_C"])
        assertEquals(4100.0, values["PVDMX"])
        assertEquals(4100.0, values["PSRMX"])
        assertEquals(4000.0, highestSensorReadingMbar(writes))
        assertTrue(3896.0 * factor + offset < 4100.0)
        assertTrue(4087.0 * factor + offset > 4100.0)

        val withWrongIdentity = writes.map { (definition, map) ->
            definition to if (definition.tableName == "PIntkVUs_numSentSnsrIdn_C") scalar(6.0) else map
        }
        val current = resolvePressureSensors(withWrongIdentity)
        assertNull(current.matchedPreset(pressureSensorPresets(current, factory)))
        assertEquals(listOf(4), pressureSensorRanges(writes, writes))
    }

    @Test
    fun everyMissingRoleAndEveryAmbiguityRefusesTheWholeBatch() {
        val tables = analogTables()
        for (index in 0..5) {
            val missing = tables.filterIndexed { n, _ -> n != index }
            val partial = resolvePressureSensors(missing)
            assertTrue(partial.issue.orEmpty().contains(tables[index].first.tableName))
            assertTrue(pressureSensorPresets(partial).isEmpty())
            assertNull(highestSensorReadingMbar(missing))

            val existing = tables[index].first
            val duplicate = existing.copy(zAxis = existing.zAxis.copy(address = 200))
            assertTrue(resolvePressureSensors(tables + (duplicate to scalar(1.0))).issue.orEmpty().contains("ambiguous"))
        }
        val mixed = tables + (table("PThrVlvUs_facCnvnSlopSentB1_C", 300, "-") to scalar(1.0))
        assertTrue(pressureSensorRanges(mixed).isEmpty())
        assertNull(highestSensorReadingMbar(mixed))
    }

    @Test
    fun excludesPresetsThatCannotBeEncodedAndRejectsInvalidInput() {
        val tables = analogTables()
        val limited = tables.map { (def, map) ->
            if (def.tableName == "PVDMX") def.copy(zAxis = def.zAxis.copy(sizeBits = 8)) to map else def to map
        }
        assertTrue(pressureSensorRanges(limited).isEmpty())
        val invalid = tables.mapIndexed { index, (definition, map) ->
            definition to if (index == 0) scalar(Double.NaN) else map
        }
        assertNull(highestSensorReadingMbar(invalid))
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

        private fun sentTables(): List<Pair<TableDefinition, Map3d>> {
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
