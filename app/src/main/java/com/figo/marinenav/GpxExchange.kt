package com.figo.marinenav

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Un point GPX (waypoint ou point de route), en degrés décimaux. */
data class GpxPoint(val lat: Double, val lon: Double, val name: String)

/** Une route GPX : nom + suite de points nommés. */
data class GpxRoute(val name: String, val points: List<GpxPoint>)

/** Contenu d'un fichier GPX : waypoints et routes (les traces <trk> sont ignorées). */
data class GpxData(val waypoints: List<GpxPoint>, val routes: List<GpxRoute>)

/**
 * Échange de waypoints et de routes entre deux installations de l'appli (MarineNav / Marinavbeta,
 * téléphone / tablette) via un fichier GPX standard : l'export passe par le sélecteur de fichiers
 * (SAF, "créer un document") et l'import par "ouvrir un document", donc par n'importe quel
 * emplacement partagé (Téléchargements, carte SD, cloud, USB) — sans compte ni réseau.
 *
 * Pur Kotlin (aucune dépendance Android) pour être testable en unit test comme Nmea.kt.
 * Le parseur est volontairement simple (expressions régulières sur les balises <wpt>, <rte> et
 * <rtept>) : il relit les fichiers écrits ici et les GPX usuels produits par d'autres applis.
 */
object GpxExchange {

    /** Nom de fichier proposé à l'export, ex. marinenav_20260511_143022.gpx. */
    fun fileName(date: Date = Date()): String =
        "marinenav_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(date) + ".gpx"

    // --- Écriture ---

    fun build(waypoints: List<GpxPoint>, routes: List<GpxRoute>): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"MarineNav\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        for (w in waypoints) {
            sb.append("<wpt lat=\"${fmt(w.lat)}\" lon=\"${fmt(w.lon)}\">")
            if (w.name.isNotEmpty()) sb.append("<name>${escape(w.name)}</name>")
            sb.append("</wpt>\n")
        }
        for (r in routes) {
            sb.append("<rte>\n")
            if (r.name.isNotEmpty()) sb.append("<name>${escape(r.name)}</name>\n")
            for (p in r.points) {
                sb.append("<rtept lat=\"${fmt(p.lat)}\" lon=\"${fmt(p.lon)}\">")
                if (p.name.isNotEmpty()) sb.append("<name>${escape(p.name)}</name>")
                sb.append("</rtept>\n")
            }
            sb.append("</rte>\n")
        }
        sb.append("</gpx>\n")
        return sb.toString()
    }

    // --- Lecture ---

    // Balise auto-fermante en PREMIER dans l'alternative : sinon `<wpt .../>` suivi d'un
    // `<wpt ...>...</wpt>` plus loin serait avalé par la 1re alternative (qui chercherait
    // un `</wpt>` au-delà de la balise auto-fermante).
    private val WPT_BLOCK = Regex("<wpt\\b[^>]*/>|<wpt\\b[^>]*>.*?</wpt>", RegexOption.DOT_MATCHES_ALL)
    private val RTE_BLOCK = Regex("<rte\\b[^>]*>.*?</rte>", RegexOption.DOT_MATCHES_ALL)
    private val RTEPT_BLOCK = Regex("<rtept\\b[^>]*/>|<rtept\\b[^>]*>.*?</rtept>", RegexOption.DOT_MATCHES_ALL)

    fun parse(xml: String): GpxData {
        val waypoints = mutableListOf<GpxPoint>()
        for (m in WPT_BLOCK.findAll(xml)) {
            val (lat, lon) = pointFromTag(m.value, "wpt") ?: continue
            val name = childText(m.value, "name").ifEmpty { "WP ${waypoints.size + 1}" }
            waypoints.add(GpxPoint(lat, lon, name))
        }
        val routes = mutableListOf<GpxRoute>()
        for (m in RTE_BLOCK.findAll(xml)) {
            val block = m.value
            val points = mutableListOf<GpxPoint>()
            for (pm in RTEPT_BLOCK.findAll(block)) {
                val (lat, lon) = pointFromTag(pm.value, "rtept") ?: continue
                val name = childText(pm.value, "name").ifEmpty { "Waypoint ${points.size + 1}" }
                points.add(GpxPoint(lat, lon, name))
            }
            // Une route n'a de sens qu'avec au moins 2 points (comme à l'enregistrement).
            if (points.size >= 2) {
                // Le <name> de la route est celui qui précède le premier <rtept>.
                val head = block.indexOf("<rtept").let { if (it >= 0) block.substring(0, it) else block }
                val name = childText(head, "name").ifEmpty { "Route ${routes.size + 1}" }
                routes.add(GpxRoute(name, points))
            }
        }
        return GpxData(waypoints, routes)
    }

    /** Lat/lon lus dans la balise ouvrante <tag ...>, ou null si absents ou hors limites. */
    private fun pointFromTag(block: String, tag: String): Pair<Double, Double>? {
        val open = Regex("<$tag\\b([^>]*)>").find(block) ?: return null
        val attrs = open.groupValues[1]
        val lat = attr(attrs, "lat")?.toDoubleOrNull() ?: return null
        val lon = attr(attrs, "lon")?.toDoubleOrNull() ?: return null
        if (lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) return null
        return lat to lon
    }

    private fun attr(attrs: String, key: String): String? =
        Regex("$key\\s*=\\s*\"([^\"]*)\"|$key\\s*=\\s*'([^']*)'")
            .find(attrs)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }

    /** Texte du premier élément <tag>...</tag> du bloc, décodé (entités XML + CDATA). */
    private fun childText(block: String, tag: String): String {
        val m = Regex("<$tag\\b[^>]*>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL).find(block) ?: return ""
        var t = m.groupValues[1].trim()
        if (t.startsWith("<![CDATA[") && t.endsWith("]]>")) {
            t = t.removePrefix("<![CDATA[").removeSuffix("]]>").trim()
        }
        return unescape(t)
    }

    private fun fmt(v: Double): String = String.format(Locale.US, "%.6f", v)

    private fun escape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun unescape(s: String): String {
        var out = Regex("&#(x[0-9a-fA-F]+|[0-9]+);").replace(s) { m ->
            val v = m.groupValues[1]
            val code = if (v[0] == 'x' || v[0] == 'X') v.substring(1).toInt(16) else v.toInt()
            if (code in 1..0x10FFFF) code.toChar().toString() else m.value
        }
        out = out.replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
        return out
    }
}
