package com.figo.marinenav

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Capte tout plantage non gere de l application, l ecrit dans un fichier et le montre
 * au lancement suivant. Permet de connaitre la cause exacte d un crash meme sans adb.
 */
object CrashReporter {

    private const val FILE_NAME = "last_crash.txt"

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val file = File(appContext.filesDir, FILE_NAME)
                val header = buildString {
                    appendLine("=== Plantage ===")
                    appendLine("Date : " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                    appendLine("Android : " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")")
                    appendLine("Modele : " + Build.MANUFACTURER + " " + Build.MODEL)
                    try {
                        @Suppress("DEPRECATION")
                        val info: PackageInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
                        appendLine("Application : " + info.versionName)
                    } catch (_: Exception) {
                    }
                    appendLine("Thread : " + thread.name)
                    appendLine()
                    appendLine(android.util.Log.getStackTraceString(throwable))
                }
                file.writeText(header)
            } catch (_: Exception) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** Affiche le rapport du plantage precedent (une seule fois), avec un bouton Copier. */
    fun showLastCrashOnce(activity: Activity) {
        val file = File(activity.filesDir, FILE_NAME)
        if (!file.exists()) return
        val report = runCatching { file.readText() }.getOrNull()
        file.delete()
        if (report.isNullOrBlank()) return
        AlertDialog.Builder(activity)
            .setTitle(R.string.crash_report_title)
            .setMessage(report)
            .setPositiveButton(R.string.crash_report_copy) { _, _ ->
                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("crash", report))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
