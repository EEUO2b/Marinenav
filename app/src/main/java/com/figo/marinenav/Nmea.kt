package com.figo.marinenav

/** Mise à jour extraite d'une phrase NMEA 0183. */
sealed interface NmeaUpdate

/**
 * Route et vitesse fond (phrases RMC ou VTG). [valid] = false si le GPS signale « pas de fix ».
 * [lat] et [lon] (degrés décimaux) ne sont renseignés que par RMC, et seulement si le fix est valide.
 */
data class GpsUpdate(
    val cog: Double?,
    val sog: Double?,
    val valid: Boolean,
    val lat: Double? = null,
    val lon: Double? = null,
) : NmeaUpdate

/** Position seule (phrase GGA), en degrés décimaux. */
data class PositionUpdate(val lat: Double, val lon: Double) : NmeaUpdate

/** Cap d'un compas (phrases HDT, HDM ou HDG). */
data class HeadingUpdate(val degrees: Double, val magnetic: Boolean) : NmeaUpdate

/** Vent (phrases MWV, VWR ou VWT) : angle en degrés (0-360, sens horaire depuis l'étrave, d'où vient le vent), vitesse en nœuds. */
data class WindUpdate(val angleDeg: Double, val speedKnots: Double, val apparent: Boolean) : NmeaUpdate

/** Température de l'eau en degrés Celsius (phrase MTW). */
data class WaterTempUpdate(val celsius: Double) : NmeaUpdate

/** Profondeur sous la sonde en mètres (phrases DBT ou DPT du sondeur). */
data class DepthUpdate(val meters: Double) : NmeaUpdate

/**
 * Dernier état GPS connu. [cog] est la route fond en degrés vrais, [sog] la vitesse fond en nœuds,
 * [lat] et [lon] la position en degrés décimaux (null tant qu'aucune position n'a été reçue).
 */
data class GpsData(
    val cog: Int?,
    val sog: Double?,
    val at: Long,
    val fix: Boolean,
    val lat: Double? = null,
    val lon: Double? = null,
)

/** Dernière mesure de vent connue (angle et vitesse), [computed] = vrai calculé (pas reçu directement). */
data class WindData(val angleDeg: Int?, val speedKnots: Double?, val at: Long, val computed: Boolean = false)

/** Origine du cap affiché. */
enum class CompassKind(val label: String) {
    PILOT("Cap compas du pilote"),
    NMEA_MAG("Cap compas (NMEA, magnétique)"),
    NMEA_TRUE("Cap (NMEA, vrai)"),
}

object Nmea {

    /** Champs d'une phrase `$....*hh`, ou null si elle est mal formée ou si le checksum est faux. */
    private fun fields(line: String): List<String>? {
        val t = line.trim()
        if (!t.startsWith('$')) return null
        val star = t.indexOf('*')
        val body = if (star > 0) t.substring(1, star) else t.substring(1)
        if (star > 0 && t.length >= star + 3) {
            val expected = t.substring(star + 1, star + 3).toIntOrNull(16) ?: return null
            if (expected != SeaTalkCodec.checksum(body)) return null
        }
        return body.split(',')
    }

    /**
     * Décode RMC (route, vitesse fond et position), VTG (route et vitesse), GGA (position),
     * HDT / HDM / HDG (cap compas), MWV / VWR / VWT (vent), MTW (température de l'eau) et
     * DBT / DPT (profondeur du sondeur).
     * Le talker (GP, GN, HC, II…) n'a pas d'importance : seuls les trois derniers caractères de
     * l'identifiant comptent.
     */
    fun parse(line: String): NmeaUpdate? {
        val f = fields(line) ?: return null
        if (f[0].length < 5) return null
        return when (f[0].takeLast(3)) {
            // $GPRMC,heure,statut,lat,N,lon,E,vitesse(nd),route(°),date,...
            "RMC" -> if (f.size < 9) null else {
                val ok = f[2] == "A"
                GpsUpdate(
                    cog = f[8].toDoubleOrNull(),
                    sog = f[7].toDoubleOrNull(),
                    valid = ok,
                    lat = if (ok) coordinate(f[3], f[4], "S") else null,
                    lon = if (ok) coordinate(f[5], f[6], "W") else null,
                )
            }
            // $--GGA,heure,lat,N/S,lon,E/W,qualité(0 = pas de fix),...
            "GGA" -> if (f.size < 7 || f[6].isBlank() || f[6] == "0") null else {
                val lat = coordinate(f[2], f[3], "S")
                val lon = coordinate(f[4], f[5], "W")
                if (lat != null && lon != null) PositionUpdate(lat, lon) else null
            }
            // $GPVTG,route vraie,T,route magn.,M,vitesse(nd),N,vitesse(km/h),K,mode
            "VTG" -> if (f.size < 6) null else GpsUpdate(
                cog = f[1].toDoubleOrNull(),
                sog = f[5].toDoubleOrNull(),
                valid = f.getOrNull(9)?.startsWith("N") != true,
            )
            "HDT" -> f.getOrNull(1)?.toDoubleOrNull()?.let { HeadingUpdate(it, magnetic = false) }
            "HDM", "HDG" -> f.getOrNull(1)?.toDoubleOrNull()?.let { HeadingUpdate(it, magnetic = true) }
            // $--MWV,angle,réf(R=apparent/T=vrai),vitesse,unité(N/M/K),statut(A=valide)
            "MWV" -> {
                if (f.size < 5) return null
                if (f.size > 5 && f[5] == "V") return null
                val angle = f[1].toDoubleOrNull() ?: return null
                val speed = f[3].toDoubleOrNull() ?: return null
                WindUpdate(angle.mod(360.0), knots(speed, f[4]), apparent = f[2] != "T")
            }
            // $--VWR,angle,côté(L/R),vitesse(nd),N,vitesse(m/s),M,vitesse(km/h),K — vent apparent, angle 0-180
            "VWR" -> windFromRelative(f, apparent = true)
            // $--VWT,angle,côté(L/R),vitesse(nd),N,vitesse(m/s),M,vitesse(km/h),K — vent réel, angle 0-180
            "VWT" -> windFromRelative(f, apparent = false)
            // $--MTW,température,C
            "MTW" -> if (f.size < 3) null else f[1].toDoubleOrNull()?.let { WaterTempUpdate(it) }
            // $--DPT,profondeur(m),offset(m)*hh — profondeur sous la sonde, en mètres
            "DPT" -> if (f.size < 2) null else f[1].toDoubleOrNull()?.let { DepthUpdate(it) }
            // $--DBT,profondeur(pieds),f,profondeur(m),M,profondeur(saines),F*hh
            "DBT" -> when {
                f.size >= 5 && f[4] == "M" && f[3].isNotBlank() -> f[3].toDoubleOrNull()?.let { DepthUpdate(it) }
                f.size >= 3 && f[2] == "f" -> f[1].toDoubleOrNull()?.let { DepthUpdate(it * 0.3048) }
                f.size >= 7 && f[6] == "F" -> f[5].toDoubleOrNull()?.let { DepthUpdate(it * 1.8288) }
                else -> null
            }
            else -> null
        }
    }

    /** Convertit « ddmm.mmmm » (ou « dddmm.mmmm ») + hémisphère en degrés décimaux ; [negative] = hémisphère négatif (S ou W). */
    private fun coordinate(value: String, hemisphere: String, negative: String): Double? {
        if (value.isBlank()) return null
        val raw = value.toDoubleOrNull() ?: return null
        val degrees = kotlin.math.floor(raw / 100.0)
        val result = degrees + (raw - degrees * 100.0) / 60.0
        return if (hemisphere == negative) -result else result
    }

    /** Convertit une vitesse dans l'unité NMEA (N=nœuds, M=m/s, K=km/h) en nœuds. */
    private fun knots(value: Double, unit: String): Double = when (unit) {
        "M" -> value * 1.943844
        "K" -> value * 0.539957
        else -> value
    }

    /** VWR / VWT : angle 0-180° avec un côté (L=bâbord, R=tribord) plutôt qu'un angle 0-360°. */
    private fun windFromRelative(f: List<String>, apparent: Boolean): WindUpdate? {
        if (f.size < 4) return null
        val a = f[1].toDoubleOrNull() ?: return null
        val angle = if (f[2] == "L") (360.0 - a).mod(360.0) else a.mod(360.0)
        val speed = f[3].toDoubleOrNull() ?: return null
        return WindUpdate(angle, speed, apparent)
    }
}

/**
 * Calcule le vent réel à partir du vent apparent et de la vitesse du bateau, les deux relatifs à
 * l'étrave (pas besoin du cap compas). Approximation classique des centrales de navigation :
 * vent réel = vent apparent + vitesse du bateau (somme vectorielle dans le repère du bateau).
 * Ne tient pas compte du courant ni de la dérive, comme la route fond du GPS.
 */
object WindMath {
    fun trueWind(apparentAngleDeg: Double, apparentSpeedKn: Double, boatSpeedKn: Double): Pair<Double, Double> {
        val a = Math.toRadians(apparentAngleDeg)
        val ax = apparentSpeedKn * kotlin.math.cos(a)
        val ay = apparentSpeedKn * kotlin.math.sin(a)
        val tx = ax + boatSpeedKn
        val ty = ay
        val speed = kotlin.math.hypot(tx, ty)
        val angle = Math.toDegrees(kotlin.math.atan2(ty, tx)).mod(360.0)
        return angle to speed
    }
}
