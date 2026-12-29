package com.dyary.inspector.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dyary.inspector.FolderController
import com.dyary.inspector.FolderState
import com.dyary.inspector.MainViewModel
import com.dyary.inspector.UiState
import com.dyary.inspector.core.FolderItem
import com.dyary.inspector.core.FolderOps
import com.dyary.inspector.core.formatBytes
import com.dyary.inspector.core.isTextFileName
import com.dyary.inspector.core.isZip
import com.dyary.inspector.data.StoragePermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Share sheets fail with very large selections. */
private const val SHARE_LIMIT = 100

private class TreeRow(val item: FolderItem?, val depth: Int, val key: String, val message: String = "")

/** The open folder, with expanded subfolders listed under their parent. */
private fun treeRows(state: FolderState): List<TreeRow> {
    val rows = ArrayList<TreeRow>()
    fun add(directory: String, depth: Int) {
        if (directory !in state.listings) return
        val items = state.listings[directory]
        if (items == null) {
            rows += TreeRow(null, depth, "note:$directory", "Android will not let the app read this folder.")
            return
        }
        if (items.isEmpty()) rows += TreeRow(null, depth, "note:$directory", "Empty folder")
        for (item in items) {
            rows += TreeRow(item, depth, item.path)
            if (item.isDirectory && item.path in state.expanded) add(item.path, depth + 1)
        }
    }
    add(state.directory, 0)
    return rows
}

private sealed interface Prompt {
    data object NewFolder : Prompt
    data class Rename(val path: String) : Prompt
}

@Composable
fun FoldersScreen(state: UiState, viewModel: MainViewModel) {
    val context = LocalContext.current
    val folders = viewModel.folders
    val tree by folders.state.collectAsStateWithLifecycle()
    val job by viewModel.jobs.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    var prompt by remember { mutableStateOf<Prompt?>(null) }
    var confirmDelete by remember { mutableStateOf<Set<String>?>(null) }
    var detailsPath by rememberSaveable { mutableStateOf<String?>(null) }
    val rows = remember(tree.directory, tree.listings, tree.expanded) { treeRows(tree) }
    val items = remember(rows) { rows.mapNotNull { it.item }.associateBy { it.path } }

    // Files can change while the app is away, and an extraction adds to Export/.
    LifecycleResumeEffect(state.filesAccess) {
        if (state.filesAccess) folders.refresh()
        onPauseOrDispose {}
    }
    LaunchedEffect(job.running) { if (!job.running && state.filesAccess) folders.refresh() }

    BackHandler(state.filesAccess && (tree.selected.isNotEmpty() || tree.directory != folders.root)) {
        if (tree.selected.isNotEmpty()) folders.clearSelection() else folders.up()
    }

    if (!state.filesAccess) {
        Banner("Folders needs \"All files access\" to browse shared storage.", "Grant access") {
            if (!StoragePermission.request(context)) viewModel.notify("Could not open the All files access screen")
        }
        return
    }

    fun tap(item: FolderItem) {
        when {
            !item.allowed -> viewModel.notify("This location is off limits")
            tree.selected.isNotEmpty() -> folders.toggle(item.path)
            item.isDirectory -> folders.open(item.path)
            isTextFileName(item.name) -> folders.edit(item.path)
            item.extension in setOf("apk", "apks", "xapk", "apkm", "zip") -> detailsPath = item.path
            else -> context.openFile(item.path, viewModel::notify)
        }
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (tree.selected.isNotEmpty()) SelectionBar(tree, items, folders, viewModel,
            onRename = { prompt = Prompt.Rename(it) }, onDelete = { confirmDelete = tree.selected })
        tree.busy?.let { busy ->
            InfoCard(highlighted = true) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    MiddleEllipsisText(busy, Modifier.fillMaxWidth(), MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton(onClick = folders::cancelOperation) { Text("Cancel") }
                }
            }
        }
        tree.clipboard?.let { clip ->
            InfoCard(highlighted = true) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${if (clip.move) "Move" else "Copy"} ${clip.paths.size} item(s)", Modifier.weight(1f))
                    TextButton(onClick = folders::dropClipboard) { Text("Cancel") }
                    Button(onClick = folders::paste, enabled = tree.busy == null) { Text("Paste here") }
                }
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            contentPadding = PaddingValues(bottom = 12.dp),
        ) {
            stickyHeader {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Breadcrumbs(tree.directory, folders)
                }
            }
            item { QuickJumps(tree.directory, state, viewModel) }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { prompt = Prompt.NewFolder }, enabled = tree.busy == null) { Text("New folder") }
                    Spacer(Modifier.weight(1f))
                    Text("${tree.listings[tree.directory]?.size ?: 0} items", style = MaterialTheme.typography.labelMedium)
                    TextButton(onClick = folders::refresh) { Text("Refresh") }
                }
            }
            if (tree.loading && rows.isEmpty()) item { ShimmerList() }
            items(rows, key = { it.key }) { row ->
                val item = row.item
                if (item == null) {
                    Text(row.message, Modifier.padding(start = indent(row.depth) + 12.dp, top = 8.dp, bottom = 8.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    ItemRow(
                        item = item,
                        depth = row.depth,
                        expanded = item.path in tree.expanded,
                        selected = item.path in tree.selected,
                        folders = folders,
                        onClick = { tap(item) },
                        onLongClick = {
                            if (item.allowed) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                folders.toggle(item.path)
                            }
                        },
                        onRename = { prompt = Prompt.Rename(item.path) },
                        onDelete = { confirmDelete = setOf(item.path) },
                        onDetails = { detailsPath = item.path },
                        notify = viewModel::notify,
                    )
                }
            }
        }
    }

    detailsPath?.let { path ->
        DetailsSheet(path, state, viewModel, onDelete = { confirmDelete = setOf(path) }) { detailsPath = null }
    }

    when (val current = prompt) {
        Prompt.NewFolder -> NameDialog("New folder", "", "Create", folders::newFolder) { prompt = null }
        is Prompt.Rename -> NameDialog("Rename", File(current.path).name, "Rename",
            { folders.rename(current.path, it) }) { prompt = null }
        null -> Unit
    }

    confirmDelete?.let { paths ->
        val hasFolder = paths.any { File(it).isDirectory }
        ConfirmDialog(
            title = "Delete ${paths.size} item(s)?",
            text = paths.take(5).joinToString("\n") { File(it).name } +
                (if (paths.size > 5) "\n… and ${paths.size - 5} more" else "") +
                (if (hasFolder) "\n\nFolders are deleted with EVERYTHING inside them." else "") +
                "\n\nThis is permanent. There is no recycle bin.",
            confirm = "Delete",
            onConfirm = {
                folders.delete(paths)
                detailsPath = null
            },
            onDismiss = { confirmDelete = null },
        )
    }
}

private fun indent(depth: Int) = (minOf(depth, 6) * 14).dp

@Composable
private fun Breadcrumbs(directory: String, folders: FolderController) {
    val crumbs = remember(directory) {
        generateSequence(File(directory)) { if (it.path == folders.root) null else it.parentFile }
            .toList().asReversed()
    }
    val scroll = rememberScrollState()
    // Keeps the current folder in view.
    LaunchedEffect(directory, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = folders::up, enabled = directory != folders.root) {
            Icon(Icons.Default.KeyboardArrowUp, "Up one folder")
        }
        Row(Modifier.weight(1f).horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
            crumbs.forEachIndexed { index, folder ->
                if (index > 0) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp))
                TextButton(
                    onClick = { folders.open(folder.path) },
                    enabled = index < crumbs.lastIndex,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) { Text(if (folder.path == folders.root) "Storage" else folder.name, maxLines = 1) }
            }
        }
    }
}

/** Common places plus the folders pinned by the user, which the Files tab shares. */
@Composable
private fun QuickJumps(directory: String, state: UiState, viewModel: MainViewModel) {
    val folders = viewModel.folders
    val common = remember(directory) {
        listOf("Download", "Documents", "DCIM", "Pictures", "Export", "Android/obb", "Android/media")
            .map { File(folders.root, it) }.filter { it.isDirectory }
    }
    val pinned = directory in state.pinned
    ChipRow {
        if (directory != folders.root) {
            AssistChip(
                onClick = { viewModel.setPinned(if (pinned) state.pinned - directory else state.pinned + directory) },
                label = { Text(if (pinned) "Unpin this folder" else "Pin this folder") },
            )
        }
        state.pinned.sorted().filter { File(it).isDirectory }.forEach {
            AssistChip(onClick = { folders.open(it) }, label = { Text("📌 ${File(it).name}") })
        }
        common.filter { it.path !in state.pinned }.forEach { folder ->
            AssistChip(onClick = { folders.open(folder.path) },
                label = { Text(folder.path.removePrefix("${folders.root}/")) })
        }
    }
}

@Composable
private fun SelectionBar(
    tree: FolderState,
    items: Map<String, FolderItem>,
    folders: FolderController,
    viewModel: MainViewModel,
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val chosen = tree.selected.mapNotNull { items[it] }
    val onlyFiles = chosen.isNotEmpty() && chosen.none { it.isDirectory }
    val idle = tree.busy == null
    InfoCard(highlighted = true) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) {
            Text(
                "${tree.selected.size} selected · ${formatBytes(chosen.sumOf { it.size })} in files",
                Modifier.padding(start = 8.dp, top = 6.dp),
                style = MaterialTheme.typography.titleSmall,
            )
            FlowRow {
                TextButton(onClick = folders::clearSelection) { Text("Cancel") }
                TextButton(onClick = folders::selectAll) { Text("Select all") }
                TextButton(onClick = { folders.hold(tree.selected, move = false) }, enabled = idle) { Text("Copy") }
                TextButton(onClick = { folders.hold(tree.selected, move = true) }, enabled = idle) { Text("Move") }
                TextButton(onClick = { onRename(tree.selected.first()) }, enabled = idle && tree.selected.size == 1) {
                    Text("Rename")
                }
                TextButton(onClick = { context.share(chosen.map { it.path }, viewModel::notify) }, enabled = onlyFiles) {
                    Text("Share")
                }
                TextButton(onClick = { folders.extractAll(tree.selected) }, enabled = onlyFiles) { Text("Extract All") }
                TextButton(onClick = onDelete, enabled = idle) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun ItemRow(
    item: FolderItem,
    depth: Int,
    expanded: Boolean,
    selected: Boolean,
    folders: FolderController,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onDetails: () -> Unit,
    notify: (String) -> Unit,
) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    Box(Modifier.padding(start = indent(depth))) {
        InfoCard(Modifier.clip(CardShape).combinedClickable(onClick = onClick, onLongClick = onLongClick), highlighted = selected) {
            Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (item.isDirectory && item.allowed && !item.isLink) {
                    IconButton(onClick = { folders.toggleExpanded(item.path) }) {
                        Icon(
                            if (expanded) Icons.Default.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            if (expanded) "Collapse ${item.name}" else "Expand ${item.name}",
                        )
                    }
                } else {
                    Spacer(Modifier.width(48.dp))
                }
                Icon(
                    when {
                        selected -> Icons.Default.CheckCircle
                        item.isDirectory -> FolderIcon
                        else -> DocumentIcon
                    },
                    if (selected) "Selected" else if (item.isDirectory) "Folder" else "File",
                    tint = if (item.isDirectory) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(Modifier.weight(1f).padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    MiddleEllipsisText(item.name, Modifier.fillMaxWidth(), MaterialTheme.typography.titleSmall)
                    val details = when {
                        !item.allowed -> "Off limits"
                        item.isDirectory -> formatDate(item.modified)
                        else -> "${formatBytes(item.size)} · ${formatDate(item.modified)}"
                    }
                    Text(if (item.isLink) "Link · $details" else details, style = mono(MaterialTheme.typography.labelSmall),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (item.allowed) {
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Actions for ${item.name}") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            @Composable
                            fun entry(label: String, action: () -> Unit) =
                                DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; action() })

                            val fixed = folders.isProtected(item.path)
                            if (item.isDirectory) {
                                entry("Open") { folders.open(item.path) }
                            } else {
                                entry("Open with…") { context.openFile(item.path, notify, choose = true) }
                                entry("View / edit as text") { folders.edit(item.path) }
                                entry("Share") { context.share(listOf(item.path), notify) }
                                entry("Extract All") { folders.extractAll(listOf(item.path)) }
                            }
                            entry("Details") { onDetails() }
                            entry("Copy") { folders.hold(listOf(item.path), move = false) }
                            if (!fixed) {
                                entry("Move") { folders.hold(listOf(item.path), move = true) }
                                entry("Rename") { onRename() }
                                entry("Delete") { onDelete() }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Path, size and, for APKs and bundles, the same inspection as the Files tab. */
@Composable
private fun DetailsSheet(
    path: String,
    state: UiState,
    viewModel: MainViewModel,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val file = remember(path) { File(path) }
    if (!file.exists()) return
    val isFile = file.isFile
    val zip by produceState(false, path) { value = withContext(Dispatchers.IO) { isFile && isZip(file) } }
    val singleApk by produceState<Boolean?>(null, path) {
        value = isFile && viewModel.inspector.isSingleApk(file)
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        SheetBody {
            Text(file.name, style = MaterialTheme.typography.titleLarge)
            CopyPath(path, viewModel)
            if (isFile) Field("Size", formatBytes(file.length()))
            Field("Modified", formatDate(file.lastModified()))
            if (isFile) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { context.openFile(path, viewModel::notify) }) { Text("Open") }
                    TextButton(onClick = { context.share(listOf(path), viewModel::notify) }) { Text("Share") }
                    TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                }
            }
            if (zip) {
                Button(
                    onClick = {
                        viewModel.folders.extractAll(listOf(path))
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Extract All") }
                singleApk?.let { InspectionSection(remember(path) { listOf(file) }, it, state, viewModel) }
            }
        }
    }
}

@Composable
private fun NameDialog(
    title: String,
    initial: String,
    confirm: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable(initial) { mutableStateOf(initial) }
    val problem = FolderOps.nameProblem(name)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text("Name") },
                isError = name.isNotEmpty() && problem != null,
                supportingText = { if (name.isNotEmpty() && problem != null) Text(problem) },
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name); onDismiss() }, enabled = problem == null && name != initial) {
                Text(confirm)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun Context.sharedUri(path: String): Uri =
    FileProvider.getUriForFile(this, "$packageName.files", File(path))

private fun mimeType(path: String): String {
    val extension = File(path).extension.lowercase()
    return when {
        extension == "apk" -> "application/vnd.android.package-archive"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: if (isTextFileName(path)) "text/plain" else "*/*"
    }
}

/** Hands the file to another app. */
private fun Context.openFile(path: String, notify: (String) -> Unit, choose: Boolean = false) {
    val view = try {
        Intent(Intent.ACTION_VIEW).setDataAndType(sharedUri(path), mimeType(path))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (e: IllegalArgumentException) {
        notify("This file cannot be shared with other apps")
        return
    }
    open(if (choose) Intent.createChooser(view, "Open with") else view, notify)
}

private fun Context.share(paths: List<String>, notify: (String) -> Unit) {
    if (paths.isEmpty()) return
    if (paths.size > SHARE_LIMIT) {
        notify("Share at most $SHARE_LIMIT files at a time")
        return
    }
    val uris = try {
        ArrayList(paths.map { sharedUri(it) })
    } catch (e: IllegalArgumentException) {
        notify("One of these files cannot be shared")
        return
    }
    val send = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).setType(mimeType(paths[0])).putExtra(Intent.EXTRA_STREAM, uris[0])
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).setType(paths.map { mimeType(it) }.distinct().singleOrNull() ?: "*/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    }
    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = ClipData.newRawUri("files", uris[0]).apply {
        uris.drop(1).forEach { addItem(ClipData.Item(it)) }
    }
    open(Intent.createChooser(send, "Share"), notify)
}
