package com.figo.marinenav

import android.content.Context
import org.osmdroid.util.GeoPoint
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Un point de trace horodaté. */
data class TrackPoint(val point: GeoPoint, val timeMillis: Long)

/**
 * Écrit une trace enregistrée au format GPX standard, dans le dossier "tracks" de l'appli.
 * Les fichiers restent dans le stockage privé du téléphone (récupérables via un gestionnaire de
 * fichiers relié à l'appli) — pas encore de liste des traces dans l'appli elle-même.
 */
object GpxWriter {
    fun save(context: Context, points: List<TrackPoint>): File? {
        if (points.size < 2) return null
        val dir = File(context.filesDir, "tracks").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(dir, "trace_$stamp.gpx")

        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"MarineNav\">\n<trk><name>Trace $stamp</name><trkseg>\n")
        for (tp in points) {
            val timeStr = iso.format(Date(tp.timeMillis))
            sb.append(
                "<trkpt lat=\"${tp.point.latitude}\" lon=\"${tp.point.longitude}\">" +
                    "<time>$timeStr</time></trkpt>\n"
            )
        }
        sb.append("</trkseg></trk>\n</gpx>\n")
        file.writeText(sb.toString())
        return file
    }
}
