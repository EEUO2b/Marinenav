package com.figo.marinenav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AisTest {

    @Test
    fun decodeType1PositionReport() {
        // Rapport de position classe A (exemple classique de la doc gpsd).
        val u = AisDecoder.parse("!AIVDM,1,1,,B,177KQJ5000G?tO`K>RA1wUbN0TKH,0*5C", now = 1000) as AisUpdate.Position
        assertEquals(477553000, u.mmsi)
        assertEquals(47.582833, u.lat, 0.000001)
        assertEquals(-122.345833, u.lon, 0.000001)
        assertEquals(51.0, u.cog!!, 0.001)
        assertEquals(181.0, u.heading!!, 0.001)
        assertEquals(0.0, u.sog!!, 0.001)
        assertEquals(5, u.status) // amarré
        assertEquals(1000, u.at)
    }

    @Test
    fun decodeType1WithUnknownHeadingAndSpeed() {
        // Cap 511 = non disponible, vitesse 102.3 = non disponible, COG 360 = non disponible.
        val u = AisDecoder.parse("!AIVDM,1,1,,A,13aGt0PP0jPN@9fMPKVDJgwfR>`<,0*55") as AisUpdate.Position
        assertEquals(244710402, u.mmsi)
        assertEquals(51.566762, u.lat, 0.00001)
        assertEquals(6.608732, u.lon, 0.00001)
        assertEquals(113.0, u.cog!!, 0.001)
        assertNull(u.heading)
        assertEquals(5.0, u.sog!!, 0.001)
    }

    @Test
    fun decodeType18ClassB() {
        val u = AisDecoder.parse("!AIVDO,1,1,,A,B8UG;P000052j27E1GI5?wP00000,0*28", now = 2000) as AisUpdate.Position
        assertEquals(576048000, u.mmsi)
        assertEquals(51.229637, u.lat, 0.00001)
        assertEquals(4.407047, u.lon, 0.00001)
        assertEquals(110.7, u.cog!!, 0.01)
        assertNull(u.heading) // HDG = 511 (non disponible) à l'offset 128
        assertEquals(0.0, u.sog!!, 0.001)
        assertNull(u.status) // pas de champ status en classe B standard
    }

    @Test
    fun decodeType5StaticMultiFragment() {
        // Type 5 en deux fragments (id de message « 3 »), exemple de la doc gpsd.
        assertNull(AisDecoder.parse("!AIVDM,2,1,3,B,55P5TL01VIaAL@7WKO@mBplU@<PDhh000000001S;AJ::4A80?4i@E53,0*3E"))
        val u = AisDecoder.parse("!AIVDM,2,2,3,B,1@0000000000000,2*55") as AisUpdate.Static
        assertEquals(369190000, u.mmsi)
        assertEquals("MT.MITCHELL", u.name)
        assertEquals("WDA9674", u.callsign)
        assertEquals(99, u.shipType)
        assertEquals("SEATTLE", u.destination)
        assertEquals(6.0, u.draughtM!!, 0.001)
        assertEquals(180, u.lengthM) // 90 + 90
        assertEquals(20, u.beamM) // 10 + 10
    }

    @Test
    fun decodeType5Generated() {
        // Trame générée (pyais) : nom, indicatif, destination, dimensions, tirant d'eau.
        assertNull(AisDecoder.parse("!AIVDO,2,1,0,A,51mg=5@0Bm`L4;7;?@1@E=B1<PU0000000000016<Q@>>0000l0BP@hjCh00,0*60"))
        val u = AisDecoder.parse("!AIVDO,2,2,0,A,00000000000,2*26") as AisUpdate.Static
        assertEquals(123456789, u.mmsi)
        assertEquals("TEST SHIP", u.name)
        assertEquals("AB1234", u.callsign)
        assertEquals(70, u.shipType)
        assertEquals("AJACCIO", u.destination)
        assertEquals(180, u.lengthM)
        assertEquals(28, u.beamM)
        assertEquals(20.8, u.draughtM!!, 0.001)
    }

    @Test
    fun decodeType24PartANameOnly() {
        val u = AisDecoder.parse("!AIVDO,1,1,,A,H1mg=5A@E=B1<PU0000000000000,0*5C") as AisUpdate.Static
        assertEquals(123456789, u.mmsi)
        assertEquals("TEST SHIP", u.name)
        assertNull(u.callsign)
    }

    @Test
    fun decodeType19ExtendedClassB() {
        val u = AisDecoder.parse("!AIVDO,1,1,,A,C8AlJph0D0:ok@67Hm1u1QP0:ha0V@BP000000000000B0H31100,0*74") as AisUpdate.Position
        assertEquals(555555555, u.mmsi)
        assertEquals(42.75, u.lat, 0.0001)
        assertEquals(9.5, u.lon, 0.0001)
        assertEquals(200.0, u.cog!!, 0.01)
        assertEquals(195.0, u.heading!!, 0.001)
        assertEquals(8.0, u.sog!!, 0.01)
    }

    @Test
    fun positionNotAvailableIsIgnored() {
        // lon = 181° / lat = 91° : la position n'est pas disponible, la trame est ignorée.
        assertNull(AisDecoder.parse("!AIVDO,1,1,,A,11mg=5OP1s<tSF0l4Q@1j?v1P000,0*1C"))
    }

    @Test
    fun rejectBadChecksumAndNonAis() {
        assertNull(AisDecoder.parse("!AIVDM,1,1,,B,177KQJ5000G?tO`K>RA1wUbN0TKH,0*00"))
        assertNull(AisDecoder.parse("\$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A"))
        // Payload avec un caractère hors de la plage six-bit valide -> ignoré.
        assertNull(AisDecoder.parse("!AIVDM,1,1,,B,XXXX,0*25"))
    }

    @Test
    fun pruneRemovesStaleTargets() {
        val now = 2000L + AisDecoder.TARGET_STALE_MS
        val targets = mutableMapOf(
            1 to AisTarget(1, lat = 42.0, lon = 9.0, positionAt = 0L), // jamais de position reçue : conservée
            2 to AisTarget(2, lat = 42.0, lon = 9.0, positionAt = 2000L), // récente : conservée (âge = STALE, pas > STALE)
            3 to AisTarget(3, lat = 42.0, lon = 9.0, positionAt = 1000L), // périmée : supprimée
        )
        AisDecoder.prune(targets, now = now)
        assertTrue(targets.containsKey(1))
        assertTrue(targets.containsKey(2))
        assertNull(targets[3])
    }

    @Test
    fun unknownMessageTypeReturnsNull() {
        // Type 4 (base station) : checksum valide mais type non géré.
        assertNull(AisDecoder.parse("!AIVDM,1,1,,A,403Ovl@000Htt<tSF0l4Q@100p,0*19"))
    }
}
