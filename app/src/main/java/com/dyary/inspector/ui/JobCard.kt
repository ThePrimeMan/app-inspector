package com.dyary.inspector.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dyary.inspector.data.JobState

/** Extraction progress and the error queue. Draws nothing when there is nothing to report. */
@Composable
fun JobCard(job: JobState, onCancel: () -> Unit, onRetry: () -> Unit, onClear: () -> Unit) {
    if (!job.running && job.failures.isEmpty() && job.summary == null) return
    InfoCard {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (job.running) {
                Text(job.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                Text(job.phase + if (job.queued > 0) " · ${job.queued} waiting" else "",
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = mono())
                val fraction = job.fraction
                if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = onCancel) { Text("Cancel") }
            } else {
                job.summary?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
            if (job.failures.isNotEmpty()) {
                Text("${job.failures.size} failed", color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.titleSmall)
                Column(Modifier.heightIn(max = 120.dp).verticalScroll(rememberScrollState())) {
                    job.failures.forEach {
                        Text("${it.id.substringAfter(':')}\n${it.message}", style = mono())
                    }
                }
                Row {
                    TextButton(onClick = onRetry, enabled = !job.running) { Text("Re-scan failed items only") }
                    TextButton(onClick = onClear, enabled = !job.running) { Text("Clear") }
                }
            }
        }
    }
}
