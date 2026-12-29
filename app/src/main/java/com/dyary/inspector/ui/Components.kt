package com.dyary.inspector.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.dyary.inspector.core.SortMode
import java.text.DateFormat
import java.util.Date

val CardShape = RoundedCornerShape(20.dp)

val LocalSnackbar = staticCompositionLocalOf { SnackbarHostState() }

/** Scrolling sheet content with its own snackbar host, because a sheet covers the screen's one. */
@Composable
fun SheetBody(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())
                .animateContentSize().padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
        SnackbarHost(LocalSnackbar.current)
    }
}

@Composable
fun mono(style: TextStyle = MaterialTheme.typography.bodySmall): TextStyle =
    style.copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum")

fun formatDate(time: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time))

/**
 * One line that keeps the start and the end of [text], so a long name never wraps mid-word
 * and its extension stays visible. Screen readers still get the whole text.
 */
@Composable
fun MiddleEllipsisText(text: String, modifier: Modifier = Modifier, style: TextStyle = LocalTextStyle.current) {
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier) {
        val width = constraints.maxWidth
        val shown = remember(text, style, width, measurer) {
            fun fits(candidate: String) =
                measurer.measure(candidate, style, softWrap = false, maxLines = 1).size.width <= width
            // A single line never needs more than this, and measuring very long text is slow.
            if (text.length <= 300 && fits(text)) text else {
                var low = 0
                var high = minOf(text.length - 1, 300)
                while (low < high) {
                    val middle = (low + high + 1) / 2
                    if (fits(shortened(text, middle))) low = middle else high = middle - 1
                }
                shortened(text, low)
            }
        }
        Text(
            shown,
            Modifier.clearAndSetSemantics { contentDescription = text },
            style = style,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
        )
    }
}

private fun shortened(text: String, keep: Int): String {
    var head = (keep + 1) / 2
    var tail = text.length - keep / 2
    // Never cut a surrogate pair in half.
    if (head > 0 && text[head - 1].isHighSurrogate()) head--
    if (tail < text.length && text[tail].isLowSurrogate()) tail++
    return text.substring(0, head) + "…" + text.substring(tail)
}

/** The one card style used everywhere: tonal container with a hairline outline. */
@Composable
fun InfoCard(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = CardShape,
        color = if (highlighted) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)),
        content = content,
    )
}

@Composable
fun Chip(text: String, emphasis: Boolean = false) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (emphasis) MaterialTheme.colorScheme.tertiaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
fun SearchAndSort(query: String, onQuery: (String) -> Unit, sort: SortMode, onSort: (SortMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = onQuery,
            modifier = Modifier.weight(1f),
            singleLine = true,
            shape = CardShape,
            placeholder = { Text("Search") },
            leadingIcon = { Icon(Icons.Default.Search, null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQuery("") }) { Icon(Icons.Default.Close, "Clear search") }
                }
            },
        )
        Box {
            TextButton(onClick = { open = true }) {
                Text(sort.label)
                Icon(Icons.Default.ArrowDropDown, "Sort")
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                SortMode.entries.forEach {
                    DropdownMenuItem(text = { Text(it.label) }, onClick = { onSort(it); open = false })
                }
            }
        }
    }
}

@Composable
fun ChipRow(content: @Composable () -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

@Composable
fun EmptyState(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(vertical = 32.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

/** Skeleton rows shown while packages or storage are being read. */
@Composable
fun ShimmerList() {
    val alpha by rememberInfiniteTransition(label = "shimmer").animateFloat(
        initialValue = 0.25f,
        targetValue = 0.75f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "alpha",
    )
    val bar = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = alpha)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        repeat(6) {
            InfoCard {
                Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(bar))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.fillMaxWidth(0.6f).height(14.dp).clip(CardShape).background(bar))
                        Box(Modifier.fillMaxWidth(0.9f).height(12.dp).clip(CardShape).background(bar))
                    }
                }
            }
        }
    }
}

@Composable
fun Banner(text: String, action: String, onClick: () -> Unit) {
    InfoCard(highlighted = true) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onClick) { Text(action) }
        }
    }
}

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = { onConfirm(); onDismiss() }) {
                Text(confirm, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
