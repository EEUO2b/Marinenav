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

    /** Écart de route pleine échelle de la visualisation « autoroute », en milles. */
    const val XTE_HIGHWAY_MAX_NM = 0.5

    /** XTE normalisé dans [-1, 1] pour la visualisation « autoroute » : +1 = pleine échelle à droite. */
    fun xteFraction(xteNm: Double, maxNm: Double = XTE_HIGHWAY_MAX_NM): Double =
        (xteNm / maxNm).coerceIn(-1.0, 1.0)

    /**
     * Vitesse de rapprochement (VMC) vers un waypoint, en nœuds : SOG × cos(COG − relèvement).
     * Négative si le bateau s'éloigne du waypoint ; null si la vitesse ou la route est inconnue.
     */
    fun closingSpeedKn(sogKn: Double?, cogDeg: Double?, bearingDeg: Double?): Double? {
        if (sogKn == null || cogDeg == null || bearingDeg == null) return null
        return sogKn * cos(Math.toRadians(bearingDeg - cogDeg))
    }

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
    fun distanceNm(a: GeoPoint, b: GeoPoint): Double =
        distanceNm(a.latitude, a.longitude, b.latitude, b.longitude)

    /** Distance orthodromique entre deux points en degrés décimaux, en milles nautiques. */
    fun distanceNm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val la1 = Math.toRadians(lat1)
        val la2 = Math.toRadians(lat2)
        val dLat = la2 - la1
        val dLon = Math.toRadians(lon2 - lon1)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(la1) * cos(la2) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_RADIUS_NM * asin(sqrt(h))
    }

    /** Relèvement initial vrai de [a] vers [b], en degrés [0, 360[. */
    fun initialBearingDeg(a: GeoPoint, b: GeoPoint): Double =
        initialBearingDeg(a.latitude, a.longitude, b.latitude, b.longitude)

    /** Relèvement initial vrai entre deux points en degrés décimaux, en degrés [0, 360[. */
    fun initialBearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val la1 = Math.toRadians(lat1)
        val la2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(la2)
        val x = cos(la1) * sin(la2) - sin(la1) * cos(la2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /**
     * Écart latéral signé du bateau par rapport à la ligne de route [legOrigin] -> [target], en
     * milles : positif = bateau à droite de la ligne (il faut corriger à babord).
     */
    fun crossTrackNm(boat: GeoPoint, legOrigin: GeoPoint, target: GeoPoint): Double =
        crossTrackNm(
            boat.latitude, boat.longitude,
            legOrigin.latitude, legOrigin.longitude,
            target.latitude, target.longitude,
        )

    /** Écart latéral signé en milles, version en degrés décimaux (testable sans GeoPoint). */
    fun crossTrackNm(
        boatLat: Double, boatLon: Double,
        originLat: Double, originLon: Double,
        targetLat: Double, targetLon: Double,
    ): Double {
        val angular = distanceNm(originLat, originLon, boatLat, boatLon) / EARTH_RADIUS_NM
        if (angular < 1e-12) return 0.0
        val thetaBoat = Math.toRadians(initialBearingDeg(originLat, originLon, boatLat, boatLon))
        val thetaRoute = Math.toRadians(initialBearingDeg(originLat, originLon, targetLat, targetLon))
        return asin(sin(angular) * sin(thetaBoat - thetaRoute)) * EARTH_RADIUS_NM
    }
}
