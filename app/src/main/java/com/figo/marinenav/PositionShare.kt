package com.figo.marinenav

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * Partage de position entre utilisateurs via Internet : chaque appli envoie sa position à un
 * relais (serveur perso, voir tools/share-relay.py) qui la rediffuse à tous les connectés.
 *
 * Protocole texte sur TCP, une ligne JSON par message (UTF-8, terminée par '\n') :
 *   envoi    : {"t":"pos","id":"<nom>","lat":42.7,"lon":9.4,"cog":85,"sog":5.2,"hdg":80,"at":1700000000000}
 *   reçu     : identique, rediffusé tel quel par le relais
 *   salut    : {"t":"hello","id":"<nom>"}  -> réponse {"t":"peers","ids":["a","b"]} + dernières positions connues
 *   au revoir: {"t":"bye","id":"<nom>"}
 */
object PositionShare {

    /** Après ce délai sans message, un peer est retiré de la carte. */
    const val STALE_MS = 3 * 60_000L

    /** Cible distante reçue du relais (un autre utilisateur). */
    data class Peer(
        val id: String,
        val lat: Double,
        val lon: Double,
        val cog: Double? = null,
        val sog: Double? = null,
        val heading: Double? = null,
        val at: Long,
    )

    // --- encodage / décodage JSON minimal (aucune dépendance externe) ---

    fun encodePosition(id: String, lat: Double, lon: Double, cog: Double?, sog: Double?, hdg: Double?, at: Long): String {
        val sb = StringBuilder("{\"t\":\"pos\",\"id\":\"")
        sb.append(escape(id))
        sb.append("\",\"lat\":").append(lat)
        sb.append(",\"lon\":").append(lon)
        cog?.let { sb.append(",\"cog\":").append(it) }
        sog?.let { sb.append(",\"sog\":").append(it) }
        hdg?.let { sb.append(",\"hdg\":").append(it) }
        sb.append(",\"at\":").append(at).append('}')
        return sb.toString()
    }

    fun encodeHello(id: String): String = "{\"t\":\"hello\",\"id\":\"${escape(id)}\"}"
    fun encodeBye(id: String): String = "{\"t\":\"bye\",\"id\":\"${escape(id)}\"}"

    private fun escape(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")

    /**
     * Parse une ligne reçue. Renvoie (Peer, ids) : un Peer pour "pos", la liste des ids pour
     * "peers", (null, vide) pour hello/bye/invalide.
     */
    fun decode(line: String): Pair<Peer?, List<String>> {
        val t = jsonString(line, "t") ?: return null to emptyList()
        val id = jsonString(line, "id")
        return when (t) {
            "pos" -> {
                val lat = jsonDouble(line, "lat")
                val lon = jsonDouble(line, "lon")
                if (lat == null || lon == null) return null to emptyList()
                Peer(
                    id = id ?: "?",
                    lat = lat,
                    lon = lon,
                    cog = jsonDouble(line, "cog"),
                    sog = jsonDouble(line, "sog"),
                    heading = jsonDouble(line, "hdg"),
                    at = jsonLong(line, "at") ?: 0L,
                ) to emptyList()
            }
            "peers" -> {
                val section = line.substringAfter("\"ids\":[", "").substringBefore("]")
                val ids = Regex(""""([^"]*)"""").findAll(section).map { it.groupValues[1] }.toList()
                null to ids
            }
            else -> null to emptyList()
        }
    }

    fun jsonString(line: String, key: String): String? {
        val pattern = """${Regex.escape(key)}"\s*:\s*"((?:[^"\\]|\\.)*)"""
        val m = Regex(pattern).find(line) ?: return null
        var v = m.groupValues[1]
        v = v.replace("\\\\", "\\")   // \\ -> \ d'abord
        v = v.replace("\\\"", "\"")   // \" -> "
        return v
    }

    fun jsonDouble(line: String, key: String): Double? {
        val pattern = """${Regex.escape(key)}"\s*:\s*(-?[0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)"""
        return Regex(pattern).find(line)?.groupValues?.get(1)?.toDoubleOrNull()
    }

    fun jsonLong(line: String, key: String): Long? {
        val pattern = """${Regex.escape(key)}"\s*:\s*(-?[0-9]+)"""
        return Regex(pattern).find(line)?.groupValues?.get(1)?.toLongOrNull()
    }

    /** Retire les peers dont la dernière position est trop vieille. */
    fun prune(peers: MutableMap<String, Peer>, now: Long) {
        peers.entries.removeIf { now - it.value.at > STALE_MS }
    }
}

/**
 * Mini relais de partage de position pour les TESTS UNIQUIRES : il écoute en local uniquement
 * (port 0 = port aléatoire sur la boucle) et n'est jamais exposé publiquement.
 */
class LocalShareRelay(port: Int = 0) : AutoCloseable {
    private val server = ServerSocket(port, 50, java.net.InetAddress.getByName("127.0.0.1"))
    val boundPort: Int get() = server.localPort
    private val peers = ConcurrentHashMap<String, PositionShare.Peer>()
    private val clients = java.util.concurrent.CopyOnWriteArrayList<OutputStreamWriter>()
    @Volatile private var running = true
    private val thread = Thread {
        while (running) {
            try {
                val s = server.accept()
                val out = OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8)
                clients.add(out)
                Thread {
                    try {
                        BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8)).forEachLine { line ->
                            handle(out, line)
                        }
                    } catch (_: Exception) {
                    } finally {
                        clients.remove(out)
                        try { s.close() } catch (_: Exception) {}
                    }
                }.start()
            } catch (_: Exception) { break }
        }
    }.apply { isDaemon = true; start() }

    private fun handle(out: OutputStreamWriter, line: String) {
        val (peer, _) = PositionShare.decode(line)
        if (peer != null) {
            peers[peer.id] = peer
            broadcast(line)
            return
        }
        when (PositionShare.jsonString(line, "t")) {
            "hello" -> {
                out.write("{\"t\":\"peers\",\"ids\":[${peers.keys.joinToString(",") { "\"$it\"" }}]}")
                out.write("\n")
                peers.values.forEach { p ->
                    out.write(PositionShare.encodePosition(p.id, p.lat, p.lon, p.cog, p.sog, p.heading, p.at))
                    out.write("\n")
                }
                out.flush()
            }
            "bye" -> {
                PositionShare.jsonString(line, "id")?.let { peers.remove(it) }
            }
        }
    }

    private fun broadcast(line: String) {
        clients.forEach { out ->
            try { out.write(line); out.write("\n"); out.flush() } catch (_: Exception) {}
        }
    }

    override fun close() {
        running = false
        try { server.close() } catch (_: Exception) {}
    }
}
