package com.figo.marinenav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Socket
import java.nio.charset.StandardCharsets

class PositionShareTest {

    @Test
    fun encodeDecodePositionRoundTrip() {
        val line = PositionShare.encodePosition("bateau \"A\"", 42.7028, 9.4374, 85.0, 5.2, 80.0, 1700000000000L)
        val (peer, ids) = PositionShare.decode(line)
        assertNotNull(peer)
        assertEquals("bateau \"A\"", peer!!.id)
        assertEquals(42.7028, peer.lat, 0.000001)
        assertEquals(9.4374, peer.lon, 0.000001)
        assertEquals(85.0, peer.cog!!, 0.001)
        assertEquals(5.2, peer.sog!!, 0.001)
        assertEquals(80.0, peer.heading!!, 0.001)
        assertEquals(1700000000000L, peer.at)
        assertTrue(ids.isEmpty())
    }

    @Test
    fun decodePeersList() {
        val (peer, ids) = PositionShare.decode("{\"t\":\"peers\",\"ids\":[\"alpha\",\"beta\"]}")
        assertNull(peer)
        assertEquals(listOf("alpha", "beta"), ids)
    }

    @Test
    fun decodeRejectsGarbage() {
        assertNull(PositionShare.decode("pas du json").first)
        assertNull(PositionShare.decode("{\"t\":\"pos\"}").first) // sans lat/lon
        assertNull(PositionShare.decode("{\"t\":\"hello\",\"id\":\"x\"}").first)
    }

    @Test
    fun pruneRemovesStalePeers() {
        val now = 10_000L
        val peers = mutableMapOf(
            "frais" to PositionShare.Peer("frais", 42.0, 9.0, at = now - 1000),
            "vieux" to PositionShare.Peer("vieux", 42.0, 9.0, at = now - PositionShare.STALE_MS - 1),
        )
        PositionShare.prune(peers, now)
        assertTrue(peers.containsKey("frais"))
        assertTrue(!peers.containsKey("vieux"))
    }

    @Test
    fun localRelayBroadcastsBetweenTwoClients() {
        LocalShareRelay().use { relay ->
            fun client(): Triple<Socket, OutputStreamWriter, BufferedReader> {
                val s = Socket("127.0.0.1", relay.boundPort)
                return Triple(s, OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8),
                    BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8)))
            }
            val (sa, outA, inA) = client()
            val (sb, outB, inB) = client()
            // A se présente, B se présente
            outA.write(PositionShare.encodeHello("A")); outA.write("\n"); outA.flush()
            outB.write(PositionShare.encodeHello("B")); outB.write("\n"); outB.flush()
            inA.readLine() // peers recu par A
            inB.readLine() // peers recu par B
            // A envoie sa position ; B doit la recevoir
            outA.write(PositionShare.encodePosition("A", 42.7, 9.4, 90.0, 5.0, 88.0, 123456L)); outA.write("\n"); outA.flush()
            val got = inB.readLine()
            val (peer, _) = PositionShare.decode(got)
            assertNotNull(peer)
            assertEquals("A", peer!!.id)
            assertEquals(42.7, peer.lat, 0.000001)
            assertEquals(9.4, peer.lon, 0.000001)
            assertEquals(90.0, peer.cog!!, 0.001)
            sa.close(); sb.close()
        }
    }

    @Test
    fun localRelaySendsLastKnownPositionsToNewcomer() {
        LocalShareRelay().use { relay ->
            val s1 = Socket("127.0.0.1", relay.boundPort)
            val out1 = OutputStreamWriter(s1.getOutputStream(), StandardCharsets.UTF_8)
            val in1 = BufferedReader(InputStreamReader(s1.getInputStream(), StandardCharsets.UTF_8))
            out1.write(PositionShare.encodeHello("A")); out1.write("\n"); out1.flush()
            in1.readLine()
            out1.write(PositionShare.encodePosition("A", 43.0, 8.0, null, null, null, 999L)); out1.write("\n"); out1.flush()
            Thread.sleep(200) // laisse le relais traiter
            // Nouveau venu : il recoit la derniere position de A apres son hello
            val s2 = Socket("127.0.0.1", relay.boundPort)
            val out2 = OutputStreamWriter(s2.getOutputStream(), StandardCharsets.UTF_8)
            val in2 = BufferedReader(InputStreamReader(s2.getInputStream(), StandardCharsets.UTF_8))
            out2.write(PositionShare.encodeHello("B")); out2.write("\n"); out2.flush()
            in2.readLine() // peers
            val lastPos = in2.readLine()
            val (peer, _) = PositionShare.decode(lastPos)
            assertNotNull(peer)
            assertEquals("A", peer!!.id)
            assertEquals(43.0, peer.lat, 0.000001)
            s1.close(); s2.close()
        }
    }
}
