package io.github.ccch1mneyyy.dsh_app.phone

import org.junit.Assert.*
import org.junit.Test

/** The production journal is reconstructed over actual read/commit storage, not a fake count. */
class PhoneTaskJournalTest {
    private val processA = "00000000-0000-4000-8000-000000000001"
    private val processB = "00000000-0000-4000-8000-000000000002"
    private class Store {
        var value: String? = null
        var fail = false
        var writes = 0
        fun commit(next: String): Boolean { writes++; if (fail) return false; value = next; return true }
    }
    private fun journal(store: Store, process: String = processA) = PhoneTaskJournal({ store.value }, store::commit, process) { 1234 }
    private fun record(journal: PhoneTaskJournal) = journal.record((PhoneTasks().begin() as PhoneTasks.Begin.Go).owner)

    @Test fun reconstructedProcessAutomaticallyClearsOldRecordsWithoutReplayingPayload() {
        val disk = Store(); val a = journal(disk); val r = record(a)
        assertTrue(a.mark(r)); assertEquals(1, disk.writes)
        val raw = Json.parse(disk.value!!) as Map<*, *>
        assertEquals(setOf("version", "records"), raw.keys)
        val row = (raw["records"] as List<*>).single() as Map<*, *>
        assertEquals(setOf("token", "processInstance", "taskId", "lifecycle", "startedAt"), row.keys)
        assertNull(journal(disk).refusal()) // Same App process, not a crash.
        val b = journal(disk, processB)
        assertNull(b.refusal())
        assertEquals(0, b.status()["count"])
        assertNull(b.status()["batchToken"])
        assertEquals(2, disk.writes)
    }

    @Test fun failedAutomaticCleanupPreservesOldRecordsUntilStorageRetry() {
        val disk = Store(); val a = journal(disk); assertTrue(a.mark(record(a)))
        val original = disk.value
        disk.fail = true
        val b = journal(disk, processB)
        assertEquals(PhoneTaskJournal.STORAGE_MESSAGE, b.refusal())
        assertEquals("writeFailed", b.status()["error"])
        assertEquals(original, disk.value)
        disk.fail = false
        assertTrue(b.retryStorage())
        assertNull(b.refusal())
        assertEquals(0, b.status()["count"])
        val current = record(b); assertTrue(b.mark(current))
        assertFalse(b.acknowledge("stale"))
        val records = (Json.parse(disk.value!!) as Map<*, *>)["records"] as List<*>
        assertEquals(current.token, (records.single() as Map<*, *>)["token"])
    }

    @Test fun failedClearStaysVisibleAcrossAnotherSuccessfulTransactionAndRetriesOnlyItsToken() {
        val disk = Store(); val j = journal(disk); val a = record(j); val b = record(j)
        assertTrue(j.mark(a)); assertTrue(j.mark(b))
        disk.fail = true; assertFalse(j.clear(a))
        disk.fail = false; assertTrue(j.clear(b))
        assertEquals("writeFailed", j.status()["error"])
        assertTrue(j.retryStorage()); assertEquals("writeFailed", j.status()["error"])
        assertTrue(j.clear(a)); assertNull(j.status()["error"])
        assertEquals(emptyList<Any>(), (Json.parse(disk.value!!) as Map<*, *>)["records"])
    }

    @Test fun invalidRecordRequiresAnExplicitAcknowledgementAndSuccessfulWrite() {
        val bad = "{invalid"
        val disk = Store().apply { value = bad }; val j = journal(disk)
        assertEquals(PhoneTaskJournal.STORAGE_MESSAGE, j.refusal())
        assertEquals("corrupt", j.status()["state"])
        val token = j.status()["batchToken"] as String
        assertFalse(j.retryStorage())
        assertFalse(j.acknowledge("stale"))
        assertEquals(0, disk.writes)
        disk.fail = true
        assertFalse(j.acknowledge(token))
        assertEquals(bad, disk.value)
        assertEquals(token, j.status()["batchToken"])
        assertEquals("writeFailed", j.status()["error"])
        disk.fail = false
        assertTrue(j.acknowledge(token))
        assertFalse(j.acknowledge(token))
        assertNull(j.refusal())
        assertNull(journal(disk, processB).refusal())
    }

    @Test fun storageReadFailureStillRequiresARetryAndOffersNoRebuild() {
        var unavailable = true
        val j = PhoneTaskJournal({ if (unavailable) error("disk unavailable") else null }, { error("unexpected write") }, processA)
        assertFalse(j.load())
        assertEquals("loadFailed", j.status()["error"])
        assertNull(j.status()["batchToken"])
        unavailable = false
        assertTrue(j.retryStorage())
    }

    @Test fun unchangedOwnerTokenDoesNotWriteTwiceAndLateClearCannotRemoveSuccessor() {
        val disk = Store(); val j = journal(disk); val first = record(j)
        assertTrue(j.mark(first)); assertTrue(j.mark(first)); assertEquals(1, disk.writes)
        assertTrue(j.clear(first)); val next = record(j); assertTrue(j.mark(next))
        assertTrue(j.clear(first))
        assertEquals(next.token, (((Json.parse(disk.value!!) as Map<*, *>)["records"] as List<*>).single() as Map<*, *>)["token"])
    }

    @Test fun recordBudgetIsJointAndNewProcessReclaimsOldRecords() {
        val disk = Store(); val a = journal(disk)
        repeat(256) { assertTrue(a.mark(record(a))) }
        assertFalse(a.mark(record(a)))
        val b = journal(disk, processB); b.load()
        assertEquals(0, b.status()["count"])
        assertTrue(b.mark(record(b)))
    }
}
