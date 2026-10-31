package com.figo.marinenav

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import java.io.File

/**
 * Emplacement et copie des fichiers de carte MBTiles, partagés entre l'écran principal et
 * l'écran des réglages. Plusieurs cartes peuvent être chargées en même temps (ex. une carte
 * détaillée d'un mouillage + une carte plus large qui couvre le reste de la zone) : elles sont
 * conservées dans un dossier dédié, chacune sous son propre nom de fichier.
 */
object ChartStore {
    private const val DIR_NAME = "charts"

    fun dir(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    /**
     * Toutes les cartes actuellement chargées, dans l'ordre de priorité choisi par
     * l'utilisateur (voir [AppPrefs.chartOrder]) : la 1ère de la liste est prioritaire à
     * l'affichage et pour le routage, les suivantes ne comblent que ses trous de couverture.
     * Les cartes jamais classées (ex. un ajout récent) arrivent en dernier, par ordre
     * alphabétique.
     */
    fun list(context: Context): List<File> {
        val byName = dir(context).listFiles { f -> f.isFile }?.associateBy { it.name } ?: emptyMap()
        val order = AppPrefs(context).chartOrder
        val ordered = order.mapNotNull { byName[it] }
        val remaining = byName.values.filter { it.name !in order }.sortedBy { it.name.lowercase() }
        return ordered + remaining
    }

    /** Déplace une carte d'un cran plus haut dans l'ordre de priorité (aucun effet si elle est déjà en tête). */
    fun moveUp(context: Context, file: File) {
        val current = list(context).map { it.name }.toMutableList()
        val i = current.indexOf(file.name)
        if (i > 0) {
            current[i] = current[i - 1].also { current[i - 1] = current[i] }
            AppPrefs(context).chartOrder = current
        }
    }

    /** Nom d'origine du fichier choisi par l'utilisateur, si on peut le lire ; sinon null. */
    private fun displayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Copie le fichier choisi par l'utilisateur dans le dossier des cartes, sous son nom
     * d'origine (en évitant d'écraser une carte du même nom déjà chargée). Renvoie le fichier
     * copié, ou null en cas d'échec.
     */
    fun addFrom(context: Context, uri: Uri): File? {
        val startedAt = android.os.SystemClock.uptimeMillis()
        val copied = try {
            val raw = displayName(context, uri)?.trim().takeUnless { it.isNullOrEmpty() } ?: "carte.mbtiles"
            val base = if (raw.endsWith(".mbtiles", ignoreCase = true)) raw else "$raw.mbtiles"
            var destFile = File(dir(context), base)
            if (destFile.exists()) {
                val stem = base.removeSuffix(".mbtiles")
                var n = 2
                while (destFile.exists()) {
                    destFile = File(dir(context), "$stem ($n).mbtiles")
                    n++
                }
            }
            context.contentResolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            } ?: return null
            // Nouvelle carte = priorité la plus basse par défaut (elle ne fera que combler les
            // trous des cartes déjà là), l'utilisateur peut la remonter avec moveUp().
            val prefs = AppPrefs(context)
            prefs.chartOrder = prefs.chartOrder + destFile.name
            destFile
        } catch (e: Exception) {
            null
        }
        if (copied != null) {
            val seconds = (android.os.SystemClock.uptimeMillis() - startedAt) / 1000
            if (seconds >= 1) {
                Toast.makeText(context, context.getString(R.string.chart_loading_copied_fmt, copied.name, seconds), Toast.LENGTH_SHORT).show()
            }
        }
        return copied
    }

    /** Supprime une carte chargée. Renvoie true si le fichier a bien été effacé. */
    fun remove(context: Context, file: File): Boolean {
        val ok = try {
            file.delete()
        } catch (e: Exception) {
            false
        }
        val prefs = AppPrefs(context)
        prefs.chartOrder = prefs.chartOrder.filter { it != file.name }
        return ok
    }
}
