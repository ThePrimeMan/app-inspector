package com.dyary.inspector

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.dyary.inspector.core.DiffStatus
import com.dyary.inspector.core.DuplicateGroup
import com.dyary.inspector.core.StorageIssue
import com.dyary.inspector.core.diffStatus
import com.dyary.inspector.data.AppEntry
import com.dyary.inspector.data.AppRepository
import com.dyary.inspector.data.BundleInstaller
import com.dyary.inspector.data.CustomGroup
import com.dyary.inspector.data.DeviceStats
import com.dyary.inspector.data.Diagnostics
import com.dyary.inspector.data.FileEntry
import com.dyary.inspector.data.FileRepository
import com.dyary.inspector.data.Inspector
import com.dyary.inspector.data.Jobs
import com.dyary.inspector.data.PackageEvents
import com.dyary.inspector.data.Prefs
import com.dyary.inspector.data.ThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class UiState(
    val stats: DeviceStats,
    val theme: ThemeMode,
    val apps: List<AppEntry> = emptyList(),
    val loadingApps: Boolean = true,
    val usageAccess: Boolean = false,
    val files: List<FileEntry> = emptyList(),
    val scanning: Boolean = false,
    val filesAccess: Boolean = false,
    val duplicates: List<DuplicateGroup>? = null,
    /** Non-null while hashing: fraction done. */
    val hashing: Float? = null,
    val selected: Set<String> = emptySet(),
    val ignored: Set<String> = emptySet(),
    val pinned: Set<String> = emptySet(),
    val groups: List<CustomGroup> = emptyList(),
    val exporting: Boolean = false,
    /** Files found so far by the running scan. */
    val scanned: Int = 0,
    val cacheBytes: Long = 0,
)

class MainViewModel(application: Application, savedState: SavedStateHandle) : AndroidViewModel(application) {
    init {
        // First, so nothing writes before leftovers of a killed process are cleared.
        Jobs.recover(application)
    }

    private val cache = Jobs.cache(application)
    private val errors = Jobs.errors(application)
    val appRepo = AppRepository(application, cache)
    val fileRepo = FileRepository(application, cache)
    val jobs = Jobs.state
    val inspector = Inspector(application, fileRepo.policy)
    private val diagnostics = Diagnostics(application, appRepo, fileRepo.policy)
    private val prefs = Prefs(application)

    private val _state = MutableStateFlow(
        UiState(
            stats = appRepo.deviceStats(),
            theme = prefs.theme,
            ignored = prefs.ignoredFolders,
            pinned = prefs.pinnedFolders,
            groups = prefs.customGroups,
        ),
    )
    val state = _state.asStateFlow()

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    /** The Folders tab. */
    val folders = FolderController(application, viewModelScope, fileRepo.policy, ::notify, ::onStorageChanged, savedState)

    private var appsJob: Job? = null
    private var scanJob: Job? = null
    private var hashJob: Job? = null

    private val packageReceiver = PackageEvents.register(application, ::onPackageChanged)

    init {
        // The cache size changes when a job ends.
        viewModelScope.launch {
            var running = false
            jobs.collect {
                if (running && !it.running) measureCache()
                running = it.running
            }
        }
    }

    override fun onCleared() {
        getApplication<Application>().unregisterReceiver(packageReceiver)
    }

    /** The Folders tab changed shared storage: saved folders follow renames, and the file list is re-read. */
    private fun onStorageChanged(relocated: List<Pair<String, String>>) {
        fun moved(path: String): String {
            val match = relocated.firstOrNull { (old, _) -> path == old || path.startsWith("$old/") }
            return if (match == null) path else match.second + path.removePrefix(match.first)
        }
        val pinned = _state.value.pinned.map(::moved).toSet()
        if (pinned != _state.value.pinned) setPinned(pinned)
        val ignored = _state.value.ignored.map(::moved).toSet()
        if (ignored != _state.value.ignored) {
            prefs.ignoredFolders = ignored
            _state.update { it.copy(ignored = ignored) }
        }
        scan()
    }

    private fun onPackageChanged(packageName: String) {
        // A full load already running may have read the old state, so start it over.
        if (appsJob?.isActive == true) {
            loadApps()
            return
        }
        viewModelScope.launch {
            attempt("Could not update the app list") {
                val entry = appRepo.loadApp(packageName)
                _state.update { state ->
                    state.copy(apps = state.apps.filterNot { it.packageName == packageName } + listOfNotNull(entry))
                }
            }
        }
    }

    private fun measureCache() = viewModelScope.launch {
        val bytes = withContext(Dispatchers.IO) { Jobs.cacheBytes(getApplication()) }
        _state.update { it.copy(cacheBytes = bytes) }
    }

    fun purgeCache() = viewModelScope.launch {
        val purged = withContext(Dispatchers.IO) { Jobs.purge(getApplication()) }
        notify(if (purged) "Cache purged" else "The cache is in use. Try again in a moment.")
        measureCache()
    }

    fun extract(ids: List<String>) {
        if (!Jobs.extract(getApplication(), ids)) notify("Android did not allow the extraction to start")
    }

    fun cancelExtraction() = Jobs.cancel(getApplication())

    fun clearFailures() {
        errors.clear()
        Jobs.publishFailures(errors)
        Jobs.update { it.copy(summary = null) }
    }

    /** Scans the failed folders and extracts the failed items again, nothing else. */
    fun retryFailed() {
        val ids = errors.list().map { it.id }
        val (folders, items) = ids.partition { it.startsWith("scan:") }
        if (items.isNotEmpty()) extract(items)
        if (folders.isEmpty()) return
        if (!fileRepo.hasAllFilesAccess()) {
            notify("Grant All files access first")
            return
        }
        viewModelScope.launch {
            attempt("Re-scan failed") {
                for (id in folders) {
                    val issues = ArrayList<StorageIssue>()
                    val found = fileRepo.scan(_state.value.ignored, id.removePrefix("scan:"), issues)
                    errors.remove(listOf(id))
                    record(issues)
                    _state.update { state ->
                        state.copy(files = (state.files + found).distinctBy { it.path })
                    }
                }
                notify("Re-scan finished")
            }
        }
    }

    private fun record(issues: List<StorageIssue>) {
        issues.forEach { errors.put("scan:${it.path}", "Folder could not be read") }
        Jobs.publishFailures(errors)
    }

    fun exportDiagnostics() = busy("Diagnostics failed") { "Saved ${diagnostics.export()}" }

    /** Badge for a single APK in the file list; null for bundles and for apps that are not installed. */
    suspend fun quickStatus(path: String): DiffStatus? {
        val file = File(path)
        if (!inspector.isSingleApk(file)) return null
        val found = inspector.inspect(listOf(file)).packages.singleOrNull() ?: return null
        return withContext(Dispatchers.IO) { diffStatus(found, appRepo.installedIdentity(found.packageName)) }
    }

    fun cancelScan() {
        scanJob?.cancel()
        _state.update { it.copy(scanning = false) }
    }

    /** Runs on every resume: permissions and installed apps can change while we are away. */
    fun refresh() {
        val access = fileRepo.hasAllFilesAccess()
        val newlyGranted = access && !_state.value.filesAccess
        _state.update {
            it.copy(stats = appRepo.deviceStats(), usageAccess = appRepo.hasUsageAccess(), filesAccess = access)
        }
        loadApps()
        measureCache()
        if (newlyGranted) scan()
    }

    fun loadApps() {
        appsJob?.cancel()
        appsJob = viewModelScope.launch {
            _state.update { it.copy(loadingApps = it.apps.isEmpty()) }
            attempt("Could not list apps") {
                val started = System.nanoTime()
                val apps = appRepo.loadApps()
                withContext(Dispatchers.IO) {
                    Jobs.recordTiming(getApplication(), "app list", started, "${apps.size} packages")
                }
                _state.update { it.copy(apps = apps) }
            }
            _state.update { it.copy(loadingApps = false) }
        }
    }

    fun scan() {
        if (!fileRepo.hasAllFilesAccess()) return
        scanJob?.cancel()
        hashJob?.cancel()
        scanJob = viewModelScope.launch {
            _state.update {
                it.copy(scanning = true, scanned = 0, duplicates = null, hashing = null, selected = emptySet())
            }
            attempt("Scan failed") {
                val issues = ArrayList<StorageIssue>()
                val started = System.nanoTime()
                val files = fileRepo.scan(_state.value.ignored, issues = issues) { count ->
                    _state.update { it.copy(scanned = count) }
                }
                withContext(Dispatchers.IO) {
                    Jobs.recordTiming(getApplication(), "file scan", started, "${files.size} files")
                }
                errors.remove(errors.list().map { it.id }.filter { it.startsWith("scan:") })
                record(issues)
                _state.update { it.copy(files = files, stats = appRepo.deviceStats()) }
            }
            _state.update { it.copy(scanning = false) }
        }
    }

    fun findDuplicates() {
        hashJob?.cancel()
        hashJob = viewModelScope.launch {
            _state.update { it.copy(hashing = 0f, duplicates = null, selected = emptySet()) }
            attempt("Duplicate search failed") {
                val started = System.nanoTime()
                val groups = fileRepo.duplicates(_state.value.files) { done, total ->
                    _state.update { it.copy(hashing = done / total.toFloat()) }
                }
                withContext(Dispatchers.IO) {
                    Jobs.recordTiming(getApplication(), "duplicate search", started, "${groups.size} groups")
                }
                _state.update { it.copy(duplicates = groups) }
            }
            _state.update { it.copy(hashing = null) }
        }
    }

    fun closeDuplicates() {
        hashJob?.cancel()
        _state.update { it.copy(duplicates = null, hashing = null, selected = emptySet()) }
    }

    fun toggle(path: String) = _state.update {
        it.copy(selected = if (path in it.selected) it.selected - path else it.selected + path)
    }

    fun select(paths: Collection<String>) = _state.update { it.copy(selected = paths.toSet()) }

    fun delete(paths: Set<String>) = viewModelScope.launch {
        val gone = fileRepo.delete(paths)
        _state.update { state ->
            state.copy(
                files = state.files.filterNot { it.path in gone },
                duplicates = state.duplicates?.mapNotNull { group ->
                    group.copy(paths = group.paths - gone).takeIf { it.paths.size > 1 }
                },
                selected = state.selected - gone,
                stats = appRepo.deviceStats(),
            )
        }
        val failed = paths.size - gone.size
        notify("Deleted ${gone.size} file(s)" + if (failed > 0) ", $failed could not be deleted" else "")
    }

    fun export(app: AppEntry, tree: Uri) = busy("Export failed") { "Saved ${appRepo.export(app, tree)}" }

    fun exportInventory(apps: List<AppEntry>, json: Boolean) =
        busy("Export failed") { "Saved Downloads/${appRepo.exportInventory(apps, json)}" }

    fun installBundle(path: String) = busy("Install failed") {
        BundleInstaller.install(getApplication(), File(path))
        "Waiting for the system installer"
    }

    private fun busy(failure: String, block: suspend () -> String) = viewModelScope.launch {
        _state.update { it.copy(exporting = true) }
        attempt(failure) { notify(block()) }
        _state.update { it.copy(exporting = false) }
    }

    private suspend fun attempt(failure: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notify("$failure: ${e.message}")
        }
    }

    fun notify(message: String) {
        _messages.trySend(message)
    }

    fun cycleTheme() {
        val next = ThemeMode.entries[(_state.value.theme.ordinal + 1) % ThemeMode.entries.size]
        prefs.theme = next
        _state.update { it.copy(theme = next) }
    }

    fun setIgnored(folders: Set<String>) {
        prefs.ignoredFolders = folders
        _state.update { it.copy(ignored = folders) }
        scan()
    }

    fun setPinned(folders: Set<String>) {
        prefs.pinnedFolders = folders
        _state.update { it.copy(pinned = folders) }
    }

    fun setGroups(groups: List<CustomGroup>) {
        prefs.customGroups = groups
        _state.update { it.copy(groups = prefs.customGroups) }
    }
}
