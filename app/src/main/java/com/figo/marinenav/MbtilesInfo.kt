package com.figo.marinenav

import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * Métadonnées lues dans la table "metadata" (et au besoin "tiles") d'un fichier .mbtiles.
 * Le format MBTiles standard stocke une table clé/valeur "metadata" avec des clés comme
 * name, format, bounds (minLon,minLat,maxLon,maxLat), minzoom, maxzoom, center.
 */
data class MbtilesInfo(
    val name: String,
    val format: String,
    val minZoom: Int,
    val maxZoom: Int,
    val centerLon: Double?,
    val centerLat: Double?,
    val centerZoom: Int?
) {
    companion object {
        /**
         * Lit les métadonnées du fichier. Lève une exception si ce n'est pas un MBTiles valide
         * (pas de table metadata/tiles lisible).
         */
        fun read(file: File): MbtilesInfo {
            val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
            try {
                val meta = HashMap<String, String>()
                db.rawQuery("SELECT name, value FROM metadata", null).use { c ->
                    while (c.moveToNext()) {
                        meta[c.getString(0)] = c.getString(1)
                    }
                }

                var minZoom = meta["minzoom"]?.toIntOrNull()
                var maxZoom = meta["maxzoom"]?.toIntOrNull()

                // Si absent des métadonnées, on déduit le min/max zoom directement des tuiles stockées.
                if (minZoom == null || maxZoom == null) {
                    db.rawQuery(
                        "SELECT MIN(zoom_level), MAX(zoom_level) FROM tiles", null
                    ).use { c ->
                        if (c.moveToFirst()) {
                            minZoom = minZoom ?: c.getInt(0)
                            maxZoom = maxZoom ?: c.getInt(1)
                        }
                    }
                }

                var centerLon: Double? = null
                var centerLat: Double? = null
                var centerZoom: Int? = null
                meta["center"]?.split(",")?.let { parts ->
                    if (parts.size >= 2) {
                        centerLon = parts[0].trim().toDoubleOrNull()
                        centerLat = parts[1].trim().toDoubleOrNull()
                        if (parts.size >= 3) centerZoom = parts[2].trim().toDoubleOrNull()?.toInt()
                    }
                }
                // À défaut de "center", on essaie le centre du "bounds".
                if (centerLon == null || centerLat == null) {
                    meta["bounds"]?.split(",")?.let { b ->
                        if (b.size == 4) {
                            val minLon = b[0].trim().toDoubleOrNull()
                            val minLat = b[1].trim().toDoubleOrNull()
                            val maxLon = b[2].trim().toDoubleOrNull()
                            val maxLat = b[3].trim().toDoubleOrNull()
                            if (minLon != null && minLat != null && maxLon != null && maxLat != null) {
                                centerLon = (minLon + maxLon) / 2.0
                                centerLat = (minLat + maxLat) / 2.0
                            }
                        }
                    }
                }

                return MbtilesInfo(
                    name = meta["name"] ?: file.name,
                    format = meta["format"] ?: "png",
                    minZoom = minZoom ?: 0,
                    maxZoom = maxZoom ?: 18,
                    centerLon = centerLon,
                    centerLat = centerLat,
                    centerZoom = centerZoom
                )
            } finally {
                db.close()
            }
        }
    }
}
