package com.dyary.inspector.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dyary.inspector.MainViewModel
import com.dyary.inspector.UiState
import com.dyary.inspector.core.DiffStatus
import com.dyary.inspector.core.InstalledIdentity
import com.dyary.inspector.core.PackageFile
import com.dyary.inspector.core.diffStatus
import com.dyary.inspector.data.Inspection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun DiffBadge(status: DiffStatus) {
    val colors = MaterialTheme.colorScheme
    val (background, text) = when (status) {
        DiffStatus.INSTALLED -> colors.secondaryContainer to colors.onSecondaryContainer
        DiffStatus.NEWER -> colors.primaryContainer to colors.onPrimaryContainer
        DiffStatus.OLDER -> colors.surfaceContainerHighest to colors.onSurfaceVariant
        DiffStatus.SIGNATURE_MISMATCH -> colors.errorContainer to colors.onErrorContainer
    }
    Surface(shape = RoundedCornerShape(8.dp), color = background) {
        Text(status.label, Modifier.padding(horizontal = 8.dp, vertical = 2.dp), color = text,
            style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * What is inside a file, compared with the installed apps. With [automatic] false,
 * unpacking a bundle waits for a tap.
 */
@Composable
fun InspectionSection(files: List<File>, automatic: Boolean, state: UiState, viewModel: MainViewModel) {
    var requested by rememberSaveable(files.joinToString { it.path }) { mutableStateOf(false) }
    if (!automatic && !requested) {
        OutlinedButton(onClick = { requested = true }, modifier = Modifier.fillMaxWidth()) { Text("Inspect contents") }
        return
    }
    val inspection by produceState<Inspection?>(null, files) { value = viewModel.inspector.inspect(files) }
    val result = inspection
    if (result == null) {
        Text("Inspecting…")
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    result.errors.forEach { Text(it, color = MaterialTheme.colorScheme.error, style = mono()) }
    result.packages.forEach { PackageCard(it, state, viewModel) }
}

private const val MANIFEST_PAGE = 600

private class Lookup(val installed: InstalledIdentity?)

@Composable
private fun PackageCard(file: PackageFile, state: UiState, viewModel: MainViewModel) {
    // Keyed on the app list, so the badge follows installs and removals.
    val lookup by produceState<Lookup?>(null, file.packageName, state.apps) {
        value = withContext(Dispatchers.IO) { Lookup(viewModel.appRepo.installedIdentity(file.packageName)) }
    }
    var showManifest by rememberSaveable(file.packageName, file.versionCode) { mutableStateOf(false) }
    InfoCard {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiddleEllipsisText(file.packageName, Modifier.weight(1f), MaterialTheme.typography.titleSmall)
                diffStatus(file, lookup?.installed)?.let { DiffBadge(it) }
            }
            Text("File: ${file.versionName ?: "—"} (${file.versionCode})", style = mono())
            lookup?.let {
                val installed = it.installed
                Text(
                    if (installed == null) "Not installed"
                    else "Installed: ${installed.versionName ?: "—"} (${installed.versionCode})",
                    style = mono(),
                )
            }
            file.manifest?.let { Text("minSdk ${it.minSdk} · targetSdk ${it.targetSdk}", style = mono()) }
            Text("ABI: ${file.abis.joinToString().ifEmpty { "no native code" }}", style = mono())
            if (file.splits.isNotEmpty()) {
                Text("Splits: ${file.splits.joinToString { it.name + if (it.feature) " (feature)" else "" }}", style = mono())
            }
            val signers = file.signers
            if (signers == null) {
                Text("Signature not readable or missing", color = MaterialTheme.colorScheme.error, style = mono())
            } else {
                signers.current.forEach { CopyPath(it, viewModel, "Copy SHA-256 (${signers.scheme})") }
            }
            file.problems.forEach { Text(it, color = MaterialTheme.colorScheme.error, style = mono()) }
            file.manifest?.let { manifest ->
                TextButton(onClick = { showManifest = !showManifest }) {
                    Text(if (showManifest) "Hide manifest" else "Show manifest")
                }
                if (showManifest) {
                    val lines = remember(manifest) { manifest.describe().lines() }
                    // Paged: a very large manifest laid out at once can freeze or crash the sheet.
                    var limit by remember(manifest) { mutableStateOf(MANIFEST_PAGE) }
                    SelectionContainer {
                        // Chunked: one huge Text stalls the screen.
                        Column { lines.take(limit).chunked(60).forEach { Text(it.joinToString("\n"), style = mono()) } }
                    }
                    if (lines.size > limit) {
                        TextButton(onClick = { limit += MANIFEST_PAGE }) { Text("Show more (${lines.size - limit} lines left)") }
                    }
                }
            }
        }
    }
}
