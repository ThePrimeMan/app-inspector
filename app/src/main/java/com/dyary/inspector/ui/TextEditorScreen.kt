package com.dyary.inspector.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.dyary.inspector.EditorState
import com.dyary.inspector.FolderController
import java.io.File

/** Full-screen viewer and editor for text and config files. */
@Composable
fun TextEditorScreen(editor: EditorState, folders: FolderController) {
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    fun close() {
        if (editor.dirty) confirmDiscard = true else folders.closeEditor()
    }
    BackHandler { close() }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Row(Modifier.padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { close() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close") }
                MiddleEllipsisText(
                    (if (editor.dirty) "• " else "") + File(editor.path).name,
                    Modifier.weight(1f),
                    MaterialTheme.typography.titleMedium,
                )
                if (editor.document?.editable == true) {
                    TextButton(onClick = { folders.save() }, enabled = editor.dirty && !editor.saving) {
                        Text(if (editor.saving) "Saving…" else "Save")
                    }
                }
            }
            val document = editor.document
            if (document == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                document.readOnlyReason?.let {
                    Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary)
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (document.editable) Editor(editor, folders) else Viewer(document.text)
                }
            }
            SnackbarHost(LocalSnackbar.current)
        }
    }

    if (confirmDiscard) {
        ConfirmDialog(
            title = "Discard changes?",
            text = "Your edits have not been saved.",
            confirm = "Discard",
            onConfirm = folders::closeEditor,
            onDismiss = { confirmDiscard = false },
        )
    }
    if (editor.conflict) {
        ConfirmDialog(
            title = "File changed",
            text = "Another app changed this file since you opened it. Replace it with your version?",
            confirm = "Overwrite",
            onConfirm = { folders.save(force = true) },
            onDismiss = folders::dismissConflict,
        )
    }
}

@Composable
private fun Editor(editor: EditorState, folders: FolderController) {
    var value by remember(editor.path) { mutableStateOf(TextFieldValue(editor.draft)) }
    BasicTextField(
        value = value,
        onValueChange = {
            value = it
            folders.setDraft(it.text)
        },
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
        textStyle = mono().copy(color = MaterialTheme.colorScheme.onBackground),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        // Autocorrect would quietly damage config files.
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Text,
        ),
    )
}

/** Lazy, because one huge Text stalls the screen. */
@Composable
private fun Viewer(text: String) {
    val lines = remember(text) {
        text.lineSequence().flatMap { if (it.isEmpty()) sequenceOf("") else it.chunked(2000).asSequence() }.toList()
    }
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            items(lines) { Text(it, style = mono()) }
        }
    }
}
