package com.figo.marinenav

import org.osmdroid.util.GeoPoint
import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Construit les phrases NMEA RMB (informations de navigation vers le waypoint courant) que le mode
 * Track du pilote ST2000 attend du « traceur ». MainActivity l'appelle toutes les ~2 s pendant que
 * le mode navigation est actif : le pilote reçoit ainsi le waypoint visé, le relèvement vrai, la
 * distance et l'écart de route (XTE), et tient la route avec son propre track natif.
 */
object NavSender {

    /** Rayon terrestre moyen, en milles nautiques. */
    private const val EARTH_RADIUS_NM = 3440.065

    /**
     * Phrase RMB complète (checksum inclus) : statut, XTE et sens de correction, identifiants des
     * waypoints de départ et d'arrivée, position du waypoint visé, distance et relèvement vrais,
     * vitesse d'approche, indicateur d'arrivée.
     */
    fun rmb(
        from: GeoPoint,
        legOrigin: GeoPoint,
        originId: String,
        destId: String,
        target: GeoPoint,
        sogKn: Double?,
        arrived: Boolean,
    ): String {
        // > 0 : bateau à droite de la ligne de route -> il faut corriger à babord (L).
        val xte = crossTrackNm(from, legOrigin, target)
        val steer = if (xte >= 0) "L" else "R"
        val fields = listOf(
            "GPRMB",
            "A",
            String.format(Locale.US, "%.2f", abs(xte)),
            steer,
            originId,
            destId,
            latMinutes(target.latitude),
            if (target.latitude >= 0) "N" else "S",
            lonMinutes(target.longitude),
            if (target.longitude >= 0) "E" else "W",
            String.format(Locale.US, "%.2f", distanceNm(from, target)),
            String.format(Locale.US, "%.0f", initialBearingDeg(from, target)),
            if (sogKn != null && sogKn.isFinite()) String.format(Locale.US, "%.1f", sogKn) else "",
            if (arrived) "A" else "V",
            // Indicateur de mode NMEA 2.3 (A = autonome) : champ supplémentaire attendu par les
            // pilotes Raymarine — sans lui, le mode Track peut refuser ou mal interpréter la phrase.
            "A",
        )
        return sentence(fields)
    }

    /** Phrase RMB « void » : envoyée une fois à l'arrêt de la navigation — plus de route à suivre. */
    fun rmbVoid(): String = sentence(
        listOf("GPRMB", "V", "", "", "", "", "", "", "", "", "", "", "V", "N")
    )

    /** Assemble une phrase NMEA 0183 : $ + champs séparés par des virgules + *checksum. */
    private fun sentence(fields: List<String>): String {
        val body = fields.joinToString(",")
        return "$" + body + "*" + String.format("%02X", SeaTalkCodec.checksum(body))
    }

    /** Latitude au format NMEA : DDMM.mmm (deux chiffres de degrés). */
    private fun latMinutes(lat: Double): String {
        val a = abs(lat)
        return String.format(Locale.US, "%02d%06.3f", a.toInt(), (a - a.toInt()) * 60.0)
    }

    /** Longitude au format NMEA : DDDMM.mmm (trois chiffres de degrés). */
    private fun lonMinutes(lon: Double): String {
        val a = abs(lon)
        return String.format(Locale.US, "%03d%06.3f", a.toInt(), (a - a.toInt()) * 60.0)
    }

    /** Distance orthodromique en milles nautiques (formule de l'haversine). */
    private fun distanceNm(a: GeoPoint, b: GeoPoint): Double {
        val lat1 = Math.toRadians(a.latitude)
        val lat2 = Math.toRadians(b.latitude)
        val dLat = lat2 - lat1
        val dLon = Math.toRadians(b.longitude - a.longitude)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_RADIUS_NM * asin(sqrt(h))
    }

    /** Relèvement initial vrai de [a] vers [b], en degrés [0, 360[. */
    private fun initialBearingDeg(a: GeoPoint, b: GeoPoint): Double {
        val lat1 = Math.toRadians(a.latitude)
        val lat2 = Math.toRadians(b.latitude)
        val dLon = Math.toRadians(b.longitude - a.longitude)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /**
     * Écart latéral signé du bateau par rapport à la ligne de route [legOrigin] -> [target], en
     * milles : positif = bateau à droite de la ligne (il faut corriger à babord).
     */
    private fun crossTrackNm(boat: GeoPoint, legOrigin: GeoPoint, target: GeoPoint): Double {
        val angular = distanceNm(legOrigin, boat) / EARTH_RADIUS_NM
        if (angular < 1e-12) return 0.0
        val thetaBoat = Math.toRadians(initialBearingDeg(legOrigin, boat))
        val thetaRoute = Math.toRadians(initialBearingDeg(legOrigin, target))
        return asin(sin(angular) * sin(thetaBoat - thetaRoute)) * EARTH_RADIUS_NM
    }
}
