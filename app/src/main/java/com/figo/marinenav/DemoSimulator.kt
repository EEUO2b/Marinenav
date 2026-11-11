package com.figo.marinenav

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** Photo des valeurs simulées à un instant donné, prête à être copiée dans l'état de l'appli. */
data class DemoSnapshot(
    val lat: Double,
    val lon: Double,
    val heading: Int,
    val cog: Int,
    val sog: Double,
    val mode: PilotMode,
    val target: Int,
    /** Angle de barre en degrés, positif = tribord. */
    val rudder: Int,
    val apparentAngle: Int,
    val apparentSpeed: Double,
    val trueAngle: Int,
    val trueSpeed: Double,
    val waterTemp: Double,
    val depthM: Double,
)

/**
 * Bateau et pilote ST2000 simulés pour le mode démo : sert à tester l'affichage (panneaux, carte,
 * montre Garmin) et la réception des commandes sans être à bord ni connecté à la passerelle.
 *
 * Le bateau avance à environ 5,5 nd avec un vent réel d'ouest-sud-ouest (≈ 250°, 14 nd) qui varie
 * lentement. Le pilote réagit aux commandes :
 *  - Standby : la barre est libre, le cap dérive doucement ;
 *  - Auto : tient le cap visé (±1° / ±10° le modifient) ;
 *  - Wind : tient l'angle de vent réel du moment (±1° / ±10° le modifient) ;
 *  - Track : se dirige vers un waypoint fictif à 6 milles (±1° / ±10° sont ignorés).
 *
 * Aucune donnée n'est jamais envoyée sur le réseau : tout reste dans l'appli. L'accès concurrent
 * (boucle de simulation et commandes de la montre) est protégé par l'appelant (voir PilotViewModel).
 */
class DemoSimulator(startLat: Double, startLon: Double) {

    private var lat = startLat
    private var lon = startLon
    private var heading = 300.0
    private var cog = 302.0
    private var sog = 5.5
    private var mode = PilotMode.STANDBY
    private var target = 300.0
    private var rudder = 0.0
    private var vaneTwa = 0.0
    private var t = 0.0

    private var twd = 250.0
    private var tws = 14.0
    private var awa = 0.0
    private var aws = 0.0
    private var twa = 0.0

    private var waypointLat = startLat + 6.0 * cos(Math.toRadians(330.0)) / 60.0
    private var waypointLon = startLon + 6.0 * sin(Math.toRadians(330.0)) / (60.0 * cos(Math.toRadians(startLat)))

    init {
        computeWind()
    }

    private fun norm(deg: Double): Double = ((deg % 360.0) + 360.0) % 360.0

    /** Écart signé le plus court de [from] vers [to], entre -180 et +180. */
    private fun angleDiff(to: Double, from: Double): Double {
        var d = norm(to) - norm(from)
        if (d > 180.0) d -= 360.0
        if (d < -180.0) d += 360.0
        return d
    }

    /**
     * Applique une commande du pilote et renvoie une courte explication de ce qui s'est passé
     * (affichée dans le journal), y compris quand la commande est ignorée.
     */
    fun command(cmd: PilotCommand): String = when (cmd) {
        PilotCommand.STANDBY -> {
            mode = PilotMode.STANDBY
            "Standby : barre libre"
        }
        PilotCommand.AUTO -> {
            mode = PilotMode.AUTO
            target = heading
            "Auto : cap visé ${norm(target).roundToInt() % 360}°"
        }
        PilotCommand.TRACK -> {
            mode = PilotMode.TRACK
            "Track : route vers le waypoint de démo"
        }
        PilotCommand.VANE -> {
            mode = PilotMode.VANE
            vaneTwa = norm(twd - heading)
            "Wind : angle de vent réel tenu ${vaneTwa.roundToInt() % 360}°"
        }
        PilotCommand.PLUS_1 -> adjust(1.0)
        PilotCommand.MINUS_1 -> adjust(-1.0)
        PilotCommand.PLUS_10 -> adjust(10.0)
        PilotCommand.MINUS_10 -> adjust(-10.0)
    }

    private fun adjust(delta: Double): String = when (mode) {
        PilotMode.AUTO -> {
            target = norm(target + delta)
            "cap visé ${target.roundToInt() % 360}°"
        }
        PilotMode.VANE -> {
            // Virer à droite (+) ferme l'angle de vent réel, comme sur un vrai pilote.
            vaneTwa = norm(vaneTwa - delta)
            "angle de vent visé ${vaneTwa.roundToInt() % 360}°"
        }
        PilotMode.STANDBY -> "ignorée en Standby (passer en Auto d'abord)"
        PilotMode.TRACK -> "ignorée en Track"
    }

    /** Fait avancer la simulation de [dt] secondes. */
    fun step(dt: Double) {
        t += dt
        twd = 250.0 + 10.0 * sin(t / 45.0)
        tws = 14.0 + 2.0 * sin(t / 30.0)
        sog = 5.5 + 0.4 * sin(t / 20.0)

        val desired: Double? = when (mode) {
            PilotMode.STANDBY -> null
            PilotMode.AUTO -> target
            PilotMode.VANE -> norm(twd - vaneTwa)
            PilotMode.TRACK -> bearingToWaypoint()
        }
        // Petites perturbations (houle, vent) : la barre bouge un peu même quand le cap est tenu.
        val disturbance = 0.5 * sin(t / 6.0) + 0.3 * sin(t / 2.7)
        if (desired != null) {
            target = norm(desired)
            val error = angleDiff(desired, heading)
            rudder = (error * 0.9).coerceIn(-18.0, 18.0)
            heading = norm(heading + (rudder * 0.35 + disturbance * 0.3) * dt)
        } else {
            // Standby : barre libre, le bateau dérive de son cap.
            rudder *= 0.8
            heading = norm(heading + disturbance * 2.0 * dt)
            target = heading
        }
        cog = norm(heading + 2.0)

        // Avance : position = cap fond, distance = vitesse × temps.
        val nm = sog * dt / 3600.0
        val cogRad = Math.toRadians(cog)
        lat += nm * cos(cogRad) / 60.0
        lon += nm * sin(cogRad) / (60.0 * cos(Math.toRadians(lat)))

        // Waypoint atteint : on en repose un autre 6 milles devant.
        if (distanceToWaypointNm() < 0.1) {
            waypointLat = lat + 6.0 * cos(Math.toRadians(330.0)) / 60.0
            waypointLon = lon + 6.0 * sin(Math.toRadians(330.0)) / (60.0 * cos(Math.toRadians(lat)))
        }
        computeWind()
    }

    private fun bearingToWaypoint(): Double {
        val dn = (waypointLat - lat) * 60.0
        val de = (waypointLon - lon) * 60.0 * cos(Math.toRadians(lat))
        return norm(Math.toDegrees(atan2(de, dn)))
    }

    private fun distanceToWaypointNm(): Double {
        val dn = (waypointLat - lat) * 60.0
        val de = (waypointLon - lon) * 60.0 * cos(Math.toRadians(lat))
        return hypot(dn, de)
    }

    /** Vent apparent = vent réel moins la vitesse du bateau (composition de vecteurs nord / est). */
    private fun computeWind() {
        val twdRad = Math.toRadians(twd)
        val windN = -tws * cos(twdRad)
        val windE = -tws * sin(twdRad)
        val hRad = Math.toRadians(heading)
        val boatN = sog * cos(hRad)
        val boatE = sog * sin(hRad)
        val aN = windN - boatN
        val aE = windE - boatE
        aws = hypot(aN, aE)
        val awFrom = norm(Math.toDegrees(atan2(-aE, -aN)))
        awa = norm(awFrom - heading)
        twa = norm(twd - heading)
    }

    fun snapshot(): DemoSnapshot = DemoSnapshot(
        lat = lat,
        lon = lon,
        heading = heading.roundToInt().mod(360),
        cog = cog.roundToInt().mod(360),
        sog = sog,
        mode = mode,
        target = target.roundToInt().mod(360),
        rudder = rudder.roundToInt(),
        apparentAngle = awa.roundToInt().mod(360),
        apparentSpeed = aws,
        trueAngle = twa.roundToInt().mod(360),
        trueSpeed = tws,
        waterTemp = 21.4 + 0.3 * sin(t / 60.0),
        depthM = 12.5 + 2.0 * sin(t / 90.0),
    )
}
