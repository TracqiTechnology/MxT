package data.project

import data.model.EcuPlatform
import data.preferences.MapPreference
import data.preferences.MapPreferenceManager
import data.preferences.a2l.A2lFilePreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.csv.WinOlsCsvFilePreferences
import data.preferences.kfzw.KfzwSwitchMapPreferences
import data.preferences.kffwtbr.KffwtbrPreferences
import data.preferences.kfurl.KfurlPreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.io.File

/**
 * The app's open customer and car; every screen and tool reads this, never a platform switch.
 *
 * The Java preferences stay the live working store every screen, parser and writer already reads.
 * The car record is the durable, authoritative copy: opening a car applies it to the preferences
 * (files, ECU platform, map assignments, numeric settings, log headers), and while a car is open
 * every change of those preferences is captured into its record immediately. Nothing a screen
 * does can leak one car's preferences into another: capture is keyed to the open car and is
 * suspended while a car is being applied.
 *
 * The write target is the car's working BIN (`BinFilePreferences`): R0 is a read-only copy in the
 * car's folder and is never written.
 */
object CurrentProject {

    private val _store = MutableStateFlow(ProjectStore.atDefaultLocation())
    val store: StateFlow<ProjectStore> = _store.asStateFlow()

    private val _customer = MutableStateFlow<Customer?>(null)
    val customer: StateFlow<Customer?> = _customer.asStateFlow()

    private val _car = MutableStateFlow<Car?>(null)
    val car: StateFlow<Car?> = _car.asStateFlow()

    private val _ecuFamily = MutableStateFlow<EcuPlatform?>(null)
    /** = `car?.family`. */
    val ecuFamily: StateFlow<EcuPlatform?> = _ecuFamily.asStateFlow()

    private val _migrationError = MutableStateFlow<String?>(null)
    /** Why the first-start migration could not finish (it retries on the next start), or null. */
    val migrationError: StateFlow<String?> = _migrationError.asStateFlow()

    private val lock = Any()
    @Volatile private var capturing = true
    private var processHooksRegistered = false
    private var observers: Observers? = null
    private var storeJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** Makes [customerId] the open customer; closes the open car when it belongs to someone else. */
    fun openCustomer(id: String): Unit = synchronized(lock) {
        val customer = _store.value.customers.value.firstOrNull { it.id == id } ?: return
        val open = _car.value
        if (open != null && open.customerId != id) closeCar()
        _customer.value = customer
        _store.value.lastCustomerId = id
    }

    /** Opens no customer (the Choose customer screen); closes the open car. */
    fun closeCustomer(): Unit = synchronized(lock) {
        closeCar()
        _customer.value = null
    }

    /** Persists the outgoing car (prefs → car), applies the incoming (car → prefs) and opens it. */
    fun openCar(id: String): Unit = synchronized(lock) {
        attachObservers()
        val store = _store.value
        if (store.cars.value.none { it.id == id }) throw NoSuchElementException("No car $id")
        // Capture first, then read: re-opening the open car must apply what was just captured,
        // not the record from before (numeric settings are only captured here and on exit).
        captureNow()
        val car = store.cars.value.first { it.id == id }
        applyToPrefs(car)
        _customer.value = store.customers.value.firstOrNull { it.id == car.customerId }
        _car.value = car
        _ecuFamily.value = car.family
        store.lastCustomerId = car.customerId
        store.lastCarId = car.id
    }

    /** Persists the open car and shows no car (the preferences keep their values). */
    fun closeCar(): Unit = synchronized(lock) {
        if (_car.value == null) return
        captureNow()
        detachObservers()
        _car.value = null
        _ecuFamily.value = null
        _store.value.lastCarId = null
    }

    /**
     * Start of the app: migrate today's preferences into a customer "You" if that has not happened,
     * then apply the last open car's record to the preferences (the car wins) and open it.
     * Runs before any screen reads the preferences.
     */
    fun startup(store: ProjectStore): Unit = synchronized(lock) {
        useStore(store)
        _car.value = null
        _ecuFamily.value = null
        _customer.value = null
        _migrationError.value = null
        val hadCars = store.cars.value.isNotEmpty()
        ProjectMigration.migrateIfNeeded(store)?.let { _migrationError.value = it }
        // The user who upgraded finds the car they were working on open, not a list to pick it from.
        if (!hadCars && store.lastCarId == null) store.cars.value.singleOrNull()?.let { store.lastCarId = it.id }
        val last = store.lastCarId?.let { id -> store.cars.value.firstOrNull { it.id == id } }
        if (last != null) {
            attachObservers()
            applyToPrefs(last)
            _customer.value = store.customers.value.firstOrNull { it.id == last.customerId }
            _car.value = last
            _ecuFamily.value = last.family
        }
    }

    /**
     * Replaces the store without migrating or opening anything (tests build a fresh app state with
     * it): no customer and no car is open afterwards.
     */
    fun useStore(store: ProjectStore): Unit = synchronized(lock) {
        detachObservers()
        _store.value = store
        _car.value = null
        _ecuFamily.value = null
        _customer.value = null
        storeJob?.cancel()
        storeJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.cars.collect { cars ->
                val open = _car.value ?: return@collect
                cars.firstOrNull { it.id == open.id }?.let { _car.value = it }
            }
        }
    }

    /**
     * Shows nothing open and stops recording, without touching the preferences or any store (test teardown):
     * no preference listener and no observer of this object remains afterwards.
     */
    internal fun resetForTesting(): Unit = synchronized(lock) {
        detachObservers()
        _car.value = null
        _ecuFamily.value = null
        _customer.value = null
    }

    /**
     * Applies [profile] to the open car: a profile of another ECU family is refused with the reason
     * (returned); otherwise it is applied, the car records it as its profile, and null is returned.
     */
    fun applyProfile(profile: ConfigurationProfile): String? = synchronized(lock) {
        val car = _car.value
        val profileFamily = EcuPlatform.entries.firstOrNull { it.name == profile.ecuPlatform }
        if (car != null && profileFamily != null && profileFamily != car.family) {
            return "This profile is for ${profileFamily.shortName}; this car is ${car.family.shortName}"
        }
        ProfileManager.applyProfile(profile)
        if (car != null) setProfileName(profile.name)
        captureNow()
        null
    }

    /** Records the open car's VIN (normalised by the store). */
    fun setVin(raw: String?): Unit = synchronized(lock) {
        val car = _car.value ?: return
        _store.value.setVin(car.id, raw)
    }

    /** Records [name] as the open car's profile. */
    fun setProfileName(name: String?): Unit = synchronized(lock) {
        val car = _car.value ?: return
        _store.value.updateCar(car.id) { it.copy(profileName = name) }
    }

    /**
     * Persists the open car's record from the preferences now (window close, car switch, a setting
     * changed). Reads the preferences and builds the record with no lock held, takes this lock only to
     * check that the car is still open and that no car was being applied meanwhile, and calls the store
     * with the lock released: publishing the new record resumes UI collectors, which can wait on the UI
     * dispatcher, while a thread inside that dispatcher asks for this lock (applyProfile -> captureNow).
     *
     * Captures are ordered by when they read: each takes a stamp before its first preference read, and the
     * store, under its own lock, drops a capture older than the last one it wrote for the car. A change is
     * always followed by a capture that reads it, so a capture that read before the change can arrive last
     * (a settings capture queued on the AWT thread behind a Setup change) without overwriting it.
     */
    fun captureNow() {
        val epoch = prefsEpoch
        if (epoch % 2L == 1L) return          // a car is being applied to the preferences
        val car: Car
        val store: ProjectStore
        synchronized(lock) {
            if (!capturing) return
            car = _car.value ?: return
            store = _store.value
        }
        if (store.cars.value.none { it.id == car.id }) return
        val stamp = captureStamps.incrementAndGet()
        val files = PrefsBridge.captureFiles()
        val setup = PrefsBridge.captureSetup(car.name)
        synchronized(lock) {
            if (!capturing || prefsEpoch != epoch || _car.value?.id != car.id || _store.value !== store) return
        }
        store.updateCar(car.id) { current ->
            // Runs under the store's lock: checking and recording the stamp is atomic with the write.
            if (stamp < (lastWrittenStamp[car.id] ?: 0L)) current
            else {
                lastWrittenStamp[car.id] = stamp
                current.copy(workingBin = files.workingBin, definitions = files.definitions, setup = setup)
            }
        }
    }

    /** Source of capture stamps: a larger stamp read the preferences later. */
    private val captureStamps = java.util.concurrent.atomic.AtomicLong()

    /** The stamp of the newest capture the store accepted, per car id. */
    private val lastWrittenStamp = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Odd while [applyToPrefs] is running: a capture that read the preferences meanwhile is discarded. */
    @Volatile private var prefsEpoch = 0L

    private fun applyToPrefs(car: Car) {
        capturing = false
        prefsEpoch++
        try {
            PrefsBridge.apply(car)
        } finally {
            prefsEpoch++
            capturing = true
        }
    }

    /** What [attachObservers] registered, kept so that [detachObservers] can remove all of it. */
    private class Observers(
        val settingsListener: java.util.prefs.PreferenceChangeListener,
        val settingsNodes: List<java.util.prefs.Preferences>,
        val mapListener: () -> Unit,
        val fileJobs: List<Job>,
    )

    /** Every settings object registers its node on first use; touch them all, then listen on each node. */
    private fun watchSettingsNodes(): Pair<java.util.prefs.PreferenceChangeListener, List<java.util.prefs.Preferences>> {
        ProfileManager.exportSettings("")
        // The prefs event thread must not take the project lock itself: persisting the car resumes
        // collectors that need the UI dispatcher, which the UI thread holds while it waits for this
        // lock (a map assignment calls captureNow there). Capturing on the UI thread keeps one order.
        val listener = java.util.prefs.PreferenceChangeListener { java.awt.EventQueue.invokeLater { captureNow() } }
        val nodes = mutableListOf<java.util.prefs.Preferences>()
        fun watch(node: java.util.prefs.Preferences) {
            node.addPreferenceChangeListener(listener)
            nodes += node
            node.childrenNames().forEach { watch(node.node(it)) }
        }
        watch(java.util.prefs.Preferences.userRoot().node("data/preferences"))
        return listener to nodes
    }

    /** Observes the preferences while a car is open; a no-op when already attached. Call under [lock]. */
    private fun attachObservers() {
        if (observers != null) return
        PrefsBridge.registerAllMapPreferences()
        val mapListener: () -> Unit = { captureNow() }
        MapPreferenceManager.addChangeListener(mapListener)
        val jobs = listOf(
            BinFilePreferences.file, XdfFilePreferences.file, KpFilePreferences.file,
            A2lFilePreferences.file, WinOlsCsvFilePreferences.file,
        ).map { flow ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) { flow.drop(1).collect { captureNow() } }
        }
        // Numeric settings (max boost, PLSOL, fuel trim, ...) live in preference nodes under
        // data/preferences, not in a map or file flow: a change must reach the car's record when it
        // is made, because a crash, a force-quit or Cmd+Q never runs the window's close handler.
        val (listener, nodes) = watchSettingsNodes()
        observers = Observers(listener, nodes, mapListener, jobs)
        if (!processHooksRegistered) {
            processHooksRegistered = true
            Runtime.getRuntime().addShutdownHook(Thread { runCatching { captureNow() } })
        }
    }

    /** Removes everything [attachObservers] registered, so nothing of this object stays on the preferences. Call under [lock]. */
    private fun detachObservers() {
        val attached = observers ?: return
        observers = null
        attached.fileJobs.forEach { it.cancel() }
        MapPreferenceManager.removeChangeListener(attached.mapListener)
        attached.settingsNodes.forEach { node ->
            runCatching { if (node.nodeExists("")) node.removePreferenceChangeListener(attached.settingsListener) }
        }
    }
}

/** The preferences ↔ car-record translation. Reads the stored values, not the flows (which can be stale). */
internal object PrefsBridge {

    class Files(val workingBin: String?, val definitions: CarDefinitions)

    private const val SWITCH_SLOT_PREFIX = "kfzw_switch_"

    /** Touches every map preference so each is registered with [MapPreferenceManager]. */
    fun registerAllMapPreferences() {
        ProfileManager.defaultProfiles   // ProfileManager's init creates most map preferences
        KffwtbrPreferences               // not in a profile; Setup assigns it
        KfurlPreferences                 // not in a profile; the setup names the table when the XDF holds KFURL twice
    }

    private fun path(file: File): String? = file.path.takeIf { it.isNotEmpty() }?.let { file.absolutePath }

    fun captureFiles() = Files(
        workingBin = path(BinFilePreferences.getStoredFile()),
        definitions = CarDefinitions(
            xdf = path(XdfFilePreferences.getStoredFile()),
            kp = path(KpFilePreferences.getStoredFile()),
            a2l = path(A2lFilePreferences.getStoredFile()),
            winOlsCsv = path(WinOlsCsvFilePreferences.getStoredFile()),
        )
    )

    fun captureSetup(carName: String): CarSetup {
        registerAllMapPreferences()
        val maps = MapPreferenceManager.all()
            .filter { !it.id.startsWith(SWITCH_SLOT_PREFIX) }
            .mapNotNull { pref ->
                val s = pref.snapshotState()
                if (s.title == null && s.description == null && s.unit == null) null
                else pref.id to MapAssignment(s.title, s.description, s.unit)
            }
            .toMap()
        return CarSetup(
            maps = maps,
            kfzwSwitchMaps = KfzwSwitchMapPreferences.snapshotRefs(),
            settings = ProfileManager.exportSettings(carName),
        )
    }

    /** car → prefs. Only touches what differs, so an unchanged file does not trigger a re-parse. */
    fun apply(car: Car) {
        registerAllMapPreferences()
        if (EcuPlatformPreference.platform != car.family) EcuPlatformPreference.platform = car.family

        // Definitions first, the BIN last (the order a user loads them in).
        syncFile(car.definitions.xdf, XdfFilePreferences.getStoredFile(), XdfFilePreferences.file.value,
            XdfFilePreferences::setFile, XdfFilePreferences::clear)
        syncFile(car.definitions.kp, KpFilePreferences.getStoredFile(), KpFilePreferences.file.value,
            KpFilePreferences::setFile, KpFilePreferences::clear)
        syncFile(car.definitions.a2l, A2lFilePreferences.getStoredFile(), A2lFilePreferences.file.value,
            A2lFilePreferences::setFile, A2lFilePreferences::clear)
        syncFile(car.definitions.winOlsCsv, WinOlsCsvFilePreferences.getStoredFile(), WinOlsCsvFilePreferences.file.value,
            WinOlsCsvFilePreferences::setFile, WinOlsCsvFilePreferences::clear)
        syncFile(car.workingBin, BinFilePreferences.getStoredFile(), BinFilePreferences.file.value,
            BinFilePreferences::setFile, BinFilePreferences::clear)

        // Maps: every slot gets this car's assignment, or none (no leak from the previous car).
        for (pref in MapPreferenceManager.all()) {
            if (pref.id.startsWith(SWITCH_SLOT_PREFIX)) continue
            val a = car.setup.maps[pref.id]
            val wanted = MapPreference.State(a?.title, a?.description, a?.unit)
            if (pref.snapshotState() != wanted) pref.restoreState(wanted)
        }
        if (KfzwSwitchMapPreferences.snapshotRefs() != car.setup.kfzwSwitchMaps) {
            KfzwSwitchMapPreferences.restoreRefs(car.setup.kfzwSwitchMaps)
        }

        // Numeric settings and log headers: this car's, or the defaults for a car with none recorded.
        ProfileManager.applySettings(car.setup.settings ?: ConfigurationProfile())
    }

    private fun syncFile(
        wanted: String?, stored: File, live: File,
        set: (File) -> Unit, clear: () -> Unit,
    ) {
        if (wanted == null) {
            if (stored.path.isNotEmpty() || live.path.isNotEmpty()) clear()
        } else {
            val target = File(wanted)
            if (stored.absolutePath != target.absolutePath || live.absolutePath != target.absolutePath) set(target)
        }
    }
}
