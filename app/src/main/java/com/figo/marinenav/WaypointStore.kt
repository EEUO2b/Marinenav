package com.figo.marinenav

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.osmdroid.util.GeoPoint
import java.io.File

/**
 * Waypoints sauvegardés individuellement (points d'intérêt : mouillage, port, bouée...), distincts
 * des routes. Le nom sert d'identifiant : sauvegarder un waypoint du même nom met à jour sa position.
 */
object WaypointStore {
    private fun file(context: Context) = File(context.filesDir, "saved_waypoints.json")

    fun list(context: Context): List<SavedPoint> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return try {
            val array = JSONArray(f.readText())
            (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                SavedPoint(GeoPoint(o.getDouble("lat"), o.getDouble("lon")), o.getString("name"))
            }.sortedBy { it.name.lowercase() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun save(context: Context, name: String, point: GeoPoint) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val others = list(context).filter { it.name != trimmed }
        write(context, others + SavedPoint(point, trimmed))
    }

    fun delete(context: Context, name: String) {
        write(context, list(context).filter { it.name != name })
    }

    private fun write(context: Context, points: List<SavedPoint>) {
        val array = JSONArray()
        points.forEach { p ->
            val o = JSONObject()
            o.put("name", p.name)
            o.put("lat", p.point.latitude)
            o.put("lon", p.point.longitude)
            array.put(o)
        }
        file(context).writeText(array.toString())
    }
}
