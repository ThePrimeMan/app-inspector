package com.dyary.inspector.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dyary.inspector.MainViewModel
import com.dyary.inspector.UiState
import com.dyary.inspector.core.SortMode
import com.dyary.inspector.core.formatBytes
import com.dyary.inspector.core.sortedBy
import com.dyary.inspector.data.AppDetails
import com.dyary.inspector.data.AppEntry
import com.dyary.inspector.data.StoragePermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

fun Context.open(intent: Intent, onFailure: (String) -> Unit) {
    try {
        startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        onFailure("No app can handle this")
    } catch (e: SecurityException) {
        onFailure("Android blocked this action")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppsScreen(state: UiState, viewModel: MainViewModel) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var sort by rememberSaveable { mutableStateOf(SortMode.NAME) }
    var showSystem by rememberSaveable { mutableStateOf(false) }
    var openPackage by rememberSaveable { mutableStateOf<String?>(null) }

    val visible = remember(state.apps, query, sort, showSystem) {
        state.apps
            .filter { showSystem || !it.isSystem }
            .filter { it.label.contains(query, true) || it.packageName.contains(query, true) }
            .sortedBy(sort, { it.label }, { it.totalBytes }, { it.firstInstallTime })
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 12.dp),
    ) {
        item { SearchAndSort(query, { query = it }, sort, { sort = it }) }
        item {
            ChipRow {
                FilterChip(!showSystem, { showSystem = false }, { Text("User apps only") })
                FilterChip(showSystem, { showSystem = true }, { Text("All packages") })
                TextButton(onClick = { viewModel.exportInventory(visibleForExport(state, showSystem), false) },
                    enabled = !state.loadingApps) { Text("Export CSV") }
                TextButton(onClick = { viewModel.exportInventory(visibleForExport(state, showSystem), true) },
                    enabled = !state.loadingApps) { Text("Export JSON") }
            }
        }
        if (!state.usageAccess) item {
            Banner(
                "Grant Usage Access to see app, data and cache sizes. If the switch is greyed out: " +
                    "App info for App Inspector → ⋮ menu → Allow restricted settings.",
                "Open Usage Access",
            ) { context.open(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS), viewModel::notify) }
        }
        if (state.loadingApps) {
            item { ShimmerList() }
        } else {
            item { Text("${visible.size} packages", style = MaterialTheme.typography.labelMedium) }
            if (visible.isEmpty()) item {
                EmptyState(if (query.isBlank()) "No apps to show." else "No apps match your search.")
            }
            items(visible, key = { it.packageName }) { app ->
                AppRow(app, viewModel) { openPackage = app.packageName }
            }
        }
    }

    // Looked up by name, so the sheet closes by itself once the app is uninstalled.
    state.apps.firstOrNull { it.packageName == openPackage }?.let { app ->
        AppSheet(app, state, viewModel) { openPackage = null }
    }
}

private fun visibleForExport(state: UiState, showSystem: Boolean) =
    state.apps.filter { showSystem || !it.isSystem }.sortedBy { it.label.lowercase() }

@Composable
private fun AppIcon(packageName: String, viewModel: MainViewModel) {
    val icon by produceState<Bitmap?>(null, packageName) {
        value = withContext(Dispatchers.IO) { viewModel.appRepo.icon(packageName) }
    }
    Box(Modifier.size(44.dp)) {
        icon?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppRow(app: AppEntry, viewModel: MainViewModel, onClick: () -> Unit) {
    InfoCard(Modifier.clip(CardShape).clickable(onClick = onClick)) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            AppIcon(app.packageName, viewModel)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(app.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall)
                    Text(formatBytes(app.totalBytes), style = mono())
                }
                MiddleEllipsisText(app.packageName, Modifier.fillMaxWidth(), mono())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Chip(app.versionName.take(20))
                    Chip(app.abi, emphasis = app.abi == "32-bit")
                    Chip("SDK ${app.targetSdk}")
                    if (app.isSplit) Chip("Split APK", emphasis = true)
                    if (app.isSystem) Chip("System")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppSheet(app: AppEntry, state: UiState, viewModel: MainViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val details by produceState<AppDetails?>(null, app.packageName, app.lastUpdateTime) {
        value = viewModel.appRepo.details(app.packageName)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree: Uri? ->
        if (tree != null) viewModel.export(app, tree)
    }
    var showPermissions by rememberSaveable(app.packageName) { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        SheetBody {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                AppIcon(app.packageName, viewModel)
                Column {
                    Text(app.label, style = MaterialTheme.typography.titleLarge)
                    Text(app.packageName, style = mono())
                }
            }
            // The sheet covers the root snackbar, so progress is shown here too.
            if (state.exporting) Text("Working…", color = MaterialTheme.colorScheme.primary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { try {
                        folderPicker.launch(null)
                    } catch (e: ActivityNotFoundException) {
                        viewModel.notify("No folder picker on this device")
                    } }, enabled = !state.exporting) { Text("Export APK") }
                OutlinedButton(onClick = {
                    context.open(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.packageName}")),
                        viewModel::notify,
                    )
                }) { Text("App info") }
                if (!app.isSystem && app.packageName != context.packageName) {
                    OutlinedButton(onClick = {
                        context.open(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.packageName}")), viewModel::notify)
                    }) { Text("Uninstall app", color = MaterialTheme.colorScheme.error) }
                }
            }

            Button(
                onClick = {
                    if (StoragePermission.isGranted()) {
                        viewModel.extract(listOf("app:${app.packageName}"))
                        onDismiss()
                    } else if (!StoragePermission.request(context)) {
                        viewModel.notify("Could not open the All files access screen")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Extract All") }

            Field("Version", "${app.versionName} (${app.versionCode})")
            Field("First installed", formatDate(app.firstInstallTime))
            Field("Last updated", formatDate(app.lastUpdateTime))
            Field("Target SDK / ABI", "${app.targetSdk} / ${app.abi}")
            val storage = app.storage
            if (storage != null) {
                Field("App (APK + code)", formatBytes(storage.appBytes))
                Field("Data (includes cache)", formatBytes(storage.dataBytes))
                Field("Cache", formatBytes(storage.cacheBytes))
            } else {
                Field("APK files", formatBytes(app.apkBytes))
            }

            Text("Read-only system paths under /data/app", style = MaterialTheme.typography.titleSmall)
            CopyPath(app.sourceDir, viewModel)
            app.splitDirs.forEach { CopyPath(it, viewModel) }

            Text("Signing certificate SHA-256", style = MaterialTheme.typography.titleSmall)
            val signers = details?.signers
            if (signers == null) Text("Reading…") else signers.forEach { CopyPath(it, viewModel, "Copy") }

            var showContents by rememberSaveable(app.packageName) { mutableStateOf(false) }
            TextButton(onClick = { showContents = !showContents }) {
                Text(if (showContents) "Hide APK details" else "Show manifest and splits")
            }
            if (showContents) {
                val files = remember(app.sourceDir, app.splitDirs) { (listOf(app.sourceDir) + app.splitDirs).map { File(it) } }
                InspectionSection(files, true, state, viewModel)
            }

            val permissions = details?.permissions.orEmpty()
            TextButton(onClick = { showPermissions = !showPermissions }) {
                Text("${if (showPermissions) "Hide" else "Show"} requested permissions (${permissions.size})")
            }
            if (showPermissions) SelectionContainer {
                Text(permissions.joinToString("\n"), style = mono())
            }
        }
    }
}

@Composable
fun Field(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = mono(MaterialTheme.typography.bodyMedium))
    }
}

@Composable
fun CopyPath(text: String, viewModel: MainViewModel, action: String = "Copy path") {
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    InfoCard {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp)) {
            Text(text, style = mono())
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(text))
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                viewModel.notify("Copied")
            }) { Text(action) }
        }
    }
}
