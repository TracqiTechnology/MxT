package ui.screens.fueltrim

import data.contract.Med17LogFileContract.Header
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import domain.port.FuelTrimLogOutcome
import kotlinx.coroutines.Dispatchers
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * After a write the BIN is read again on another thread. Its end and the end of the write both work the page out
 * again, and whichever comes last must show the calibration as it is then.
 */
class FuelTrimRereadOrderTest {

    private val table = fakeTableDef("Rel fuel mass fac inj type corr HO1 Gasoline 0", "rk_w", "factor", rows = 2, cols = 3)
    private val map = Map3d(arrayOf(20.0, 40.0, 60.0), arrayOf(1500.0, 3500.0), Array(2) { arrayOf(100.0, 120.0, 140.0) })

    private fun await(what: String, done: () -> Boolean) {
        val giveUp = System.nanoTime() + 30_000_000_000
        while (!done()) {
            assertTrue(System.nanoTime() < giveUp, "waited 30 s for $what")
            Thread.sleep(5)
        }
    }

    @Test
    fun `a re-read that ends while the write works the page out is not covered by the calibration from before it`() {
        val folder = Files.createTempDirectory("mxt-reread-order").toFile()
        val draftBin = File(folder, "R1.bin").apply { writeBytes(ByteArray(16)) }
        val baseBin = File(folder, "R0.bin").apply { writeBytes(ByteArray(16)) }
        val stored = FakeCalibrationRepository(
            CalibrationState(
                binFile = draftBin, mapSource = draftBin, tables = listOf(table to map), tableDefinitions = listOf(table),
            )
        ).apply {
            assignSlot(CalibrationMapSlot.RKW, table to map)
            revisionBins["car" to 0] = baseBin
            binTables[baseBin] = listOf(table to map)
        }

        // The re-read ends once the write's own rebuild has begun, and before that rebuild can publish.
        val written = AtomicBoolean()
        val reread = AtomicReference<Thread>()
        val calibration = object : CalibrationRepository by stored {
            override fun findMapByStorageKey(
                storageKey: String,
                tables: List<Pair<TableDefinition, Map3d>>,
            ): Pair<TableDefinition, Map3d>? {
                if (storageKey == CalibrationMapSlot.RKW.storageKey && written.compareAndSet(true, false)) {
                    val end = thread(name = "re-read") { stored.updateState { it.copy(readCommit = 1) } }
                    reread.set(end)
                    // It has shown the new calibration, or it waits for this rebuild to finish.
                    await("the re-read to end or to wait for the write") {
                        end.state == Thread.State.TERMINATED || end.state == Thread.State.BLOCKED
                    }
                }
                return stored.findMapByStorageKey(storageKey, tables)
            }
        }
        val target = WriteTarget.ToDraft(Draft("car", 1, 0, draftBin, Instant.EPOCH))
        val drafts = FakeBinWriteGateway(target)
        val writer = object : BinWriteGateway by drafts {
            override fun writeBatchToDraft(
                writes: List<Pair<TableDefinition, Map3d>>, asked: WriteTarget,
            ): BinWriteOutcome = drafts.writeBatchToDraft(writes, asked).also {
                stored.updateState { it.copy(writeCommit = 1) }
                written.set(true)
            }
        }
        val logged = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 0.1),
            Header.RPM_COLUMN_HEADER to listOf(2500.0, 2500.0),
            Header.ENGINE_LOAD_HEADER to listOf(30.0, 50.0),
            Header.STFT_COLUMN_HEADER to listOf(1.0, 1.0),
            Header.LTFT_COLUMN_HEADER to listOf(1.0, 1.0),
        )
        val logs = FakeLogSessionRepository().apply { nextFuelTrimOutcome = FuelTrimLogOutcome.Loaded(logged, 1, emptyList()) }
        // The write ends on a background thread, as in the app: on Unconfined the re-read would queue behind it.
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(dispatchers = TestDispatcherProvider(Dispatchers.Default), logsFactory = { logs }),
                module {
                    single<CalibrationRepository> { calibration }
                    single<BinWriteGateway> { writer }
                },
            ),
            allowOverride = true,
        )
        val car = CarContext.forPlatform(EcuPlatform.MED17)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, car, "fuel-trim-reread-order")
        val viewModel = scope.get<FuelTrimViewModel> { parametersOf(car) }
        try {
            viewModel.syncToolContext(
                carId = "car", logSignature = "run", logFiles = listOf(File("run.csv")), logRevisions = setOf(0),
                hasLogs = true, writeTarget = target,
            )
            await("the page to offer the write") { viewModel.uiState.value.canWrite }

            viewModel.executeBulkApply()

            await("the write to end") { viewModel.uiState.value.writeOutcome != null }
            assertNotNull(reread.get(), "the re-read ended during the write's rebuild").join(30_000)
            val state = viewModel.uiState.value
            assertEquals(BinWriteOutcome.Success, state.writeOutcome)
            assertFalse(state.rereadPending, "the BIN is read, so nothing waits for it")
        } finally {
            viewModel.close()
            koinApp.close()
        }
    }
}
