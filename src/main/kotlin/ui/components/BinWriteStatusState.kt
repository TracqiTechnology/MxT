package ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay

/**
 * The status of one Write button. Success auto-hides after three seconds; an
 * error stays until the next write attempt so the reason can be read.
 */
@Composable
fun rememberBinWriteStatus(): MutableState<BinWriteStatus> {
    val status = remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    LaunchedEffect(status.value) {
        if (status.value == BinWriteStatus.Success) {
            delay(3000)
            status.value = BinWriteStatus.Idle
        }
    }
    return status
}
