package com.figo.marinenav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavSenderTest {

    @Test
    fun bearingCardinalPoints() {
        assertEquals(0.0, NavSender.initialBearingDeg(0.0, 0.0, 1.0, 0.0), 0.001)   // nord
        assertEquals(90.0, NavSender.initialBearingDeg(0.0, 0.0, 0.0, 1.0), 0.001)  // est
        assertEquals(180.0, NavSender.initialBearingDeg(0.0, 0.0, -1.0, 0.0), 0.001) // sud
        assertEquals(270.0, NavSender.initialBearingDeg(0.0, 0.0, 0.0, -1.0), 0.001) // ouest
    }

    @Test
    fun distanceOneDegreeAtEquatorIsAbout60Nm() {
        assertEquals(60.04, NavSender.distanceNm(0.0, 0.0, 0.0, 1.0), 0.01)
        assertEquals(60.04, NavSender.distanceNm(0.0, 0.0, 1.0, 0.0), 0.01)
    }

    @Test
    fun crossTrackSignAndMagnitude() {
        // Route plein est le long de l'équateur : un bateau au sud (lat -0,1) est à droite
        // de la ligne -> XTE positif d'environ 0,1° = 6 NM.
        val xte = NavSender.crossTrackNm(-0.1, 0.5, 0.0, 0.0, 0.0, 1.0)
        assertTrue(xte > 0)
        assertEquals(6.0, xte, 0.1)
        // Au nord de la ligne -> XTE négatif (à gauche).
        assertTrue(NavSender.crossTrackNm(0.1, 0.5, 0.0, 0.0, 0.0, 1.0) < 0)
        // Sur la ligne -> XTE nul.
        assertEquals(0.0, NavSender.crossTrackNm(0.0, 0.5, 0.0, 0.0, 0.0, 1.0), 0.001)
    }

    @Test
    fun xteFractionIsNormalizedAndClamped() {
        assertEquals(0.0, NavSender.xteFraction(0.0), 0.0001)
        assertEquals(0.2, NavSender.xteFraction(0.1), 0.0001)   // 0,1 / 0,5 = 0,2
        assertEquals(1.0, NavSender.xteFraction(0.5), 0.0001)   // pleine échelle
        assertEquals(-1.0, NavSender.xteFraction(-0.5), 0.0001)
        assertEquals(1.0, NavSender.xteFraction(5.0), 0.0001)   // saturé au-delà de la pleine échelle
        assertEquals(-1.0, NavSender.xteFraction(-9.0), 0.0001)
    }

    @Test
    fun closingSpeedIsSogProjectedOnBearing() {
        assertEquals(5.0, NavSender.closingSpeedKn(5.0, 90.0, 90.0)!!, 0.001)   // même route : pleine vitesse
        assertEquals(0.0, NavSender.closingSpeedKn(5.0, 90.0, 180.0)!!, 0.001)  // perpendiculaire : 0
        assertEquals(-5.0, NavSender.closingSpeedKn(5.0, 90.0, 270.0)!!, 0.001) // à l'opposé : négative (s'éloigne)
        assertNull(NavSender.closingSpeedKn(null, 90.0, 90.0))
        assertNull(NavSender.closingSpeedKn(5.0, null, 90.0))
        assertNull(NavSender.closingSpeedKn(5.0, 90.0, null))
    }
}
