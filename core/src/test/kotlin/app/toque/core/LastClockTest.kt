package app.toque.core

import app.toque.core.time.LastClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LastClockTest {
    private val t = 1_798_600_000_000L

    @Test fun aClockLeftBehindIsBroughtBackToTheNote() {
        assertEquals(t, LastClock(t, 5_000).restoreTo(0L))
        assertEquals(t, LastClock(t).restoreTo(t - 1))
    }

    @Test fun theClockNeverGoesBack() = assertNull(LastClock(t).restoreTo(t + 1))

    @Test fun anAbsurdNoteIsIgnored() = assertNull(LastClock(1_000L).restoreTo(0L))

    @Test fun restartingTheAppKeepsTheConfirmedTime() {
        assertTrue(LastClock(t, 100_000).stillGood(t + 60_000, 160_000))
        // l'horloge a sauté entre-temps
        assertFalse(LastClock(t, 100_000).stillGood(t + 900_000, 160_000))
    }

    @Test fun restartingTheRobotRequiresANewConfirmation() {
        assertFalse(LastClock(t, 9_000_000).stillGood(t, 30_000))
        // heure seulement remise d'après la note : jamais confirmée
        assertFalse(LastClock.parse(LastClock(t).write())!!.stillGood(t, 30_000))
    }

    @Test fun aDamagedNoteIsNoNote() {
        for (s in listOf("", "abc", "1 2 3", "$t x")) assertNull(s, LastClock.parse(s))
        val n = LastClock.parse(LastClock(t, 42).write() + "\n")!!
        assertEquals(t, n.wallMs); assertEquals(42L, n.elapsedMs)
    }
}
