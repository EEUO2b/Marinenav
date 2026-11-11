package com.figo.marinenav

import android.content.Context
import org.osmdroid.util.GeoPoint
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Un point de trace horodaté. */
data class TrackPoint(val point: GeoPoint, val timeMillis: Long)

/**
 * Écrit une trace au format GPX standard, dans le dossier "tracks" de l'appli.
 * Les fichiers restent dans le stockage privé du téléphone (récupérables via un gestionnaire de
 * fichiers relié à l'appli) — pas encore de liste des traces dans l'appli elle-même.
 */
object GpxWriter {
    /** Enregistre la trace en cours sous un nom horodaté (trace_yyyyMMdd_HHmmss.gpx). */
    fun save(context: Context, points: List<TrackPoint>): File? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return save(
            context,
            "trace_$stamp",
            points.map { GpxTrackPoint(it.point.latitude, it.point.longitude, it.timeMillis) }
        )
    }

    /**
     * Écrit une trace sous le nom demandé (import GPX) : "tracks/<nom>.gpx". Un nom déjà existant
     * est écrasé : même nom = mise à jour, comme pour les waypoints et les routes.
     */
    fun save(context: Context, name: String, points: List<GpxTrackPoint>): File? {
        if (points.size < 2) return null
        val dir = File(context.filesDir, "tracks").apply { mkdirs() }
        val displayName = name.trim().ifEmpty { "trace" }
        val safe = displayName.replace(Regex("""[/\\:*?"<>|]"""), "_")
        val file = File(dir, "$safe.gpx")
        return try {
            file.writeText(GpxExchange.build(tracks = listOf(GpxTrack(displayName, points))))
            file
        } catch (e: Exception) {
            null
        }
    }
}
