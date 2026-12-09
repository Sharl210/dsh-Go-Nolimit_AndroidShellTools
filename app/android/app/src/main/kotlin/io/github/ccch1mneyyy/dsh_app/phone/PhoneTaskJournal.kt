package io.github.ccch1mneyyy.dsh_app.phone

import java.util.UUID

/** The logical interruption record only. No payload, replay or physical-resource receipts.
 * Its storage lock never calls Tasks, the registry, listeners or UI. status() is memory-only. */
class PhoneTaskJournal(
    private val read: () -> String?,
    private val commit: (String) -> Boolean,
    private val processInstance: String = PROCESS_INSTANCE,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    class Record internal constructor(val token: String, val process: String,
        val taskId: Long, val lifecycle: Long, val startedAt: Long)
    private val lock = Any()
    private var loaded = false
    private var attempted = false
    private var records = emptyList<Record>()
    private val failedClears = mutableSetOf<String>()
    private var corruptToken: String? = null
    private var error: String? = null
    @Volatile private var summary: Map<String, Any?> = mapOf(
        "version" to 1, "state" to "loading", "count" to 0, "batchToken" to null, "error" to null)

    fun status(): Map<String, Any?> = summary
    fun record(owner: PhoneTasks.Owner) = Record(UUID.randomUUID().toString(), processInstance,
        owner.taskId, owner.lifecycle, clock())

    fun load(): Boolean = synchronized(lock) { loadLocked() }
    private fun loadLocked(): Boolean {
        if (loaded) return true
        if (attempted) return false
        attempted = true
        val raw = try { read() } catch (_: Exception) { error = "loadFailed"; publish(); return false }
        return try {
            records = if (raw == null) emptyList() else decode(raw)
            loaded = true
            error = null
            if (records.any { it.process != processInstance }) discardPreviousProcessRecords()
            else { publish(); true }
        } catch (_: Exception) {
            corruptToken = UUID.randomUUID().toString()
            error = null
            publish()
            false
        }
    }

    /** Runs on the bridge call thread, before Begin/prepare and outside all task locks. */
    fun refusal(): String? = synchronized(lock) {
        if (!loadLocked() || error != null) STORAGE_MESSAGE else null
    }

    fun mark(record: Record): Boolean = synchronized(lock) {
        if (!loadLocked() || error != null) return false
        if (records.any { it.token == record.token }) return true
        if (records.size >= 256) { error = "writeFailed"; publish(); return false }
        write(records + record)
    }

    /** Caller has proved this exact scope's body and strict cleanup finished. Even an unconfirmed
     * mark is removed with a real commit: a failed prior write is not evidence of absence. */
    fun clear(record: Record): Boolean = synchronized(lock) {
        if (!loadLocked()) return false
        val ok = write(records.filterNot { it.token == record.token })
        if (ok) failedClears.remove(record.token) else failedClears.add(record.token)
        error = if (ok && failedClears.isEmpty()) null else "writeFailed"
        publish()
        ok
    }

    fun acknowledge(token: String): Boolean = synchronized(lock) {
        if (token == corruptToken) {
            val ok = persist(emptyList())
            if (ok) { loaded = true; corruptToken = null }
            error = if (ok) null else "writeFailed"
            publish()
            return ok
        }
        false
    }

    /** Retry a failed read or write, including cleanup of stale process records. */
    fun retryStorage(): Boolean = synchronized(lock) {
        if (corruptToken != null) return false
        if (!loaded) { attempted = false; return loadLocked() }
        if (error == null) true
        else if (records.any { it.process != processInstance }) discardPreviousProcessRecords()
        else write(records)
    }

    /** Old process records hold no live owners. Drop only their bookkeeping, without replaying work. */
    private fun discardPreviousProcessRecords(): Boolean = write(records.filter { it.process == processInstance })

    private fun persist(next: List<Record>): Boolean = try {
        commit(Json.write(mapOf("version" to 1, "records" to next.map { r -> mapOf(
            "token" to r.token, "processInstance" to r.process, "taskId" to r.taskId,
            "lifecycle" to r.lifecycle, "startedAt" to r.startedAt) })))
    } catch (_: Exception) { false }

    private fun write(next: List<Record>): Boolean {
        val ok = persist(next)
        if (ok) { records = next; error = if (failedClears.isEmpty()) null else "writeFailed" } else error = "writeFailed"
        publish()
        return ok
    }

    private fun publish() {
        val oldCount = records.count { it.process != processInstance }
        val state = when {
            corruptToken != null -> "corrupt"
            error != null -> "error"
            loaded -> "ready"
            else -> "loading"
        }
        summary = mapOf("version" to 1, "state" to state, "count" to oldCount,
            "batchToken" to corruptToken, "error" to error)
    }

    private fun decode(raw: String): List<Record> {
        val root = Json.parse(raw) as? Map<*, *> ?: error("format")
        require(root.keys == setOf("version", "records") && root["version"] == 1L)
        val list = root["records"] as? List<*> ?: error("records")
        require(list.size <= 256)
        val decoded = list.map { item ->
            val m = item as? Map<*, *> ?: error("record")
            require(m.keys == setOf("token", "processInstance", "taskId", "lifecycle", "startedAt"))
            fun uuid(key: String): String = (m[key] as? String)?.takeIf {
                runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
            } ?: error("uuid")
            fun number(key: String): Long = (m[key] as? Long)?.takeIf { it >= 0 } ?: error("number")
            Record(uuid("token"), uuid("processInstance"), number("taskId"), number("lifecycle"), number("startedAt"))
        }
        require(decoded.map { it.token }.distinct().size == decoded.size)
        return decoded
    }

    companion object {
        private val PROCESS_INSTANCE = UUID.randomUUID().toString()
        // l10n:keep agent storage result
        const val STORAGE_MESSAGE = "无法保存或读取任务状态，本次未执行。请在手机操控页重试保存或读取。"
    }
}
