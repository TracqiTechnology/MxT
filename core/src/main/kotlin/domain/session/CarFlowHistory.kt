package domain.session

import data.project.Car
import data.project.CarContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** App-lifetime scan results, keyed by car and qualified by the saved inputs the scan used. */
class CarFlowHistory {
    private val _scans = MutableStateFlow<Map<String, CarFlow>>(emptyMap())
    val scans = _scans.asStateFlow()

    // The shell sits outside the car scope. Retain only the active service, which owns its result.
    private val _activeCheck = MutableStateFlow<CarCheckService?>(null)
    val activeCheck = _activeCheck.asStateFlow()

    internal fun attachCheck(service: CarCheckService) {
        _activeCheck.value = service
    }

    internal fun detachCheck(service: CarCheckService) {
        _activeCheck.compareAndSet(service, null)
    }

    fun record(carId: String, flow: CarFlow) {
        _scans.update { current ->
            if (flow.settled) current + (carId to flow) else current - carId
        }
    }
}

fun Map<String, CarFlow>.currentFlow(car: Car?, context: CarContext? = null): CarFlow? =
    car?.let { saved ->
        get(saved.id)?.takeIf { result ->
            result.source == saved.flowIdentity() && (context == null || result.context?.let {
                it.module == context.module && it.hack5120 == context.hack5120
            } == true)
        }
    }

fun CarFlow.currentCard(metadata: CarCardMetadata?): CarCardState? =
    card.takeIf { metadata != null && metadata == cardMetadata }
