package ecu.me7

import ecu.api.EcuLogAdapter.LogConsumer
import ecu.shared.Me7StyleLogAdapter

/**
 * Log adapter for Bosch ME7.x (`ME7Logger`, `MxT Logger`, `Zeitronix`, with 5120 half-baro auto-scaling).
 */
object Me7LogAdapter : Me7StyleLogAdapter(
    supportedConsumers = DEFAULT_ME7_CONSUMERS + LogConsumer.INTAKE_TEMP + LogConsumer.GEARS,
    support5120Scaling = true
)
