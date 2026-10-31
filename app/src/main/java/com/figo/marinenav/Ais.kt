package com.figo.marinenav

/**
 * Cible AIS suivie sur la carte : position, route et vitesse si elles sont connues, plus les
 * informations statiques (nom, indicatif, type de navire, destination...) reçues séparément.
 */
data class AisTarget(
    val mmsi: Int,
    val lat: Double? = null,
    val lon: Double? = null,
    /** Route fond (COG) en degrés, null = inconnue. */
    val cog: Double? = null,
    /** Cap vrai (HDG) en degrés, null = non disponible (la valeur 511 de l'AIS signifie « inconnu »). */
    val heading: Double? = null,
    /** Vitesse fond en nœuds, null = inconnue (la valeur 102.3 signifie « inconnue »). */
    val sog: Double? = null,
    /** État de navigation (0 = moteur en marche, 5 = à l'ancre, 15 = indéfini...). */
    val status: Int? = null,
    val name: String? = null,
    val callsign: String? = null,
    /** Type de navire AIS (ex. 30 = pêche, 36 = voilier, 70 = cargo), null = inconnu. */
    val shipType: Int? = null,
    val destination: String? = null,
    /** Dimensions en mètres : longueur = toBow + toStern, largeur = toPort + toStarboard. */
    val lengthM: Int? = null,
    val beamM: Int? = null,
    /** Tirant d'eau en mètres (x10 dans la trame). */
    val draughtM: Double? = null,
    /** Dernier message de position reçu (millisecondes). */
    val positionAt: Long = 0L,
)

/** Mise à jour AIS extraite d'une ou plusieurs phrases !AIVDM / !AIVDO. */
sealed interface AisUpdate {
    /** MMSI de la cible concernée. */
    val mmsi: Int

    /** Rapport de position (types 1/2/3/18/19) : la cible existe et se déplace (ou non). */
    data class Position(
        override val mmsi: Int,
        val lat: Double,
        val lon: Double,
        val cog: Double?,
        val heading: Double?,
        val sog: Double?,
        val status: Int?,
        val at: Long,
    ) : AisUpdate

    /** Données statiques (type 5, ou nom reçu par un type 24) : complète une cible connue. */
    data class Static(
        override val mmsi: Int,
        val name: String? = null,
        val callsign: String? = null,
        val shipType: Int? = null,
        val destination: String? = null,
        val lengthM: Int? = null,
        val beamM: Int? = null,
        val draughtM: Double? = null,
    ) : AisUpdate
}

/**
 * Décodeur des phrases AIS encapsulées NMEA (`!AIVDM` / `!AIVDO`) : rapports de position
 * (types 1/2/3, 18, 19) et données statiques (type 5, nom du type 24). Les fragments multiples
 * d'un même message (champ « numéro de fragment ») sont réassemblés.
 *
 * Référence : gpsd, « AIVDM/AIVDO protocol decoding ». Seuls les champs utiles à l'affichage
 * carte sont décodés.
 */
object AisDecoder {

    /** Âge au-delà duquel une cible sans nouveau message est retirée de la carte (5 min). */
    const val TARGET_STALE_MS = 5 * 60_000L

    // Fragment en cours d'accumulation : clé = id de message + canal, valeur = payload partiel + nb de fragments.
    private val pending = HashMap<String, Pair<StringBuilder, Int>>()

    /**
     * Décode une ligne NMEA. Renvoie une mise à jour AIS, ou null si la ligne n'est pas une
     * phrase AIS valide (checksum faux, type non géré, position absente...).
     */
    fun parse(line: String, now: Long = System.currentTimeMillis()): AisUpdate? {
        val f = aisFields(line) ?: return null
        if (f.size < 7) return null
        val total = f[1].toIntOrNull() ?: return null
        val num = f[2].toIntOrNull() ?: return null
        val id = f.getOrNull(3).orEmpty()
        val payload = f[5]
        val fillBits = f[6].toIntOrNull() ?: 0

        if (total <= 1) return decodePayload(armor(payload), fillBits, now)
        // Message sur plusieurs fragments : on accumule jusqu'au dernier.
        if (num == 1) {
            pending["$id|${f[4]}"] = StringBuilder(payload) to total
            return null
        }
        val key = "$id|${f[4]}"
        val entry = pending[key] ?: return null
        entry.first.append(payload)
        if (num < total) return null
        pending.remove(key)
        if (num != entry.second) return null
        return decodePayload(armor(entry.first.toString()), fillBits, now)
    }

    /** Champs d'une phrase `!...*hh` (le checksum est vérifié comme pour les phrases '$'). */
    private fun aisFields(line: String): List<String>? {
        val t = line.trim()
        if (!t.startsWith('!')) return null
        val star = t.indexOf('*')
        val body = if (star > 0) t.substring(1, star) else t.substring(1)
        if (star > 0 && t.length >= star + 3) {
            val expected = t.substring(star + 1, star + 3).toIntOrNull(16) ?: return null
            if (expected != SeaTalkCodec.checksum(body)) return null
        }
        return body.split(',')
    }

    /** Déarmorise le payload ASCII « six-bit » en tableau de bits (chaque élément = 1 bit, MSB d'abord). */
    private fun armor(payload: String): BooleanArray {
        val bits = BooleanArray(payload.length * 6)
        var i = 0
        for (c in payload) {
            var v = c.code - 48
            if (v > 40) v -= 8
            if (v < 0 || v > 63) return BooleanArray(0)
            for (b in 5 downTo 0) {
                bits[i++] = (v shr b) and 1 == 1
            }
        }
        return bits
    }

    private fun uint(bits: BooleanArray, start: Int, len: Int): Int {
        var v = 0
        for (i in 0 until len) {
            v = (v shl 1) or (if (bits[start + i]) 1 else 0)
        }
        return v
    }

    /** Entier signé sur [len] bits (complément à deux). */
    private fun sint(bits: BooleanArray, start: Int, len: Int): Int {
        val v = uint(bits, start, len)
        return if (len < 32 && bits[start]) v - (1 shl len) else v
    }

    /** Chaîne « six-bit ASCII » : tronque au premier '@' (0), ignore le reste. */
    private fun text(bits: BooleanArray, start: Int, len: Int): String {
        val sb = StringBuilder()
        var i = start
        val end = minOf(start + len, bits.size)
        while (i + 6 <= end) {
            val v = uint(bits, i, 6)
            i += 6
            if (v == 0) break
            sb.append(if (v < 32) (v + 64).toChar() else (v).toChar())
        }
        return sb.toString().trimEnd().trimEnd('@')
    }

    private fun decodePayload(bits: BooleanArray, fillBits: Int, now: Long): AisUpdate? {
        if (bits.size < 38) return null
        val type = uint(bits, 0, 6)
        val mmsi = uint(bits, 8, 30)
        return when (type) {
            1, 2, 3 -> {
                if (bits.size < 168) return null
                val lonRaw = sint(bits, 61, 28)
                val latRaw = sint(bits, 89, 27)
                // 0x6791AC0 = 181 degrés, 0x3412140 = 91 degrés : position « non disponible ».
                if (lonRaw == 0x6791AC0 || latRaw == 0x3412140) return null
                val cogRaw = uint(bits, 116, 12)
                val hdgRaw = uint(bits, 128, 9)
                val sogRaw = uint(bits, 50, 10)
                AisUpdate.Position(
                    mmsi = mmsi,
                    lat = latRaw / 10000.0 / 60.0,
                    lon = lonRaw / 10000.0 / 60.0,
                    cog = if (cogRaw == 3600) null else cogRaw / 10.0,
                    heading = if (hdgRaw == 511) null else hdgRaw.toDouble(),
                    sog = if (sogRaw == 1023) null else sogRaw / 10.0,
                    status = uint(bits, 38, 4),
                    at = now,
                )
            }
            18 -> {
                if (bits.size < 168) return null
                val lonRaw = sint(bits, 57, 28)
                val latRaw = sint(bits, 85, 27)
                if (lonRaw == 0x6791AC0 || latRaw == 0x3412140) return null
                val cogRaw = uint(bits, 112, 12)
                val hdgRaw = uint(bits, 124, 9)
                val sogRaw = uint(bits, 46, 10)
                AisUpdate.Position(
                    mmsi = mmsi,
                    lat = latRaw / 10000.0 / 60.0,
                    lon = lonRaw / 10000.0 / 60.0,
                    cog = if (cogRaw == 3600) null else cogRaw / 10.0,
                    heading = if (hdgRaw == 511) null else hdgRaw.toDouble(),
                    sog = if (sogRaw == 1023) null else sogRaw / 10.0,
                    status = null,
                    at = now,
                )
            }
            19 -> {
                if (bits.size < 312) return null
                val lonRaw = sint(bits, 57, 28)
                val latRaw = sint(bits, 85, 27)
                if (lonRaw == 0x6791AC0 || latRaw == 0x3412140) return null
                val cogRaw = uint(bits, 112, 12)
                val hdgRaw = uint(bits, 124, 9)
                val sogRaw = uint(bits, 46, 10)
                AisUpdate.Position(
                    mmsi = mmsi,
                    lat = latRaw / 10000.0 / 60.0,
                    lon = lonRaw / 10000.0 / 60.0,
                    cog = if (cogRaw == 3600) null else cogRaw / 10.0,
                    heading = if (hdgRaw == 511) null else hdgRaw.toDouble(),
                    sog = if (sogRaw == 1023) null else sogRaw / 10.0,
                    status = null,
                    at = now,
                )
            }
            5 -> {
                if (bits.size < 424) return null
                AisUpdate.Static(
                    mmsi = mmsi,
                    name = text(bits, 112, 120).ifBlank { null },
                    callsign = text(bits, 70, 42).ifBlank { null },
                    shipType = uint(bits, 232, 8).takeIf { it != 0 },
                    destination = text(bits, 302, 120).ifBlank { null },
                    lengthM = (uint(bits, 240, 9) + uint(bits, 249, 9)).takeIf { it > 0 },
                    beamM = (uint(bits, 258, 6) + uint(bits, 264, 6)).takeIf { it > 0 },
                    draughtM = uint(bits, 294, 8).takeIf { it != 0 }?.div(10.0),
                )
            }
            24 -> {
                if (bits.size < 168) return null
                val part = uint(bits, 38, 2)
                val name = if (part == 0 && bits.size >= 160) text(bits, 40, 120).ifBlank { null } else null
                if (name == null) return null
                AisUpdate.Static(mmsi = mmsi, name = name)
            }
            else -> null
        }
    }

    /** Retire les cibles dont le dernier message de position est trop vieux. */
    fun prune(targets: MutableMap<Int, AisTarget>, now: Long) {
        targets.entries.removeIf { it.value.positionAt != 0L && now - it.value.positionAt > TARGET_STALE_MS }
    }
}
