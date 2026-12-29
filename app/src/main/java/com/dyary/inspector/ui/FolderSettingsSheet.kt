package com.dyary.inspector.ui

import android.content.ActivityNotFoundException
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dyary.inspector.MainViewModel
import com.dyary.inspector.UiState
import com.dyary.inspector.core.parseExtensions
import com.dyary.inspector.data.CustomGroup

/** Turns a picked "primary:Download/roms" tree into a real path. Null for SD cards and cloud folders. */
private fun treeToPath(tree: Uri, root: String): String? {
    if (tree.authority != "com.android.externalstorage.documents") return null
    val id = DocumentsContract.getTreeDocumentId(tree)
    if (!id.startsWith("primary:")) return null
    val relative = id.removePrefix("primary:")
    return if (relative.isEmpty()) null else "$root/$relative"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FolderSettingsSheet(state: UiState, viewModel: MainViewModel, onDismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var extensions by rememberSaveable { mutableStateOf("") }

    fun picked(tree: Uri?, apply: (String) -> Unit) {
        if (tree == null) return
        val path = treeToPath(tree, viewModel.fileRepo.root)
        if (path == null) viewModel.notify("Pick a folder inside internal storage") else apply(path)
    }
    val ignorePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        picked(tree) { viewModel.setIgnored(state.ignored + it) }
    }
    val pinPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        picked(tree) { viewModel.setPinned(state.pinned + it) }
    }

    fun pick(launch: () -> Unit) {
        try {
            launch()
        } catch (e: ActivityNotFoundException) {
            viewModel.notify("No folder picker on this device")
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        SheetBody {
            Text("Ignored folders", style = MaterialTheme.typography.titleMedium)
            Text("Android/data and Android/obb are always skipped.", style = MaterialTheme.typography.bodySmall)
            state.ignored.sorted().forEach { folder ->
                Removable(folder) { viewModel.setIgnored(state.ignored - folder) }
            }
            OutlinedButton(onClick = { pick { ignorePicker.launch(null) } }) { Text("Add ignored folder") }

            Text("Pinned folders", style = MaterialTheme.typography.titleMedium)
            state.pinned.sorted().forEach { folder ->
                Removable(folder) { viewModel.setPinned(state.pinned - folder) }
            }
            OutlinedButton(onClick = { pick { pinPicker.launch(null) } }) { Text("Pin a folder") }

            Text("Custom groups", style = MaterialTheme.typography.titleMedium)
            state.groups.forEach { group ->
                Removable("${group.name}: ${group.extensions.joinToString(", ")}") {
                    viewModel.setGroups(state.groups - group)
                }
            }
            OutlinedTextField(name, { name = it.replace("=", "") }, Modifier.fillMaxWidth(),
                label = { Text("Group name") }, singleLine = true)
            OutlinedTextField(extensions, { extensions = it }, Modifier.fillMaxWidth(),
                label = { Text("Extensions, e.g. nsp, xci, 3ds") }, singleLine = true)
            Button(
                enabled = name.isNotBlank() && parseExtensions(extensions).isNotEmpty(),
                onClick = {
                    val group = CustomGroup(name.trim(), parseExtensions(extensions))
                    viewModel.setGroups(state.groups.filterNot { it.name == group.name } + group)
                    name = ""
                    extensions = ""
                },
            ) { Text("Save group") }
        }
    }
}

@Composable
private fun Removable(text: String, onRemove: () -> Unit) {
    InfoCard {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f), style = mono())
            IconButton(onClick = onRemove) { Icon(Icons.Default.Close, "Remove") }
        }
    }
}
