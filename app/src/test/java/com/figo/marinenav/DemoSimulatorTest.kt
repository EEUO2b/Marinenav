package com.figo.marinenav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DemoSimulatorTest {

    private fun run(sim: DemoSimulator, seconds: Int) {
        repeat(seconds * 2) { sim.step(0.5) }
    }

    @Test
    fun startsInStandby() {
        val sim = DemoSimulator(42.7, 9.6)
        assertEquals(PilotMode.STANDBY, sim.snapshot().mode)
    }

    @Test
    fun autoHoldsHeadingAndPlusTenTurnsRight() {
        val sim = DemoSimulator(42.7, 9.6)
        run(sim, 5)
        sim.command(PilotCommand.AUTO)
        val start = sim.snapshot().heading
        run(sim, 30)
        val held = sim.snapshot()
        assertEquals(PilotMode.AUTO, held.mode)
        assertTrue("le cap doit rester proche du cap visé", abs(((held.heading - start + 540) % 360) - 180) <= 5)

        sim.command(PilotCommand.PLUS_10)
        assertEquals((start + 10) % 360, sim.snapshot().target)
        run(sim, 60)
        val turned = sim.snapshot().heading
        assertTrue("le bateau doit avoir viré d'environ 10° à droite", abs(((turned - start - 10 + 540) % 360) - 180) <= 5)
    }

    @Test
    fun adjustmentIgnoredInStandby() {
        val sim = DemoSimulator(42.7, 9.6)
        val before = sim.snapshot().target
        val message = sim.command(PilotCommand.PLUS_10)
        assertTrue(message.contains("ignorée"))
        assertEquals(before, sim.snapshot().target)
    }

    @Test
    fun standbyCommandReturnsToStandby() {
        val sim = DemoSimulator(42.7, 9.6)
        sim.command(PilotCommand.AUTO)
        sim.command(PilotCommand.STANDBY)
        assertEquals(PilotMode.STANDBY, sim.snapshot().mode)
    }

    @Test
    fun boatMovesAndWindIsPlausible() {
        val sim = DemoSimulator(42.7, 9.6)
        val first = sim.snapshot()
        run(sim, 60)
        val later = sim.snapshot()
        assertNotEquals(first.lat, later.lat, 0.0)
        assertTrue(later.sog in 4.5..6.5)
        assertTrue(later.apparentSpeed > 5.0 && later.apparentSpeed < 30.0)
        assertTrue(later.apparentAngle in 0..359)
        assertTrue(later.trueAngle in 0..359)
    }
}
