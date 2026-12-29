package com.dyary.inspector.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dyary.inspector.MainViewModel
import com.dyary.inspector.UiState
import com.dyary.inspector.core.formatBytes

@Composable
fun InspectorRoot(viewModel: MainViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }
    val haptics = LocalHapticFeedback.current
    val tabState = rememberSaveableStateHolder()
    val job by viewModel.jobs.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

    // Asked when first needed; extraction runs either way.
    LaunchedEffect(job.running) {
        if (job.running && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    LaunchedEffect(Unit) {
        viewModel.messages.collect {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            snackbar.showSnackbar(it)
        }
    }

    InspectorTheme(state.theme) {
        CompositionLocalProvider(LocalSnackbar provides snackbar) {
        val folderState by viewModel.folders.state.collectAsStateWithLifecycle()
        Box {
        // Landscape and split screen: the header shrinks so the lists keep their room.
        val compact = LocalConfiguration.current.screenHeightDp < 520
        Scaffold(
            contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
            snackbarHost = { SnackbarHost(snackbar) },
            bottomBar = {
                PillBar(tab) {
                    if (it != tab) {
                        viewModel.select(emptySet())
                        viewModel.folders.clearSelection()
                        tab = it
                    }
                }
            },
        ) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Dashboard(state, compact, viewModel::cycleTheme, { viewModel.purgeCache() }, !job.running) {
                    viewModel.exportDiagnostics()
                }
                Box(if (compact) Modifier.heightIn(max = 110.dp).verticalScroll(rememberScrollState()) else Modifier) {
                    JobCard(job, viewModel::cancelExtraction, viewModel::retryFailed, viewModel::clearFailures)
                }
                if (state.exporting) LinearProgressIndicator(Modifier.fillMaxWidth())
                AnimatedContent(
                    targetState = tab,
                    transitionSpec = { fadeIn() togetherWith fadeOut() },
                    label = "tabs",
                ) { current ->
                    tabState.SaveableStateProvider(current) {
                        when (current) {
                            0 -> AppsScreen(state, viewModel)
                            1 -> FilesScreen(state, viewModel)
                            else -> FoldersScreen(state, viewModel)
                        }
                    }
                }
            }
        }
        // Over everything, so the editor has the whole screen.
        folderState.editor?.let { TextEditorScreen(it, viewModel.folders) }
        }
        }
    }
}

@Composable
private fun Dashboard(
    state: UiState,
    compact: Boolean,
    onTheme: () -> Unit,
    onPurge: () -> Unit,
    canPurge: Boolean,
    onDiagnostics: () -> Unit,
) {
    val stats = state.stats
    InfoCard {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            if (compact) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDiagnostics, enabled = !state.exporting) { Text("Export diagnostics") }
                    TextButton(onClick = onPurge, enabled = canPurge) { Text("Purge · ${formatBytes(state.cacheBytes)}") }
                    TextButton(onClick = onTheme) { Text("Theme: ${state.theme.label}") }
                }
                return@Column
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Device", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onPurge, enabled = canPurge) { Text("Purge · ${formatBytes(state.cacheBytes)}") }
                TextButton(onClick = onTheme) { Text("Theme: ${state.theme.label}") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Meter("RAM free", stats.ramAvailable, stats.ramTotal, Modifier.weight(1f))
                Meter("Storage free", stats.diskFree, stats.diskTotal, Modifier.weight(1f))
            }
            Text(
                "Live per-app RAM (RSS) is not available to apps without ADB.",
                Modifier.padding(top = 6.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onDiagnostics, enabled = !state.exporting) { Text("Export diagnostics") }
        }
    }
}

@Composable
private fun Meter(title: String, free: Long, total: Long, modifier: Modifier) {
    val used by animateFloatAsState(if (total > 0) 1f - free.toFloat() / total else 0f, label = "meter")
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.labelMedium)
        LinearProgressIndicator(progress = { used }, modifier = Modifier.fillMaxWidth())
        Text("${formatBytes(free)} / ${formatBytes(total)}", style = mono(MaterialTheme.typography.labelSmall))
    }
}

@Composable
private fun PillBar(selected: Int, onSelect: (Int) -> Unit) {
    val insets = WindowInsets.navigationBars.union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
    Box(Modifier.fillMaxWidth().windowInsetsPadding(insets).padding(8.dp), contentAlignment = Alignment.Center) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
            shadowElevation = 6.dp,
        ) {
            Row(Modifier.padding(6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // Each view has its own accent so the two kinds of removal never look alike.
                PillItem("Apps", Icons.Default.Home, selected == 0, MaterialTheme.colorScheme.primaryContainer) { onSelect(0) }
                PillItem("Files", Icons.AutoMirrored.Filled.List, selected == 1, MaterialTheme.colorScheme.tertiaryContainer) { onSelect(1) }
                PillItem("Folders", FolderIcon, selected == 2, MaterialTheme.colorScheme.secondaryContainer) { onSelect(2) }
            }
        }
    }
}

@Composable
private fun PillItem(label: String, icon: ImageVector, selected: Boolean, accent: Color, onClick: () -> Unit) {
    val color by animateColorAsState(if (selected) accent else Color.Transparent, label = "pill")
    Surface(onClick = onClick, shape = CircleShape, color = color) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null)
            Text(label, maxLines = 1, style = MaterialTheme.typography.labelLarge)
        }
    }
}
