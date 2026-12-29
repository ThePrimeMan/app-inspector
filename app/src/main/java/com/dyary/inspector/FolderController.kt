package com.dyary.inspector

import android.content.Context
import android.media.MediaScannerConnection
import androidx.lifecycle.SavedStateHandle
import com.dyary.inspector.core.FolderItem
import com.dyary.inspector.core.FolderOps
import com.dyary.inspector.core.StoragePolicy
import com.dyary.inspector.core.TextDocument
import com.dyary.inspector.core.formatBytes
import com.dyary.inspector.core.isZip
import com.dyary.inspector.data.Jobs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Files waiting for "Paste here". */
data class FolderClipboard(val paths: List<String>, val move: Boolean)

data class EditorState(
    val path: String,
    /** Null while loading. */
    val document: TextDocument? = null,
    val draft: String = "",
    val saving: Boolean = false,
    /** The file changed outside the app since it was opened. */
    val conflict: Boolean = false,
) {
    val dirty: Boolean get() = document?.editable == true && draft != document.text
}

data class FolderState(
    val directory: String,
    /** Listings of the open folder and its expanded subfolders. A null value means unreadable. */
    val listings: Map<String, List<FolderItem>?> = emptyMap(),
    val expanded: Set<String> = emptySet(),
    val selected: Set<String> = emptySet(),
    val clipboard: FolderClipboard? = null,
    val loading: Boolean = false,
    /** Non-null while a file operation runs. */
    val busy: String? = null,
    val editor: EditorState? = null,
)

/** State and actions of the Folders tab. Lives in the view model, so it survives rotation. */
class FolderController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val policy: StoragePolicy,
    private val notify: (String) -> Unit,
    private val onStorageChanged: (relocated: List<Pair<String, String>>) -> Unit,
    /** Keeps the open folder across process death. */
    private val saved: SavedStateHandle,
) {
    val root: String = policy.root.path
    private val mutable = MutableStateFlow(
        FolderState(
            directory = saved.get<String>(KEY_DIRECTORY) ?: root,
            expanded = saved.get<ArrayList<String>>(KEY_EXPANDED)?.toSet().orEmpty(),
        ),
    )
    val state = mutable.asStateFlow()

    private var loadJob: Job? = null
    private var operation: Job? = null

    fun isAllowed(path: String): Boolean = policy.isAllowed(File(path))

    fun isProtected(path: String): Boolean = FolderOps(policy).isProtected(File(path))

    fun open(path: String) {
        if (!isAllowed(path)) {
            notify("This folder is off limits")
            return
        }
        mutable.update {
            it.copy(directory = File(path).path, expanded = emptySet(), selected = emptySet(), listings = emptyMap())
        }
        remember()
        refresh()
    }

    private fun remember() {
        saved[KEY_DIRECTORY] = state.value.directory
        saved[KEY_EXPANDED] = ArrayList(state.value.expanded)
    }

    fun up() {
        val current = state.value.directory
        if (current != root) File(current).parent?.let(::open)
    }

    fun toggleExpanded(path: String) {
        mutable.update { s ->
            if (path in s.expanded) {
                // Selections inside a collapsed folder would be invisible, so they are dropped.
                s.copy(
                    expanded = s.expanded.filterNot { it == path || it.startsWith("$path/") }.toSet(),
                    selected = s.selected.filterNot { it.startsWith("$path/") }.toSet(),
                )
            } else s.copy(expanded = s.expanded + path)
        }
        remember()
        refresh()
    }

    fun refresh() {
        loadJob?.cancel()
        loadJob = scope.launch {
            mutable.update { it.copy(loading = true) }
            val snapshot = state.value
            val result = try {
                withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    val ops = FolderOps(policy, checkCancelled = { job.ensureActive() })
                    // The open folder may have been deleted elsewhere.
                    val directory = generateSequence(File(snapshot.directory)) { it.parentFile }
                        .firstOrNull { it.isDirectory && policy.isAllowed(it) } ?: policy.root
                    val expanded = snapshot.expanded.filter { File(it).isDirectory }.toSet()
                    val listings = (expanded + directory.path).associateWith { ops.list(File(it)) }
                    Triple(directory.path, expanded, listings)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(loading = false) }
                notify("Could not read this folder: ${e.message}")
                return@launch
            }
            val (directory, expanded, listings) = result
            val present = listings.values.flatMap { list -> list.orEmpty().map { it.path } }.toSet()
            mutable.update {
                it.copy(
                    directory = directory,
                    expanded = expanded,
                    listings = listings,
                    selected = it.selected.intersect(present),
                    loading = false,
                )
            }
            remember()
        }
    }

    fun toggle(path: String) = mutable.update {
        it.copy(selected = if (path in it.selected) it.selected - path else it.selected + path)
    }

    fun selectAll() = mutable.update { s ->
        s.copy(selected = s.listings[s.directory].orEmpty().filter { it.allowed }.map { it.path }.toSet())
    }

    fun clearSelection() = mutable.update { it.copy(selected = emptySet()) }

    fun hold(paths: Collection<String>, move: Boolean) {
        val usable = if (move) paths.filterNot { isProtected(it) } else paths.toList()
        if (usable.size < paths.size) notify("System folders cannot be moved")
        if (usable.isEmpty()) return
        mutable.update { it.copy(clipboard = FolderClipboard(usable, move), selected = emptySet()) }
    }

    fun dropClipboard() = mutable.update { it.copy(clipboard = null) }

    fun paste() {
        val clip = state.value.clipboard ?: return
        val destination = File(state.value.directory)
        val verb = if (clip.move) "Moving" else "Copying"
        run(verb, if (clip.move) "Moved" else "Copied", onStart = { dropClipboard() }) { ops ->
            val sources = clip.paths.map { File(it) }
            if (clip.move) ops.move(sources, destination) else ops.copy(sources, destination)
        }
    }

    fun delete(paths: Collection<String>) = run("Deleting", "Deleted") { ops -> ops.delete(paths.map { File(it) }) }

    fun rename(path: String, name: String) = run("Renaming", "Renamed") { ops -> ops.rename(File(path), name) }

    fun newFolder(name: String) {
        val parent = File(state.value.directory)
        run("Creating folder", "Created") { ops -> ops.newFolder(parent, name) }
    }

    fun cancelOperation() {
        operation?.cancel()
    }

    private fun run(verb: String, past: String, onStart: () -> Unit = {}, block: (FolderOps) -> Unit) {
        if (operation?.isActive == true) {
            notify("Wait for the current operation to finish")
            return
        }
        onStart()
        mutable.update { it.copy(busy = "$verb…", selected = emptySet()) }
        operation = scope.launch {
            var ops: FolderOps? = null
            var failure: String? = null
            var cancelled = false
            try {
                withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    var shown = 0L
                    val current = FolderOps(
                        policy,
                        checkCancelled = { job.ensureActive() },
                        onProgress = { name, done, total ->
                            val now = System.currentTimeMillis()
                            if (now - shown > 200) {
                                shown = now
                                val amount = if (total > 0) " · ${formatBytes(done)} / ${formatBytes(total)}" else ""
                                mutable.update { it.copy(busy = "$verb $name$amount") }
                            }
                        },
                    )
                    ops = current
                    block(current)
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } catch (e: IOException) {
                failure = e.message
            } catch (e: SecurityException) {
                failure = "Android blocked this"
            } catch (e: IllegalArgumentException) {
                failure = "A file name here cannot be handled"
            } finally {
                mutable.update { it.copy(busy = null) }
                ops?.let { report(it, past, failure, cancelled) } ?: failure?.let(notify)
                refresh()
            }
        }
    }

    private fun report(ops: FolderOps, past: String, failure: String?, cancelled: Boolean) {
        val problems = listOfNotNull(failure) + ops.errors
        val parts = ArrayList<String>()
        if (cancelled) parts += "Cancelled"
        if (ops.done > 0) parts += "$past ${ops.done} item(s)"
        parts += (problems + ops.notes).take(3)
        val hidden = problems.size + ops.notes.size - 3
        if (hidden > 0) parts += "and $hidden more"
        if (parts.isNotEmpty()) notify(parts.joinToString("\n"))
        if (ops.changed.isNotEmpty()) {
            ops.changed.chunked(500).forEach {
                MediaScannerConnection.scanFile(context, it.toTypedArray(), null, null)
            }
            onStorageChanged(ops.relocated)
        }
    }

    /** Extracts the APKs and bundles among [paths] with the existing extraction service. */
    fun extractAll(paths: Collection<String>) = scope.launch {
        val archives = withContext(Dispatchers.IO) {
            paths.filter { val f = File(it); f.isFile && policy.isAllowed(f) && isZip(f) }
        }
        clearSelection()
        if (archives.isEmpty()) {
            notify("Nothing to extract: select APK or bundle files")
        } else if (!Jobs.extract(context, archives.map { "file:$it" })) {
            notify("Android did not allow the extraction to start")
        }
    }

    fun edit(path: String) {
        if (!isAllowed(path)) {
            notify("This file is off limits")
            return
        }
        mutable.update { it.copy(editor = EditorState(path)) }
        scope.launch {
            try {
                val document = withContext(Dispatchers.IO) { TextDocument.read(File(path)) }
                updateEditor(path) { it.copy(document = document, draft = document.text) }
            } catch (e: IOException) {
                closeEditor()
                notify(e.message ?: "Cannot read this file")
            } catch (e: SecurityException) {
                closeEditor()
                notify("Android blocked reading this file")
            }
        }
    }

    fun setDraft(text: String) = mutable.update { it.copy(editor = it.editor?.copy(draft = text)) }

    fun closeEditor() = mutable.update { it.copy(editor = null) }

    fun dismissConflict() = mutable.update { it.copy(editor = it.editor?.copy(conflict = false)) }

    /** @param force overwrite even if the file changed since it was opened. */
    fun save(force: Boolean = false) {
        val editor = state.value.editor ?: return
        val document = editor.document ?: return
        if (!document.editable || editor.saving) return
        val file = File(editor.path)
        updateEditor(editor.path) { it.copy(saving = true, conflict = false) }
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (!force && document.changedOnDisk(file)) null else {
                        val bytes = document.encode(editor.draft)
                        policy.write(file, overwrite = true) { it.write(bytes) }
                    }
                }
                if (result == null) {
                    updateEditor(editor.path) { it.copy(saving = false, conflict = true) }
                    return@launch
                }
                val saved = result.file
                MediaScannerConnection.scanFile(context, arrayOf(saved.path), null, null)
                updateEditor(editor.path) {
                    it.copy(
                        path = saved.path,
                        saving = false,
                        document = document.copy(
                            text = editor.draft,
                            size = saved.length(),
                            modified = saved.lastModified(),
                        ),
                    )
                }
                notify(if (saved.path == file.canonicalPath) "Saved" else "Saved as ${saved.path}")
                onStorageChanged(emptyList())
                refresh()
            } catch (e: IOException) {
                updateEditor(editor.path) { it.copy(saving = false) }
                notify("Save failed: ${e.message}")
            } catch (e: SecurityException) {
                updateEditor(editor.path) { it.copy(saving = false) }
                notify("Save failed: Android blocked it")
            }
        }
    }

    private companion object {
        const val KEY_DIRECTORY = "folders.directory"
        const val KEY_EXPANDED = "folders.expanded"
    }

    /** Ignored if the editor has moved on to another file. */
    private fun updateEditor(path: String, change: (EditorState) -> EditorState) = mutable.update { s ->
        val editor = s.editor
        if (editor == null || editor.path != path) s else s.copy(editor = change(editor))
    }
}
