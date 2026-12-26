package data.logs

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class FuelChangeBoundaryTest {

    @TempDir
    lateinit var tempDir: File

    private fun scalarDef(name: String, address: Int, sizeBits: Int = 16): TableDefinition = TableDefinition(
        tableName = name,
        tableDescription = name,
        xAxis = null,
        yAxis = null,
        zAxis = AxisDefinition(
            id = "z",
            type = 0,
            address = address,
            indexCount = 1,
            sizeBits = sizeBits,
            rowCount = 1,
            columnCount = 1,
            unit = "ms/%",
            equation = "X",
            varId = "X",
            axisValues = emptyList(),
        ),
    )

    private fun map2dDef(name: String, zAddress: Int, rows: Int, cols: Int, xAddress: Int = 0, yAddress: Int = 0): TableDefinition = TableDefinition(
        tableName = name,
        tableDescription = name,
        xAxis = if (xAddress > 0) AxisDefinition("x", 0, xAddress, cols, 16, 1, cols, "rpm", "X", "X", emptyList()) else null,
        yAxis = if (yAddress > 0) AxisDefinition("y", 0, yAddress, rows, 16, rows, 1, "%", "X", "X", emptyList()) else null,
        zAxis = AxisDefinition("z", 0, zAddress, rows * cols, 8, rows, cols, "-", "X", "X", emptyList()),
    )

    private fun writeBin(name: String, size: Int = 4096, mutate: (ByteArray) -> Unit = {}): File {
        val bytes = ByteArray(size) { (it and 0xFF).toByte() }
        mutate(bytes)
        return File(tempDir, name).apply { writeBytes(bytes) }
    }

    @Test
    fun `pools contiguous revisions across non-fuel edits and stops at the last fuel change`() {
        val rkwDef = map2dDef("rk_w", zAddress = 0x200, rows = 4, cols = 4)
        val krkteDef = scalarDef("KRKTE", address = 0x100)
        val assignments = mapOf(
            CalibrationMapSlot.RKW.storageKey to MapAssignment("rk_w", "rk_w", "-"),
            CalibrationMapSlot.KRKTE.storageKey to MapAssignment("KRKTE", "KRKTE", "ms/%"),
        )
        val fuelDefs = FuelChangeBoundary.selectFuelDefinitions(
            family = EcuPlatform.ME7,
            tables = emptyList(),
            assignments = assignments,
            allDefinitions = listOf(rkwDef, krkteDef, scalarDef("KFLDRL", address = 0x500)),
        )
        assertEquals(setOf("rk_w", "KRKTE"), fuelDefs.map { it.tableName }.toSet())

        val r0 = writeBin("R0.bin") // stock fuel
        val r1 = writeBin("R1.bin") { it[0x204] = (it[0x204] + 3).toByte() } // trimmed rk_w
        val r2 = writeBin("R2.bin") {
            it[0x204] = (it[0x204] + 3).toByte() // same fuel as R1
            it[0x500] = (it[0x500] + 10).toByte() // boost duty edit only
        }
        val r3 = writeBin("R3.bin") {
            it[0x204] = (it[0x204] + 3).toByte() // same fuel as R1
            it[0x500] = (it[0x500] + 10).toByte()
            it[0x700] = (it[0x700] + 5).toByte() // timing edit only
        }

        val fps = mapOf(
            0 to FuelChangeBoundary.fingerprintBin(r0, fuelDefs)!!,
            1 to FuelChangeBoundary.fingerprintBin(r1, fuelDefs)!!,
            2 to FuelChangeBoundary.fingerprintBin(r2, fuelDefs)!!,
            3 to FuelChangeBoundary.fingerprintBin(r3, fuelDefs)!!,
        )
        assertNotEquals(fps[0], fps[1])
        assertEquals(fps[1], fps[2])
        assertEquals(fps[2], fps[3])

        val agreeingFromR3 = FuelChangeBoundary.agreeingFuelRevisions(listOf(0, 1, 2, 3), refRevision = 3, fingerprints = fps)
        assertEquals(setOf(1, 2, 3), agreeingFromR3)

        // When onTheCar is R2 (older than R3, which only changed timing), R1, R2, R3 all agree.
        val agreeingFromR2 = FuelChangeBoundary.agreeingFuelRevisions(listOf(0, 1, 2, 3), refRevision = 2, fingerprints = fps)
        assertEquals(setOf(1, 2, 3), agreeingFromR2)
    }

    @Test
    fun `reverted fuel bytes do not re-include revisions before an intervening fuel change`() {
        val krkteDef = scalarDef("KRKTE", address = 0x100)
        val r0 = writeBin("rev0.bin")
        val r1 = writeBin("rev1.bin") { it[0x100] = (it[0x100] + 1).toByte() } // fuel changed
        val r2 = writeBin("rev2.bin") // reverted to same bytes as R0

        val fps = mapOf(
            0 to FuelChangeBoundary.fingerprintBin(r0, listOf(krkteDef))!!,
            1 to FuelChangeBoundary.fingerprintBin(r1, listOf(krkteDef))!!,
            2 to FuelChangeBoundary.fingerprintBin(r2, listOf(krkteDef))!!,
        )
        assertEquals(fps[0], fps[2])
        assertNotEquals(fps[0], fps[1])

        // Starting from R2, walk stops at R1 — R0 must stay excluded.
        val agreeing = FuelChangeBoundary.agreeingFuelRevisions(listOf(0, 1, 2), refRevision = 2, fingerprints = fps)
        assertEquals(setOf(2), agreeing)
    }

    @Test
    fun `returns null when no fueling definitions or reference BIN fingerprint are available`() {
        val r0 = writeBin("empty_defs.bin")
        assertNull(FuelChangeBoundary.fingerprintBin(r0, emptyList()))
        assertNull(FuelChangeBoundary.agreeingFuelRevisions(listOf(0, 1), refRevision = 1, fingerprints = mapOf(0 to "abc")))
        assertNotNull(FuelChangeBoundary.fingerprintBin(r0, listOf(scalarDef("KRKTE", address = 0x100))))
    }
}
