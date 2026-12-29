package domain.model.med17.switches

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.CarSettingsRepository
import kotlinx.serialization.Serializable
import kotlin.math.abs

/** Fuel bank for MED17 DS1 dual-fuel injector constants (`Gasoline` = E0, `Ethanol` = E100). */
enum class Med17FuelBank { GASOLINE, ETHANOL }

/**
 * Multiplicative trim factor applied to one fuel bank's `KRKATE` / `KRKATE_PFI` constants by
 * DNWA Fuel Trim, anchored to the BIN values that were written so discarding a draft or viewing
 * an untrimmed revision automatically deactivates the factor.
 */
@Serializable
data class Med17FuelBankTrimFactor(
    val factor: Double = 1.0,
    /** Optional `zAddress -> BinWriteGateway.storedValue` snapshot written by Fuel Trim or Injectors; empty = always active. */
    val writtenSlotValues: Map<Int, Double> = emptyMap(),
)

/**
 * Per-car DNWA Fuel Trim multiplicative factors for E0 (`e0`) and E100 (`e100`) injector constants.
 */
@Serializable
data class Med17FuelTrimFactors(
    val e0: Med17FuelBankTrimFactor = Med17FuelBankTrimFactor(),
    val e100: Med17FuelBankTrimFactor = Med17FuelBankTrimFactor(),
) {
    fun entry(bank: Med17FuelBank): Med17FuelBankTrimFactor = when (bank) {
        Med17FuelBank.GASOLINE -> e0
        Med17FuelBank.ETHANOL -> e100
    }

    /**
     * Returns the active trim factor for [bank] against [liveTables], or `1.0` when no trim
     * factor is active or the current BIN bytes no longer match any recorded slot snapshot.
     */
    fun activeFactor(bank: Med17FuelBank, liveTables: List<Pair<TableDefinition, Map3d>>): Double {
        val entry = entry(bank)
        if (!entry.factor.isFinite() || entry.factor <= 0.0 || abs(entry.factor - 1.0) < FACTOR_EPSILON) {
            return 1.0
        }
        if (entry.writtenSlotValues.isEmpty()) return entry.factor
        val byAddress = liveTables.associate { (def, map) ->
            def.zAxis.address to map.zAxis.firstOrNull()?.firstOrNull()
        }
        val matches = entry.writtenSlotValues.any { (address, expected) ->
            val current = byAddress[address] ?: return@any false
            current.isFinite() && abs(current - expected) <= STORED_SLOT_TOLERANCE
        }
        return if (matches) entry.factor else 1.0
    }

    fun withEntry(bank: Med17FuelBank, entry: Med17FuelBankTrimFactor): Med17FuelTrimFactors = when (bank) {
        Med17FuelBank.GASOLINE -> copy(e0 = entry)
        Med17FuelBank.ETHANOL -> copy(e100 = entry)
    }

    companion object {
        private const val FACTOR_EPSILON = 1e-6
        /** ~1.4 raw counts of `1/96000` ms/%. */
        private const val STORED_SLOT_TOLERANCE = 1.5e-5

        /**
         * Records a DNWA Fuel Trim write that scaled [bank]'s `KRKATE` / `KRKATE_PFI` scalars by
         * [appliedMultiplier]. Compounds with any already-active factor for [bank] and merges the
         * written slot snapshots with any existing snapshots on the other injector bank.
         */
        fun recordTrimWrite(
            settings: CarSettingsRepository,
            binWriter: BinWriteGateway,
            tables: List<Pair<TableDefinition, Map3d>>,
            bank: Med17FuelBank,
            appliedMultiplier: Double,
            writtenScalars: List<Pair<TableDefinition, Double>>,
        ) {
            require(appliedMultiplier.isFinite() && appliedMultiplier > 0.0) {
                "Fuel trim multiplier must be finite and positive, not $appliedMultiplier"
            }
            val currentFactors = settings.hardware.value.dnwaFuelTrimFactors
            val active = currentFactors.activeFactor(bank, tables)
            val compounded = active * appliedMultiplier
            val existingSlots = if (abs(active - 1.0) < FACTOR_EPSILON) emptyMap() else currentFactors.entry(bank).writtenSlotValues
            val updatedSlots = existingSlots + writtenScalars.associate { (def, value) ->
                def.zAxis.address to binWriter.storedValue(def.zAxis, value)
            }
            val nextEntry = Med17FuelBankTrimFactor(factor = compounded, writtenSlotValues = updatedSlots)
            settings.updateHardware { hw ->
                hw.copy(dnwaFuelTrimFactors = hw.dnwaFuelTrimFactors.withEntry(bank, nextEntry))
            }
        }

        /**
         * Updates the stored slot snapshots after an Injectors write while an active trim factor
         * is in effect, so the factor stays matched to the newly written BIN bytes.
         */
        fun refreshWrittenSlots(
            settings: CarSettingsRepository,
            binWriter: BinWriteGateway,
            tables: List<Pair<TableDefinition, Map3d>>,
            bank: Med17FuelBank,
            writtenScalars: List<Pair<TableDefinition, Double>>,
        ) {
            if (writtenScalars.isEmpty()) return
            val currentFactors = settings.hardware.value.dnwaFuelTrimFactors
            val active = currentFactors.activeFactor(bank, tables)
            if (abs(active - 1.0) < FACTOR_EPSILON) return
            val existing = currentFactors.entry(bank)
            val updatedSlots = existing.writtenSlotValues + writtenScalars.associate { (def, value) ->
                def.zAxis.address to binWriter.storedValue(def.zAxis, value)
            }
            settings.updateHardware { hw ->
                hw.copy(
                    dnwaFuelTrimFactors = hw.dnwaFuelTrimFactors.withEntry(
                        bank,
                        existing.copy(writtenSlotValues = updatedSlots),
                    ),
                )
            }
        }
    }
}
