package com.dyary.inspector.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

// The core icon set has no folder or document, and these two do not justify the extended library.

private fun icon(name: String, outline: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        path(fill = SolidColor(Color.Black), pathBuilder = outline)
    }.build()

val FolderIcon: ImageVector = icon("Folder") {
    moveTo(10f, 4f)
    lineTo(4f, 4f)
    curveTo(2.9f, 4f, 2f, 4.9f, 2f, 6f)
    lineTo(2f, 18f)
    curveTo(2f, 19.1f, 2.9f, 20f, 4f, 20f)
    lineTo(20f, 20f)
    curveTo(21.1f, 20f, 22f, 19.1f, 22f, 18f)
    lineTo(22f, 8f)
    curveTo(22f, 6.9f, 21.1f, 6f, 20f, 6f)
    lineTo(12f, 6f)
    close()
}

val DocumentIcon: ImageVector = icon("Document") {
    moveTo(6f, 2f)
    curveTo(4.9f, 2f, 4f, 2.9f, 4f, 4f)
    lineTo(4f, 20f)
    curveTo(4f, 21.1f, 4.9f, 22f, 6f, 22f)
    lineTo(18f, 22f)
    curveTo(19.1f, 22f, 20f, 21.1f, 20f, 20f)
    lineTo(20f, 8f)
    lineTo(14f, 2f)
    close()
    moveTo(13f, 9f)
    lineTo(13f, 3.5f)
    lineTo(18.5f, 9f)
    close()
}
