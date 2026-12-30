package agent

import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import data.project.Car
import data.project.CarDefinitions
import data.project.MapAssignment
import data.project.ProjectStore
import domain.port.CalibrationMapSlot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentRevisionAssignmentsTest {
    private val stock = File("example/me7/bin/8D0907551M-0002.bin")
    private val definition = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val pull = File("example/me7/logs/me7/log_typical_20180722_131032.csv")

    private fun MxTAgentEngine.call(tool: String, args: JsonObjectBuilder.() -> Unit) =
        callTool(tool, buildJsonObject(args)).also { assertTrue(it.getValue("ok").jsonPrimitive.boolean, "$it") }

    private fun MxTAgentEngine.open(carId: String, revision: Int) = call("mxt_project") {
        put("action", "open_car")
        put("car_id", carId)
        put("revision", revision)
    }

    private fun MxTAgentEngine.load(file: File) = call("mxt_logs") {
        put("action", "load")
        put("paths", JsonArray(listOf(JsonPrimitive(file.absolutePath))))
    }

    private fun checkProposal(
        dir: File,
        slot: CalibrationMapSlot,
        platform: EcuPlatform = EcuPlatform.ME7,
        propose: MxTAgentEngine.() -> Unit,
    ) {
        val bin = stock.copyTo(File(dir, "stock.bin"))
        val role = slot.name
        fun tablePattern(title: String) =
            Regex("""<XDFTABLE\b(?:(?!</XDFTABLE>).)*?<title>$title</title>.*?</XDFTABLE>""", RegexOption.DOT_MATCHES_ALL)
        val publicXdf = definition.readText()
        // The D-gain optimizer can use a definition without KFLDRL. This keeps the cross-definition
        // boost-run history refusal from blocking the gain proposal when we reopen Rev. 1.
        val xdf = if (slot == CalibrationMapSlot.KFLDRQ2) publicXdf.replace(tablePattern("KFLDRL"), "") else publicXdf
        val table = requireNotNull(tablePattern(role).find(xdf)).value
        val alternate = "${role}_ALT"
        val a = File(dir, "a.xdf").apply {
            writeText(xdf.replaceFirst(table, table + "\n" + table.replace("<title>$role</title>", "<title>$alternate</title>")))
        }
        val b = a.copyTo(File(dir, "b.xdf"))
        fun assignment(file: File, title: String): MapAssignment {
            val tableDef = file.inputStream().use { XdfParser.parseToList(it) }.second.first { it.tableName == title }
            return MapAssignment(title, tableDef.tableDescription, tableDef.zAxis.unit)
        }

        val root = File(dir, "store")
        val store = ProjectStore(root)
        val car = store.createCar(
            store.addCustomer("Shop").id, "Test car", platform, bin,
            CarDefinitions(xdf = b.absolutePath), Car.NO_PROFILE, null,
        )
        val older = store.addDefinition(car.id, CarDefinitions(xdf = a.absolutePath), maps = mapOf(slot.storageKey to assignment(a, alternate)))
        store.setRevisionDefinition(car.id, 0, older.id)
        store.importRevision(car.id, bin, "Current", null, onTheCar = false, definitionId = Car.LEGACY_DEFINITION_ID)
        val currentPick = mapOf(slot.storageKey to assignment(b, role))
        store.updateCar(car.id) {
            it.copy(
                activeRevision = 1,
                workingBin = store.revisionBin(car.id, 1).absolutePath,
                setup = it.setup.copy(maps = currentPick),
            )
        }

        MxTAgentEngine(storeRoot = root).use { engine ->
            for ((revision, savedPick) in listOf(0 to older.maps, 1 to currentPick)) {
                engine.open(car.id, revision)
                engine.propose()
                assertEquals(
                    savedPick.getValue(slot.storageKey).title,
                    engine.pendingProposals.getValue(role).first.tableName,
                    "proposal for the map assigned on Rev. $revision",
                )
                store.reload()
                assertEquals(currentPick, store.cars.value.single().setup.maps)
            }
        }
    }

    @Test
    fun `optimizer proposes the D gain assigned on the opened revision`(@TempDir dir: File) {
        checkProposal(dir, CalibrationMapSlot.KFLDRQ2) {
            load(pull)
            call("mxt_optimize") { put("targets", JsonArray(listOf(JsonPrimitive("KFLDRQ2")))) }
        }
    }

    @Test
    fun `ME7 Boost Control proposes the integrator limit assigned on the opened revision`(@TempDir dir: File) {
        val sweep = File(dir, "sweep.csv").apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,plsol_w,tans")
                var time = 0
                for (rpm in listOf(2200, 3200, 4200)) {
                    for ((duty, boost) in listOf(0 to 200, 30 to 450, 60 to 700, 90 to 1000)) {
                        repeat(16) { appendLine("${time++},$rpm,95,$duty,1000,${1000 + boost},3,1700,20") }
                    }
                }
            })
        }
        checkProposal(dir, CalibrationMapSlot.KFLDIMX) {
            load(sweep)
            call("mxt_calibrate_me7") { put("calculator", "ldrpid"); put("filter_transients", false) }
        }
    }

    @Test
    fun `MED17 Boost Control proposes the integrator limit assigned on the opened revision`(@TempDir dir: File) {
        val sweep = File(dir, "med17-sweep.csv").apply {
            writeText(buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine("Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),WGDC(tvldste_w) (%)," +
                    "Pres atmo(pu_w) (hPa),Pres intake manifold abs(psrg_w) (hPa),Pres tgt before throt(pvds_w) (hPa)")
                var sample = 0
                for (rpm in listOf(2200, 3200, 4200)) {
                    for ((duty, boost) in listOf(0 to 200, 30 to 450, 60 to 700, 90 to 1000)) {
                        repeat(16) { appendLine("${sample++ * 0.05},$rpm,95,$duty,1000,${1000 + boost},1700") }
                    }
                }
            })
        }
        // Reuse the public pressure-based tables as a synthetic MED17 calibration for the shared calculator.
        checkProposal(dir, CalibrationMapSlot.KFLDIMX, EcuPlatform.MED17) {
            load(sweep)
            call("mxt_calibrate_med17") { put("calculator", "ldrpid"); put("filter_transients", false) }
        }
    }

    @Test
    fun `optimizer finds a held boost run through parents on the opened revision definition`(@TempDir dir: File) {
        val bin = stock.copyTo(File(dir, "stock.bin"))
        val xdf = definition.copyTo(File(dir, "older.xdf"))
        val currentXdf = definition.copyTo(File(dir, "current.xdf"))
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, bin,
            CarDefinitions(xdf = xdf.absolutePath), Car.NO_PROFILE, null,
        )
        val run = File(dir, "run.bin")
        // KFLDRL's 160 little-endian cells are 0.005% per count. 10% is 0x07d0.
        run.writeBytes(bin.readBytes().also { bytes ->
            repeat(160) { cell ->
                bytes[0x1D7AE + 2 * cell] = 0xd0.toByte()
                bytes[0x1D7AE + 2 * cell + 1] = 0x07
            }
        })
        store.importRevision(car.id, run, "Held run", null, onTheCar = false, parent = 0, definitionId = Car.LEGACY_DEFINITION_ID)
        store.importRevision(car.id, run, "Held run copied", null, onTheCar = false, parent = 1)
        val current = store.addDefinition(car.id, CarDefinitions(xdf = currentXdf.absolutePath))
        store.importRevision(car.id, bin, "Current", null, onTheCar = false, parent = 0, definitionId = current.id)
        store.updateCar(car.id) { it.copy(definitions = current.definitions, activeRevision = 3) }

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.open(car.id, 2)
            engine.load(pull)
            val answer = engine.call("mxt_optimize") {}
            val warnings = answer.getValue("warnings").jsonArray.map { it.jsonPrimitive.content }
            assertEquals(
                listOf("Rev. 2 holds a 10 % run."),
                warnings.filter { it.startsWith("Rev. 2 holds") || it.startsWith("Cannot read Rev.") },
            )
            assertFalse("KFLDRL" in engine.pendingProposals)
            assertFalse("KFLDIMX" in engine.pendingProposals)
        }
    }

    @Test
    fun `opened revision with empty assignments does not inherit current setup overrides`(@TempDir dir: File) {
        val bin = stock.copyTo(File(dir, "stock.bin"))
        val slot = CalibrationMapSlot.KFLDRQ2
        val role = slot.name
        val alternate = "${role}_ALT"
        fun tablePattern(title: String) =
            Regex("""<XDFTABLE\b(?:(?!</XDFTABLE>).)*?<title>$title</title>.*?</XDFTABLE>""", RegexOption.DOT_MATCHES_ALL)
        val xdf = definition.readText().replace(tablePattern("KFLDRL"), "")
        val table = requireNotNull(tablePattern(role).find(xdf)).value
        val olderXdf = File(dir, "older-empty-maps.xdf").apply {
            writeText(xdf.replaceFirst(table, table + "\n" + table.replace("<title>$role</title>", "<title>$alternate</title>")))
        }
        val currentXdf = olderXdf.copyTo(File(dir, "current-custom-maps.xdf"))
        val altDef = currentXdf.inputStream().use { XdfParser.parseToList(it) }.second.first { it.tableName == alternate }
        val currentPick = mapOf(slot.storageKey to MapAssignment(alternate, altDef.tableDescription, altDef.zAxis.unit))

        val root = File(dir, "store")
        val store = ProjectStore(root)
        val car = store.createCar(
            store.addCustomer("Shop").id, "Test car", EcuPlatform.ME7, bin,
            CarDefinitions(xdf = currentXdf.absolutePath), Car.NO_PROFILE, null,
        )
        val older = store.addDefinition(car.id, CarDefinitions(xdf = olderXdf.absolutePath), maps = emptyMap())
        store.setRevisionDefinition(car.id, 0, older.id)
        store.importRevision(car.id, bin, "Current", null, onTheCar = false, definitionId = Car.LEGACY_DEFINITION_ID)
        store.updateCar(car.id) {
            it.copy(
                activeRevision = 1,
                workingBin = store.revisionBin(car.id, 1).absolutePath,
                setup = it.setup.copy(maps = currentPick),
            )
        }

        MxTAgentEngine(storeRoot = root).use { engine ->
            engine.open(car.id, 0)
            engine.load(pull)
            engine.call("mxt_optimize") { put("targets", JsonArray(listOf(JsonPrimitive(role)))) }
            assertEquals(role, engine.pendingProposals.getValue(role).first.tableName)

            engine.open(car.id, 1)
            engine.load(pull)
            engine.call("mxt_optimize") { put("targets", JsonArray(listOf(JsonPrimitive(role)))) }
            assertEquals(alternate, engine.pendingProposals.getValue(role).first.tableName)
        }
    }
}
