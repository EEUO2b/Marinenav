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
     * "peers", (null, vide) pour hello/bye/invalide. Parsing JSON minimal mais robuste
     * (profondeur-aware, gère les échappements dans les chaînes).
     */
    fun decode(line: String): Pair<Peer?, List<String>> {
        val msg = parseObject(line) ?: return null to emptyList()
        val t = msg["t"] as? String ?: return null to emptyList()
        val id = msg["id"] as? String
        return when (t) {
            "pos" -> {
                val lat = (msg["lat"] as? Number)?.toDouble()
                val lon = (msg["lon"] as? Number)?.toDouble()
                if (lat == null || lon == null) return null to emptyList()
                Peer(
                    id = id ?: "?",
                    lat = lat,
                    lon = lon,
                    cog = (msg["cog"] as? Number)?.toDouble(),
                    sog = (msg["sog"] as? Number)?.toDouble(),
                    heading = (msg["hdg"] as? Number)?.toDouble(),
                    at = (msg["at"] as? Number)?.toLong() ?: 0L,
                ) to emptyList()
            }
            "peers" -> {
                val ids = (msg["ids"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                null to ids
            }
            else -> null to emptyList()
        }
    }

    /** Mini-parser JSON : objets, tableaux, chaînes (avec échappements), nombres, booléens, null. */
    private fun parseObject(line: String): Map<String, Any?>? {
        val v = JsonParser(line).parseValue()
        return v as? Map<String, Any?>
    }

    private class JsonParser(private val s: String) {
        private var i = 0
        fun parseValue(): Any? {
            skipWs()
            if (i >= s.length) return null
            return when (s[i]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't', 'f' -> parseBool()
                'n' -> parseNull()
                else -> parseNum()
            }
        }
        private fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }
        private fun parseObj(): Map<String, Any?>? {
            if (s[i] != '{' ) return null
            i++
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (i < s.length && s[i] == '}') { i++; return map }
            while (i < s.length) {
                skipWs()
                val key = parseStr() ?: return null
                skipWs()
                if (i >= s.length || s[i] != ':') return null
                i++
                val v = parseValue()
                map[key] = v
                skipWs()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == '}') { i++; return map }
                return null
            }
            return null
        }
        private fun parseArr(): List<Any?>? {
            if (s[i] != '[') return null
            i++
            val list = ArrayList<Any?>()
            skipWs()
            if (i < s.length && s[i] == ']') { i++; return list }
            while (i < s.length) {
                list.add(parseValue())
                skipWs()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == ']') { i++; return list }
                return null
            }
            return null
        }
        private fun parseStr(): String? {
            if (i >= s.length || s[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i]
                if (c == '"') { i++; return sb.toString() }
                if (c == '\\' && i + 1 < s.length) {
                    i++
                    when (s[i]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        'b' -> sb.append('\b')
                        'f' -> sb.append(12.toChar())
                        'u' -> { if (i + 4 < s.length) { sb.append(s.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 } }
                        else -> sb.append(s[i])
                    }
                    i++
                } else {
                    sb.append(c)
                    i++
                }
            }
            return null
        }
        private fun parseNum(): Number? {
            val start = i
            if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
            var dot = false
            while (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == 'e' || s[i] == 'E' || s[i] == '+' || s[i] == '-')) {
                if (s[i] == '.') dot = true
                i++
            }
            if (i == start) return null
            val txt = s.substring(start, i)
            return if (dot) txt.toDoubleOrNull() else txt.toLongOrNull()
        }
        private fun parseBool(): Boolean? {
            if (s.startsWith("true", i)) { i += 4; return true }
            if (s.startsWith("false", i)) { i += 5; return false }
            return null
        }
        private fun parseNull(): Any? {
            if (s.startsWith("null", i)) { i += 4; return null }
            return null
        }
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
        // hello / bye : relus via le mini-parser
        val t = line.optString("t")
        when (t) {
            "hello" -> {
                val id = line.optString("id")
                out.write("{\"t\":\"peers\",\"ids\":[${peers.keys.joinToString(",") { "\"$it\"" }}]}")
                out.write("\n")
                peers.values.forEach { p ->
                    out.write(PositionShare.encodePosition(p.id, p.lat, p.lon, p.cog, p.sog, p.heading, p.at))
                    out.write("\n")
                }
                out.flush()
            }
            "bye" -> {
                line.optString("id")?.let { peers.remove(it) }
            }
        }
    }

    private fun String.optString(key: String): String? {
        val m = java.util.regex.Pattern.compile("""$key"\s*:\s*"([^"]*)""").matcher(this).let { if (it.find()) it.group(1) else null }
        return m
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
