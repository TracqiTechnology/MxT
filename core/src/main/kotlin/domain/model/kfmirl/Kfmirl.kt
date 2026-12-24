package domain.model.kfmirl

/**
 * KFMIRL utility — historically contained stock map data for ME7.1.
 *
 * KFMIRL is computed as the ECU-style inverse of KFMIOP via
 * [KfmirlInverse.calculate] on the torque page (linear, rpm-paired, preserving
 * base KFMIRL where KFMIOP has no data), and by OptimizerCalculator for its
 * KFMIRL suggestion (#171). The legacy
 * stock map data has been removed as it had zero production callers.
 */
object Kfmirl
