package com.figo.marinenav

import java.io.File
import java.io.RandomAccessFile

/**
 * Détection du type de fichier carte, pour la branche de test oesenc.
 *
 * - MBTiles : base SQLite, en-tête "SQLite format 3" — affichable tel quel par osmdroid.
 * - S-57 non chiffré (ex. cartes NOAA américaines gratuites, extension .000) : en-tête ISO 8211
 *   lisible ("DSID" / DDR en clair). Ce n'est PAS affichable tel quel par osmdroid (tuiles raster),
 *   mais la détection prouve que le format vectoriel est reconnu ; un rendu nécessiterait un
 *   moteur S-57/S-52 dédié.
 * - oeSENC / oeSU (o-charts.org) : S-57 chiffré par le binaire closed-source oexserverd, la clé
 *   étant dérivée de l'empreinte machine de l'installation OpenCPN d'origine. La clé n'est PAS
 *   dans l'archive (Chartinfo.txt ne contient que des métadonnées en clair) : le fichier n'est
 *   pas déchiffrable hors de ce binaire, donc pas affichable ici. On le détecte pour l'afficher
 *   clairement comme tel dans les réglages, plutôt que de le refuser comme « MBTiles invalide ».
 */
enum class ChartKind {
    MBTILES,
    S57_PLAIN,     // S-57 non chiffré (ISO 8211 en clair) : reconnu, non affichable par osmdroid
    OESENC,        // o-charts.org chiffré (oesenc/oesu) : non déchiffrable sans oexserverd
    UNKNOWN;

    val label: String
        get() = when (this) {
            MBTILES -> "MBTiles"
            S57_PLAIN -> "S-57 (non chiffré)"
            OESENC -> "oeSENC/oeSU (chiffré o-charts)"
            UNKNOWN -> "inconnu"
        }
}

/** Métadonnées en clair d'une archive oesenc/oesu (fichier Chartinfo.txt à côté des cartes). */
data class OesencInfo(
    val chartName: String? = null,
    val edition: String? = null,
    val update: String? = null,
)

object ChartFormatDetector {

    /** Devine le type d'un fichier carte à partir de son nom puis de son contenu. */
    fun detect(file: File): ChartKind {
        val n = file.name.lowercase()
        if (n.endsWith(".oesenc") || n.endsWith(".oesu") || n.endsWith(".oeevc")) return ChartKind.OESENC
        if (n.endsWith(".mbtiles")) return ChartKind.MBTILES
        return detectByContent(file)
    }

    /** Détection par contenu : SQLite (MBTiles) ou ISO 8211 (S-57 en clair) ou inconnu. */
    fun detectByContent(file: File): ChartKind {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val head = ByteArray(64)
                val read = raf.read(head)
                if (read >= 16 && String(head, 0, 16) == "SQLite format 3\u0000") return ChartKind.MBTILES
                // S-57 / ISO 8211 : le DDR commence par la longueur de directory (5 chiffres ASCII),
                // suivi du champ "DSID" ou d'un tag de dataset ; les .000 NOAA commencent souvent
                // directement par les caractères de contrôle ISO 8211 (0x1E au début).
                if (read >= 20) {
                    val text = String(head, 0, read, Charsets.ISO_8859_1)
                    if (text.contains("DSID") || head[0] == 0x1E.toByte() || text.contains("DDR")) return ChartKind.S57_PLAIN
                }
                ChartKind.UNKNOWN
            }
        } catch (e: Exception) {
            ChartKind.UNKNOWN
        }
    }

    /**
     * Lit Chartinfo.txt dans le dossier de la carte oesenc (métadonnées en clair : nom, édition,
     * n° de mise à jour) ; renvoie null s'il est absent ou illisible.
     */
    fun readOesencInfo(chartFile: File): OesencInfo? {
        val info = File(chartFile.parentFile, "Chartinfo.txt")
        if (!info.isFile) return null
        return try {
            val map = info.readLines().mapNotNull { line ->
                val i = line.indexOf('=')
                if (i > 0) line.substring(0, i).trim() to line.substring(i + 1).trim() else null
            }.toMap()
            OesencInfo(
                chartName = map["CHART_NAME"] ?: map["chartName"],
                edition = map["EDITION"] ?: map["edition"],
                update = map["UPDATE"] ?: map["update"] ?: map["UPDATED"],
            )
        } catch (e: Exception) {
            null
        }
    }
}
