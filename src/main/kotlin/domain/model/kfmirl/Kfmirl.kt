package domain.model.kfmirl

/**
 * KFMIRL utility — historically contained stock map data for ME7.1.
 *
 * KFMIRL is computed as the ECU-style inverse of KFMIOP via
 * [KfmirlInverse.calculate] in KfmirlScreen (linear, rpm-paired, preserving
 * base KFMIRL where KFMIOP has no data). OptimizerCalculator still uses
 * [domain.math.Inverse.calculateInverse] for delta suggestions. The legacy
 * stock map data has been removed as it had zero production callers.
 */
object Kfmirl
