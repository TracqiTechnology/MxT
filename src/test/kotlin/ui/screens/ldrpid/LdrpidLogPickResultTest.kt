package ui.screens.ldrpid

import data.project.draft.WriteTarget
import domain.port.BinWriteOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

// Apart from FixedDutyViewModelTest: this calls userChangedLogs, so it cannot compile without the change that added it.
@OptIn(ExperimentalCoroutinesApi::class)
class LdrpidLogPickResultTest {
    @Test
    fun `a log pick clears the previous write result`(@TempDir dir: File) = runTest {
        with(FixedDutyViewModelTest()) {
            page(dir) { vm, _, _, writer, draft, _ ->
                advanceUntilIdle()
                val refusal = BinWriteOutcome.Error("Could not replace the draft BIN.")
                vm.requestRunWrite(WriteTarget.ToDraft(draft), duty = 0)
                assertNotNull(vm.uiState.value.pendingSweepWrite, "${vm.uiState.value.writeOutcome}")
                writer.nextBatchOutcome = refusal
                assertEquals(refusal, vm.confirmSweepWrite())
                assertEquals(refusal, vm.uiState.value.writeOutcome)

                vm.onToolLogsChanged(null, emptyList(), null, hasLogs = false, userChangedLogs = true)

                assertNull(vm.uiState.value.writeOutcome, "The earlier refusal stayed on the band")
                advanceUntilIdle()
                assertNull(vm.uiState.value.writeOutcome, "The refusal came back")
                assertEquals(0L, writer.commitCount.value)
            }
        }
    }
}
