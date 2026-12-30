package app.toque.core

import app.toque.core.machine.HeatState
import app.toque.core.machine.Limits
import app.toque.core.machine.Programs
import app.toque.core.machine.SafetyPolicy
import app.toque.core.protocol.ConnectCodec
import app.toque.core.protocol.Direction
import app.toque.core.protocol.Operation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SKMC 1100 A1 (carte spm188a) : la base ne mesure jamais le régime de la lame et lit la température par
 * paliers. Repris des tests de Toque (issues #10 et #100), adaptés au contrôleur de Bae.
 */
class NoRpmBoardTest {
    /** Pire cas : régime toujours à 0, et bit moteur effacé dès la trame STOP, lame encore lancée. */
    private fun noRpm() = Bench().apply { board.reportsRpm = false; board.motorBitDropsOnStop = true; ready() }

    @Test fun restartWaitsTwoSeconds() {
        val b = noRpm()
        assertTrue(b.c.startJob(Programs.manual(8, 0, Direction.CLOCKWISE, 60_000)).ok)
        b.step(5_000)
        b.c.stop()
        b.c.clearFinished()
        val mark = b.tx.size
        assertTrue(b.c.startJob(Programs.manual(8, 0, Direction.CLOCKWISE, 10_000)).ok)
        b.step(5_000)
        val after = b.tx.subList(mark, b.tx.size)
        val first = after.indexOfFirst { it[1] == Operation.STANDARD.wire }
        assertTrue("jamais redémarré", first > 0)
        assertTrue("redémarrage après ${(first + 1) * 100} ms", (first + 1) * 100 >= 2_000)
    }

    @Test fun turboRightAfterStoppingWaits() {
        val b = noRpm()
        b.c.startJob(Programs.manual(3, 0, Direction.CLOCKWISE, 60_000))
        b.step(5_000)
        b.c.stop()
        b.step(300)
        b.c.clearFinished()
        val early = b.c.turboPress()
        assertFalse(early.ok)
        assertTrue(early.has("moving"))
        b.step(2_200)
        assertTrue(b.c.turboPress().ok)
    }

    @Test fun directionChangeKeepsTheBladeAtRestTwoSeconds() {
        val b = noRpm()
        assertTrue(b.c.startJob(Programs.knead(45_000)).ok)
        b.step(50_000)
        val knead = b.tx.withIndex().filter { it.value[1] == Operation.KNEAD.wire }
        assertTrue(knead.map { it.value[4] }.toSet().size == 2)
        for ((a, c) in knead.zipWithNext()) if (a.value[4] != c.value[4])
            assertTrue("sens changé après ${(c.index - a.index) * 100} ms", (c.index - a.index) * 100 >= 2_000)
    }

    @Test fun aRunningBladeIsNeverShownStopped() {
        val b = noRpm()
        b.c.startJob(Programs.manual(4, 0, Direction.CLOCKWISE, 60_000))
        b.step(5_000)
        assertEquals(0, b.snap.rpm)
        assertEquals(4, b.snap.speedLevel)
        b.c.stop()
        b.step(3_000)
        assertEquals(0, b.snap.speedLevel)
    }

    @Test fun measuringBoardKeepsItsQuickRestart() {
        val b = Bench().ready()
        b.c.startJob(Programs.manual(1, 0, Direction.CLOCKWISE, 60_000))
        b.step(5_000)
        b.c.stop()
        b.c.clearFinished()
        val mark = b.tx.size
        b.c.startJob(Programs.manual(1, 0, Direction.CLOCKWISE, 10_000))
        b.step(5_000)
        val first = b.tx.subList(mark, b.tx.size).indexOfFirst { it[1] == Operation.STANDARD.wire }
        assertTrue("$first", first in 1..15)
    }

    @Test fun steppedReadingJustBelowSixtyAsksBeforeFastBlending() {
        fun codes(speed: Int, c: Int, ok: Boolean = false) = SafetyPolicy.checkJob(
            Programs.manual(speed, 0, Direction.CLOCKWISE, 30_000, hotBlendConfirmed = ok), HeatState.measured(c), ConnectCodec).map { it.code }
        assertTrue(SafetyPolicy.HOT_BLEND in codes(7, Limits.HOT_BLEND_C))
        assertFalse(SafetyPolicy.HOT_BLEND in codes(7, 55, ok = true))
        assertFalse(SafetyPolicy.HOT_BLEND in codes(7, 50))
        assertFalse(SafetyPolicy.HOT_BLEND in codes(3, 59))
    }
}
