package com.dyary.inspector.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.dyary.inspector.core.isTextFileName
import java.io.File

/** Every file handed to another app goes through here, as a content:// URI, never file://. */

/** Share sheets fail with very large selections. */
private const val SHARE_LIMIT = 100

/** APKs, bundles and archives, including downloads renamed like "app.apk.1". */
private val ARCHIVE_NAME = Regex(".*\\.(apk|apks|xapk|apkm|zip)(\\.\\d+)?", RegexOption.IGNORE_CASE)

fun isArchiveName(name: String): Boolean = ARCHIVE_NAME.matches(name)

/** Null when FileProvider does not cover the path, such as a link leading outside shared storage. */
private fun Context.sharedUri(path: String): Uri? = try {
    FileProvider.getUriForFile(this, "$packageName.files", File(path))
} catch (e: IllegalArgumentException) {
    null
}

private fun mimeType(path: String): String {
    val extension = File(path).extension.lowercase()
    return when {
        extension == "apk" -> "application/vnd.android.package-archive"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: if (isTextFileName(path)) "text/plain" else "*/*"
    }
}

/** Hands the file to another app. */
fun Context.openFile(path: String, notify: (String) -> Unit, choose: Boolean = false) {
    val uri = sharedUri(path)
    if (uri == null) {
        notify("This file cannot be shared with other apps")
        return
    }
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeType(path))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    open(if (choose) Intent.createChooser(view, "Open with") else view, notify)
}

fun Context.share(paths: List<String>, notify: (String) -> Unit) {
    if (paths.isEmpty()) return
    if (paths.size > SHARE_LIMIT) {
        notify("Share at most $SHARE_LIMIT files at a time")
        return
    }
    val uris = ArrayList(paths.mapNotNull { sharedUri(it) })
    if (uris.size != paths.size) {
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
