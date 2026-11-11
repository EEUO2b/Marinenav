package com.figo.marinenav

import android.content.Context
import org.osmdroid.util.GeoPoint
import java.io.File

/** Une trace GPX sauvegardée, telle que listée dans le menu Traces. */
data class SavedTrack(val file: File, val name: String, val pointCount: Int, val distanceNm: Double)

/**
 * Liste, renomme et supprime les traces GPX écrites par [GpxWriter] dans le dossier "tracks".
 * Comme pour [ChartStore] et [RouteStore], le nom de fichier fait office de nom affiché :
 * renommer une trace revient à renommer son fichier .gpx sur le disque.
 */
object TrackStore {
    private val LAT_LON_REGEX = Regex("""lat="(-?[0-9.]+)"\s+lon="(-?[0-9.]+)"""")

    private fun dir(context: Context): File = File(context.filesDir, "tracks").apply { mkdirs() }

    fun list(context: Context): List<SavedTrack> =
        dir(context).listFiles { f -> f.isFile && f.extension.equals("gpx", ignoreCase = true) }
            ?.sortedByDescending { it.lastModified() }
            ?.map { file ->
                val points = points(file)
                SavedTrack(file, file.nameWithoutExtension, points.size, totalDistanceNm(points))
            }
            ?: emptyList()

    /** Relit les points d'une trace depuis son fichier GPX, pour l'afficher sur la carte. */
    fun points(file: File): List<GeoPoint> = try {
        LAT_LON_REGEX.findAll(file.readText()).map {
            GeoPoint(it.groupValues[1].toDouble(), it.groupValues[2].toDouble())
        }.toList()
    } catch (e: Exception) {
        emptyList()
    }

    /**
     * Renomme une trace (renomme son fichier .gpx). Si une trace du nom demandé existe déjà,
     * un suffixe " (2)", " (3)"... est ajouté, comme pour l'ajout d'une nouvelle carte.
     */
    fun rename(context: Context, track: SavedTrack, newName: String): File? {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return null
        val safe = trimmed.replace(Regex("""[/\\:*?"<>|]"""), "_")
        var dest = File(dir(context), "$safe.gpx")
        if (dest.path == track.file.path) return track.file
        if (dest.exists()) {
            var n = 2
            while (dest.exists()) {
                dest = File(dir(context), "$safe ($n).gpx")
                n++
            }
        }
        return if (track.file.renameTo(dest)) dest else null
    }

    fun delete(track: SavedTrack): Boolean = try {
        track.file.delete()
    } catch (e: Exception) {
        false
    }

    /**
     * Enregistre une trace importée d'un fichier GPX sous le nom demandé (même nom = mise à jour).
     * Renvoie le fichier écrit, ou null si la trace fait moins de 2 points.
     */
    fun save(context: Context, name: String, points: List<GpxTrackPoint>): File? =
        GpxWriter.save(context, name, points)

    private fun totalDistanceNm(points: List<GeoPoint>): Double {
        var total = 0.0
        for (i in 1 until points.size) {
            total += points[i - 1].distanceToAsDouble(points[i]) / 1852.0
        }
        return total
    }
}
