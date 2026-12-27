package ui.screens.me7maps

import data.project.MapSensorPoints
import domain.model.me7.MapSensorWizard.MapSensorPill

/** The two points a preset stands for, as the car's hardware keeps them. */
internal fun MapSensorPill.points(): MapSensorPoints = MapSensorPoints(v1, p1Hpa, v2, p2Hpa)

/** The preset with exactly these points; null for a sensor typed by hand. */
internal fun MapSensorPoints.pill(): MapSensorPill? = MapSensorPill.entries.firstOrNull { it.points() == this }
