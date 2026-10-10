package com.figo.marinenav

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.util.GeoPoint
import java.io.File

/** Un point sauvegardé, avec son nom (le nom du waypoint tel que renommé par l'utilisateur). */
data class SavedPoint(val point: GeoPoint, val name: String)

/** Caractéristiques d'une route enregistrée : nom, distance totale, nombre de waypoints. */
data class RouteSummary(val name: String, val distanceNm: Double, val pointCount: Int)

/**
 * Sauvegarde des routes (suites de waypoints nommées) dans le stockage privé de l'appli,
 * un fichier JSON par route.
 */
object RouteStore {
    private fun dir(context: Context): File = File(context.filesDir, "routes").apply { mkdirs() }

    fun save(context: Context, name: String, points: List<GeoPoint>, names: List<String>) {
        val safeName = name.trim().ifEmpty { "route" }
        val array = JSONArray()
        points.forEachIndexed { i, p ->
            val o = JSONObject()
            o.put("lat", p.latitude)
            o.put("lon", p.longitude)
            o.put("name", names.getOrElse(i) { "Waypoint ${i + 1}" })
            array.put(o)
        }
        File(dir(context), "$safeName.json").writeText(array.toString())
    }

    fun list(context: Context): List<String> =
        dir(context).listFiles { f -> f.extension == "json" }
            ?.map { it.nameWithoutExtension }
            ?.sorted()
            ?: emptyList()

    /** Comme [list], mais avec la distance totale et le nombre de points de chaque route. */
    fun listWithSummary(context: Context): List<RouteSummary> =
        list(context).map { name ->
            val points = load(context, name).map { it.point }
            RouteSummary(name, totalDistanceNm(points), points.size)
        }

    fun load(context: Context, name: String): List<SavedPoint> {
        val file = File(dir(context), "$name.json")
        if (!file.exists()) return emptyList()
        val array = JSONArray(file.readText())
        return (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            SavedPoint(
                GeoPoint(o.getDouble("lat"), o.getDouble("lon")),
                o.optString("name", "Waypoint ${i + 1}")
            )
        }
    }

    fun delete(context: Context, name: String) {
        File(dir(context), "$name.json").delete()
    }

    private fun totalDistanceNm(points: List<GeoPoint>): Double {
        var total = 0.0
        for (i in 1 until points.size) {
            total += points[i - 1].distanceToAsDouble(points[i]) / 1852.0
        }
        return total
    }
}

