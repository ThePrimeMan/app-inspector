package com.dyary.inspector.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings as SettingsIcon
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.dyary.inspector.MainViewModel
import com.dyary.inspector.UiState
import com.dyary.inspector.core.Category
import com.dyary.inspector.core.SortMode
import com.dyary.inspector.core.formatBytes
import com.dyary.inspector.core.isZip
import com.dyary.inspector.core.isInside
import com.dyary.inspector.core.sortedBy
import com.dyary.inspector.data.FileEntry
import com.dyary.inspector.data.SignatureReport
import com.dyary.inspector.data.StoragePermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Filter keys: a Category name, "group:<name>" or "pin:<path>". */
private fun matches(file: FileEntry, filter: String, state: UiState): Boolean = when {
    filter.startsWith("group:") ->
        state.groups.firstOrNull { it.name == filter.removePrefix("group:") }?.extensions?.contains(file.extension) == true
    filter.startsWith("pin:") -> isInside(file.path, filter.removePrefix("pin:"))
    // Files claimed by a custom group leave "Other".
    filter == Category.OTHER.name ->
        file.category == Category.OTHER && state.groups.none { file.extension in it.extensions }
    else -> file.category.name == filter
}

@Composable
fun FilesScreen(state: UiState, viewModel: MainViewModel) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(SortMode.NEWEST) }
    var filter by rememberSaveable { mutableStateOf(Category.APKS.name) }
    var openPath by rememberSaveable { mutableStateOf<String?>(null) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<Set<String>?>(null) }
    val haptics = LocalHapticFeedback.current

    val byPath = remember(state.files) { state.files.associateBy { it.path } }
    val visible = remember(state.files, state.groups, filter, query, sort) {
        state.files
            .filter { matches(it, filter, state) && it.name.contains(query, true) }
            .sortedBy(sort, { it.name }, { it.size }, { it.modified })
    }
    val groups = remember(state.duplicates, byPath, query, sort) {
        state.duplicates.orEmpty()
            .filter { group -> group.paths.any { File(it).name.contains(query, true) } }
            .sortedBy(sort, { File(it.paths.first()).name }, { it.wastedBytes },
                { group -> group.paths.maxOf { byPath[it]?.modified ?: 0L } })
    }
    val inDuplicates = state.duplicates != null || state.hashing != null

    BackHandler(state.selected.isNotEmpty() || inDuplicates) {
        if (state.selected.isNotEmpty()) viewModel.select(emptySet()) else viewModel.closeDuplicates()
    }

    fun row(path: String) {
        if (state.selected.isEmpty()) openPath = path else viewModel.toggle(path)
    }

    fun longPress(path: String) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        viewModel.toggle(path)
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.selected.isNotEmpty()) {
            InfoCard(highlighted = true) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    val bytes = state.selected.sumOf { byPath[it]?.size ?: 0L }
                    Text("${state.selected.size} selected · ${formatBytes(bytes)}", Modifier.weight(1f))
                    TextButton(onClick = { viewModel.select(emptySet()) }) { Text("Cancel") }
                    TextButton(onClick = { confirmDelete = state.selected }) {
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 12.dp),
        ) {
            if (!state.filesAccess) {
                item {
                    Banner(
                        "Files needs \"All files access\" to scan shared storage.",
                        "Grant access",
                    ) {
                        if (!StoragePermission.request(context)) {
                            viewModel.notify("Could not open the All files access screen")
                        }
                    }
                }
                return@LazyColumn
            }
            item { SearchAndSort(query, { query = it }, sort, { sort = it }) }
            item {
                ChipRow {
                    IconButton(onClick = viewModel::scan) { Icon(Icons.Default.Refresh, "Rescan") }
                    IconButton(onClick = { showSettings = true }) { Icon(Icons.Default.SettingsIcon, "Folder and group settings") }
                    FilterChip(inDuplicates, {
                        if (inDuplicates) viewModel.closeDuplicates() else viewModel.findDuplicates()
                    }, { Text("Duplicates") }, enabled = !state.scanning)
                    if (!inDuplicates) {
                        Category.entries.forEach { category ->
                            FilterChip(filter == category.name, { filter = category.name; viewModel.select(emptySet()) },
                                { Text(category.label) })
                        }
                        state.groups.forEach { group ->
                            val key = "group:${group.name}"
                            FilterChip(filter == key, { filter = key; viewModel.select(emptySet()) }, { Text(group.name) })
                        }
                        state.pinned.sorted().forEach { folder ->
                            val key = "pin:$folder"
                            FilterChip(filter == key, { filter = key; viewModel.select(emptySet()) },
                                { Text("📌 ${File(folder).name}") })
                        }
                    }
                }
            }
            when {
                state.scanning -> item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Scanning… ${state.scanned} files", Modifier.weight(1f))
                            TextButton(onClick = viewModel::cancelScan) { Text("Cancel") }
                        }
                        ShimmerList()
                    }
                }
                state.hashing != null -> item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Comparing files… ${(state.hashing * 100).toInt()}%")
                        LinearProgressIndicator(progress = { state.hashing }, modifier = Modifier.fillMaxWidth())
                    }
                }
                state.duplicates != null -> {
                    item {
                        Column {
                            Text("${groups.size} groups · ${formatBytes(groups.sumOf { it.wastedBytes })} wasted",
                                style = MaterialTheme.typography.titleSmall)
                            if (groups.isNotEmpty()) TextButton(onClick = {
                                // Keeps the first copy of every group.
                                viewModel.select(groups.flatMap { it.paths.drop(1) })
                            }) { Text("Select extra copies (keeps the first of each)") }
                        }
                    }
                    groups.forEach { group ->
                        item(key = "header:${group.hash}") {
                            Text("${group.paths.size} × ${formatBytes(group.size)} · SHA-256 ${group.hash.take(12)}…",
                                Modifier.padding(top = 8.dp), style = mono())
                        }
                        items(group.paths, key = { it }) { path ->
                            byPath[path]?.let { file ->
                                FileRow(file, path in state.selected, { row(path) }, { longPress(path) })
                            }
                        }
                    }
                }
                else -> {
                    item {
                        Text("${visible.size} files · ${formatBytes(visible.sumOf { it.size })} · long-press to select",
                            style = MaterialTheme.typography.labelMedium)
                    }
                    items(visible, key = { it.path }) { file ->
                        FileRow(file, file.path in state.selected, { row(file.path) }, { longPress(file.path) })
                    }
                }
            }
        }
    }

    openPath?.let { byPath[it] }?.let { file ->
        FileSheet(file, state, viewModel, { confirmDelete = setOf(file.path) }) { openPath = null }
    }

    confirmDelete?.let { paths ->
        val losesAll = paths.size > 1 && state.duplicates.orEmpty().any { paths.containsAll(it.paths) }
        ConfirmDialog(
            title = "Delete ${paths.size} file(s)?",
            text = (if (losesAll) "Warning: this removes EVERY copy of at least one duplicate.\n\n" else "") +
                paths.take(5).joinToString("\n") { File(it).name } +
                (if (paths.size > 5) "\n… and ${paths.size - 5} more" else "") +
                "\n\nThis is permanent. There is no recycle bin.",
            confirm = "Delete file(s)",
            onConfirm = { viewModel.delete(paths) },
            onDismiss = { confirmDelete = null },
        )
    }

    if (showSettings) FolderSettingsSheet(state, viewModel) { showSettings = false }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileRow(file: FileEntry, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    InfoCard(Modifier.clip(CardShape).combinedClickable(onClick = onClick, onLongClick = onLongClick), highlighted = selected) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (selected) Icon(Icons.Default.CheckCircle, "Selected")
                Text(file.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall)
                Chip(file.extension.uppercase().ifEmpty { "FILE" })
            }
            Text(File(file.path).parent.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = mono())
            Text("${formatBytes(file.size)} · ${formatDate(file.modified)}", style = mono())
        }
    }
}

private fun contentUri(context: Context, file: FileEntry): Uri =
    FileProvider.getUriForFile(context, "${context.packageName}.files", File(file.path))

private fun mimeOf(file: FileEntry): String =
    if (file.extension == "apk") "application/vnd.android.package-archive"
    else MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension) ?: "*/*"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileSheet(
    file: FileEntry,
    state: UiState,
    viewModel: MainViewModel,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var report by remember(file.path) { mutableStateOf<SignatureReport?>(null) }
    var checking by remember(file.path) { mutableStateOf(false) }
    val installable = file.extension in setOf("apk", "apks", "xapk")
    val preview by produceState<String?>(null, file.path) {
        if (file.category == Category.TEXT) value = viewModel.fileRepo.readPreview(file.path)
    }

    // Decided by content, so a renamed bundle such as .apk.1 is still offered.
    val extractable by produceState(false, file.path) {
        value = withContext(Dispatchers.IO) { isZip(File(file.path)) }
    }

    fun install() {
        if (!context.packageManager.canRequestPackageInstalls()) {
            viewModel.notify("Allow installs from App Inspector, then tap Install again")
            context.open(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
                viewModel::notify,
            )
        } else if (file.extension == "apk") {
            context.open(
                Intent(Intent.ACTION_VIEW).setDataAndType(contentUri(context, file), mimeOf(file))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                viewModel::notify,
            )
        } else {
            viewModel.installBundle(file.path)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        SheetBody {
            Text(file.name, style = MaterialTheme.typography.titleLarge)
            CopyPath(file.path, viewModel)
            Field("Size", formatBytes(file.size))
            Field("Modified", formatDate(file.modified))

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    context.open(
                        Intent(Intent.ACTION_VIEW).setDataAndType(contentUri(context, file), mimeOf(file))
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                        viewModel::notify,
                    )
                }) { Text("Open") }
                OutlinedButton(onClick = {
                    val uri = contentUri(context, file)
                    val send = Intent(Intent.ACTION_SEND).setType(mimeOf(file))
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    send.clipData = ClipData.newRawUri(file.name, uri)
                    context.open(Intent.createChooser(send, "Share"), viewModel::notify)
                }) { Text("Share") }
                OutlinedButton(onClick = onDelete) { Text("Delete file", color = MaterialTheme.colorScheme.error) }
            }

            if (extractable) {
                Button(
                    onClick = {
                        viewModel.extract(listOf("file:${file.path}"))
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Extract All") }
            }

            if (installable) {
                if (state.exporting) Text("Preparing install…")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = ::install, enabled = !state.exporting) { Text("Install") }
                    OutlinedButton(enabled = !checking, onClick = {
                        scope.launch {
                            checking = true
                            report = viewModel.appRepo.compareSignature(File(file.path))
                            checking = false
                        }
                    }) { Text(if (checking) "Checking…" else "Compare signature") }
                }
                report?.let {
                    InfoCard(highlighted = !it.isProblem) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(it.title, style = MaterialTheme.typography.titleSmall,
                                color = if (it.isProblem) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSecondaryContainer)
                            it.lines.forEach { line -> Text(line, style = mono()) }
                        }
                    }
                }
            }
            if (file.category == Category.TEXT) {
                InfoCard { Text(preview ?: "Reading…", Modifier.padding(12.dp), style = mono()) }
            }
        }
    }
}
