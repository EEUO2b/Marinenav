package com.figo.marinenav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

class GpxExchangeTest {

    @Test
    fun roundTrip() {
        val wps = listOf(
            GpxPoint(42.7028, 9.4374, "Mouillage de Bastia"),
            GpxPoint(43.0, 8.5, "Port & mouillage <sud>")
        )
        val routes = listOf(
            GpxRoute("Sortie & retour", listOf(
                GpxPoint(42.7, 9.4, "Départ"),
                GpxPoint(43.1, 8.6, "Arrivée")
            ))
        )
        val tracks = listOf(
            GpxTrack("Sortie du port", listOf(
                GpxTrackPoint(42.70, 9.40, 1778000000000L),
                GpxTrackPoint(42.71, 9.41, null),
                GpxTrackPoint(42.72, 9.42, 1778000060000L)
            ))
        )
        val back = GpxExchange.parse(GpxExchange.build(wps, routes, tracks))
        assertEquals(2, back.waypoints.size)
        assertEquals("Mouillage de Bastia", back.waypoints[0].name)
        assertEquals(42.7028, back.waypoints[0].lat, 1e-6)
        assertEquals(9.4374, back.waypoints[0].lon, 1e-6)
        assertEquals("Port & mouillage <sud>", back.waypoints[1].name)
        assertEquals(1, back.routes.size)
        assertEquals("Sortie & retour", back.routes[0].name)
        assertEquals(2, back.routes[0].points.size)
        assertEquals("Départ", back.routes[0].points[0].name)
        assertEquals("Arrivée", back.routes[0].points[1].name)
        assertEquals(43.1, back.routes[0].points[1].lat, 1e-6)
        assertEquals(1, back.tracks.size)
        assertEquals("Sortie du port", back.tracks[0].name)
        assertEquals(3, back.tracks[0].points.size)
        // horodatages conservés (précision seconde au format GPX), null conservé
        assertEquals(1778000000000L, back.tracks[0].points[0].timeMillis)
        assertNull(back.tracks[0].points[1].timeMillis)
        assertEquals(1778000060000L, back.tracks[0].points[2].timeMillis)
        assertEquals(42.72, back.tracks[0].points[2].lat, 1e-6)
    }

    @Test
    fun parseExternalGpx() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1" creator="AutreApp" xmlns="http://www.topografix.com/GPX/1/1">
              <wpt lat="48.8584" lon="2.2945"><name>Tour Eiffel</name></wpt>
              <wpt lat="43.2965" lon="5.3698"/>
              <rte>
                <name>Paris &#8211; Marseille</name>
                <rtept lat="48.8584" lon="2.2945"><name>Paris</name></rtept>
                <rtept lat="45.764" lon="4.8357"/>
                <rtept lat="43.2965" lon="5.3698"><name><![CDATA[Marseille &amp; environs]]></name></rtept>
              </rte>
              <trk><name>trace</name><trkseg>
                <trkpt lat="1" lon="2"><time>2026-05-11T10:00:00Z</time></trkpt>
                <trkpt lat="3" lon="4"><time>2026-05-11T12:30:00+02:00</time></trkpt>
              </trkseg></trk>
            </gpx>
        """.trimIndent()
        val data = GpxExchange.parse(xml)
        assertEquals(2, data.waypoints.size)
        assertEquals("Tour Eiffel", data.waypoints[0].name)
        assertEquals(48.8584, data.waypoints[0].lat, 1e-6)
        // waypoint sans nom : nom par défaut
        assertEquals("WP 2", data.waypoints[1].name)
        assertEquals(1, data.routes.size)
        // entité numérique décodée dans le nom de la route
        assertEquals("Paris – Marseille", data.routes[0].name)
        assertEquals(3, data.routes[0].points.size)
        // point de route sans nom : nom par défaut ; CDATA décodé
        assertEquals("Waypoint 2", data.routes[0].points[1].name)
        assertEquals(45.764, data.routes[0].points[1].lat, 1e-6)
        assertEquals("Marseille & environs", data.routes[0].points[2].name)
        // la trace <trk> est elle aussi lue : nom + points + horodatages ISO (Z et +02:00)
        assertEquals(1, data.tracks.size)
        assertEquals("trace", data.tracks[0].name)
        assertEquals(2, data.tracks[0].points.size)
        val t0 = data.tracks[0].points[0].timeMillis
        val t1 = data.tracks[0].points[1].timeMillis
        assertTrue(t0 != null && t1 != null)
        assertEquals(t0!! + 30 * 60 * 1000L, t1!!) // 12:30+02:00 == 10:30 UTC == 10:00Z + 30 min
    }

    @Test
    fun selfClosingTagDoesNotSwallowNextTag() {
        val xml = """
            <gpx version="1.1" creator="AutreApp">
              <wpt lat="1.0" lon="2.0"/>
              <wpt lat="3.0" lon="4.0"><name>A</name></wpt>
              <rte><name>r</name>
                <rtept lat="1.0" lon="2.0"/>
                <rtept lat="3.0" lon="4.0"><name>B</name></rtept>
              </rte>
              <trk><name>t</name><trkseg><trkpt lat="5.0" lon="6.0"/><trkpt lat="7.0" lon="8.0"><time>2026-01-01T00:00:00Z</time></trkpt></trkseg></trk>
            </gpx>
        """.trimIndent()
        val data = GpxExchange.parse(xml)
        assertEquals(2, data.waypoints.size)
        assertEquals("WP 1", data.waypoints[0].name)
        assertEquals("A", data.waypoints[1].name)
        assertEquals(1, data.routes.size)
        assertEquals("r", data.routes[0].name)
        assertEquals(2, data.routes[0].points.size)
        assertEquals("Waypoint 1", data.routes[0].points[0].name)
        assertEquals("B", data.routes[0].points[1].name)
        assertEquals(1, data.tracks.size)
        assertEquals(2, data.tracks[0].points.size)
        assertNull(data.tracks[0].points[0].timeMillis)
        assertTrue(data.tracks[0].points[1].timeMillis != null)
    }

    @Test
    fun rejectsInvalidInput() {
        // pas du XML
        val empty = GpxExchange.parse("ceci n'est pas du GPX")
        assertTrue(empty.waypoints.isEmpty())
        assertTrue(empty.routes.isEmpty())
        assertTrue(empty.tracks.isEmpty())
        // coordonnées hors limites
        val bad = GpxExchange.build(listOf(GpxPoint(91.0, 0.0, "bad")), emptyList())
        assertTrue(GpxExchange.parse(bad).waypoints.isEmpty())
        // une route d'un seul point n'est pas une route
        val onePoint = GpxExchange.build(emptyList(), listOf(GpxRoute("r", listOf(GpxPoint(1.0, 2.0, "a")))))
        assertTrue(GpxExchange.parse(onePoint).routes.isEmpty())
    }

    @Test
    fun escapesAndUnescapesEntities() {
        val xml = GpxExchange.build(listOf(GpxPoint(1.5, 2.5, "A & B \"C\" <D> 'é'")), emptyList())
        assertTrue(xml.contains("A &amp; B &quot;C&quot; &lt;D&gt; 'é'"))
        val back = GpxExchange.parse(xml)
        assertEquals("A & B \"C\" <D> 'é'", back.waypoints[0].name)
    }

    @Test
    fun fileNameHasGpxSuffix() {
        val name = GpxExchange.fileName(Date(0))
        assertTrue(name.startsWith("marinenav_"))
        assertTrue(name.endsWith(".gpx"))
    }
}
