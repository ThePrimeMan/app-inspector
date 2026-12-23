package com.dyary.inspector.data

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/** Installs the split APKs inside an .apks or .xapk bundle in one session. OBB files are not copied. */
object BundleInstaller {
    suspend fun install(context: Context, bundle: File) = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                ZipFile(bundle).use { zip ->
                    val apks = zip.entries().asSequence().filter { it.name.endsWith(".apk") }.toList()
                    if (apks.isEmpty()) throw IOException("No APKs inside this bundle")
                    apks.forEachIndexed { index, entry ->
                        session.openWrite("part$index.apk", 0, entry.size).use { output ->
                            zip.getInputStream(entry).use { it.copyTo(output) }
                            session.fsync(output)
                        }
                    }
                }
                val intent = Intent(context, InstallReceiver::class.java)
                val pending = PendingIntent.getBroadcast(
                    context, id, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS ->
                Toast.makeText(context, "Installed", Toast.LENGTH_SHORT).show()
            else -> Toast.makeText(
                context,
                "Install failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}",
                Toast.LENGTH_LONG,
            ).show()
        }
    }
}
