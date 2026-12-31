package data.contract

import data.contract.Me7LogFileContract.Header as Me7
import data.contract.Med17LogFileContract.Header as Med17
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class LogFlagColumnsTest {
    @Test
    fun `both contracts mark each one-bit flag`() {
        assertEquals(
            setOf(
                Me7.LAMBDA_CONTROL_ACTIVE_HEADER,
                Me7.CANISTER_PURGE_ACTIVE_HEADER,
                Me7.FULL_LOAD_ENRICHMENT_HEADER,
                Me7.CATALYST_HEATING_HEADER,
                Me7.FUEL_CUT_ACTIVE_HEADER,
            ),
            Me7.entries.filter { it.isOneBitFlag }.toSet(),
        )
        assertEquals(
            setOf(
                Med17.LAMBDA_CONTROL_ACTIVE_HEADER,
                Med17.LAMBDA_CONTROL_CONTINUOUS_HEADER,
                Med17.FUEL_CUT_HEADER,
                Med17.PURGE_ACTIVE_HEADER,
                Med17.FULL_LOAD_ENRICHMENT_HEADER,
                Med17.CATALYST_HEATING_HEADER,
                Med17.TRANSIENT_COMP_ACTIVE_HEADER,
                Med17.CONTROLLER_HELD_MIN_HEADER,
                Med17.CONTROLLER_HELD_STRATEGY_HEADER,
                Med17.VALVE_LIFT_STATE_HEADER,
            ),
            Med17.entries.filter { it.isOneBitFlag }.toSet(),
        )
    }
}
