package io.github.ccch1mneyyy.dsh_app.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A pause holds the task: the idle limit never ends it, so DSH can't go on by itself. */
class PhoneTasksPauseTest {
    @Volatile private var now = 1_000L
    private fun tasks() = PhoneTasks(clock = { now })

    @Test fun aPauseOutlastingTheIdleLimitStaysPausedAndKeepsTheWaiver() {
        val t = tasks()
        val seen = mutableListOf<PhoneTasks.Snapshot>()
        t.callStarted()
        val first = t.begin() as PhoneTasks.Begin.Go
        t.waive()
        t.approve("com.example")
        t.callEnded(t.activeOwner())
        t.setPaused(true)
        t.addListener { seen += it }

        now += t.idleMs * 4
        assertFalse(t.expireIdle())
        val s = t.snapshot()
        assertTrue(s.active)
        assertTrue(s.paused)
        assertTrue(s.waived)
        assertTrue(t.isPaused)
        assertTrue(t.isWaived)
        assertTrue(t.isApproved("com.example"))
        // Nobody heard the task end.
        assertTrue(seen.none { !it.active })
        // A call arriving now joins the same task instead of starting a fresh one.
        t.callStarted()
        val next = t.begin() as PhoneTasks.Begin.Go
        assertFalse(next.newTask)
        assertEquals(first.taskId, next.taskId)
        t.callEnded(t.activeOwner())
    }

    @Test fun aPauseNeverParksTheTaskSoTheIdleLimitStillCannotEndIt() {
        val t = tasks()
        t.callStarted()
        t.begin()
        t.waive()
        t.setPaused(true)
        now += t.idleMs + 1
        assertFalse(t.expireIdle())
        now += t.idleMs * 3
        assertFalse(t.expireIdle())
        // The pause outlived every idle limit without anything waiting on it.
        assertTrue(t.isPaused)
        assertTrue(t.isWaived)
        t.setPaused(false)
        assertTrue(t.snapshot().active)
        t.callEnded(t.activeOwner())
    }

    @Test fun theIdleClockRestartsOnResume() {
        val t = tasks()
        t.begin()
        t.setPaused(true)
        now += t.idleMs * 2
        t.setPaused(false)
        now += t.idleMs
        assertFalse(t.expireIdle())
        assertTrue(t.snapshot().active)
        now += 1
        assertTrue(t.expireIdle())
        assertFalse(t.snapshot().active)
    }

    @Test fun aRunningCallIsNeverIdle() {
        val t = tasks()
        t.callStarted()
        t.begin()
        now += t.idleMs * 2
        assertFalse(t.expireIdle())
        assertTrue(t.snapshot().active)
        // The clock starts when the result went back.
        t.callEnded(t.activeOwner())
        now += t.idleMs
        assertFalse(t.expireIdle())
        now += 1
        assertTrue(t.expireIdle())
    }

    @Test fun aStopClearsAPauseWithTheTask() {
        val t = tasks()
        t.callStarted()
        t.begin()
        t.setPaused(true)
        t.stop("stopped on the pill")
        assertFalse(t.isPaused)
        assertTrue(t.isStopped())
        t.callEnded(t.activeOwner())
    }

    @Test fun theEngineEndingTheTaskClearsThePause() {
        val t = tasks()
        t.callStarted()
        t.begin()
        t.setPaused(true)
        // The engine went away: the pause clears with the task.
        t.endTask()
        assertFalse(t.isPaused)
        assertFalse(t.isActive)
        t.callEnded(t.activeOwner())
    }

    @Test fun anUnpausedIdleTaskStillEnds() {
        val t = tasks()
        t.begin()
        t.waive()
        now += t.idleMs + 1
        assertFalse(t.snapshot().active)
        assertTrue(t.expireIdle())
        assertFalse(t.isWaived)
        val next = t.begin() as PhoneTasks.Begin.Go
        assertTrue(next.newTask)
    }
}
