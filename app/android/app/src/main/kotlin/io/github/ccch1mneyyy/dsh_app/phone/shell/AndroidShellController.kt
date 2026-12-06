package io.github.ccch1mneyyy.dsh_app.phone.shell

import android.content.Context
import io.github.ccch1mneyyy.dsh_app.phone.Decision
import io.github.ccch1mneyyy.dsh_app.phone.PhoneAndroidShell
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Opt-in shell capability, independent of screen-control configuration and confirmation modes. */
class AndroidShellController(context: Context, private val onChanged: () -> Unit = {}) {
    private val context = context.applicationContext
    private val preferences = this.context.getSharedPreferences("android-shell-v1", Context.MODE_PRIVATE)
    private val policy = ShellPolicy(this.context)
    private val root = RootShellBackend()
    private val guard = Any()
    private var enabled = preferences.getBoolean("enabled", false)
    private var backend = preferences.getString("backend", "root").takeIf { it == "adb" || it == "shizuku" || it == "root" } ?: "root"
    private var generation = 0L
    private var setupBusy = false
    private var active: Lease? = null
    @Volatile private var readyLink: ShellLink? = null
    private val adb = ShellAdbBackend(this.context, onChanged)
    private val shizuku = ShellShizukuBackend(this.context, onChanged)

    private class Lease(val ownerId: Long, val generation: Long, val backend: String) {
        val id = UUID.randomUUID().toString()
        @Volatile var cancelled = false
        @Volatile var link: ShellLink? = null
        var sent = false
    }

    fun status(): Map<String, Any?> {
        val config = synchronized(guard) { enabled to backend }
        val shizukuStatus = shizuku.status()
        val adbStatus = adb.status()
        val link = readyLink?.takeIf { it.backend == config.second && it.alive() &&
            (config.second != "shizuku" || shizukuStatus["granted"] == true) }
        val reason = when {
            !config.first -> "disabled"
            link != null -> null
            config.second == "root" && root.status()["connected"] == true -> null
            config.second == "root" -> "rootNotConnected"
            config.second == "shizuku" && shizukuStatus["installed"] != true -> "shizukuMissing"
            config.second == "shizuku" && shizukuStatus["running"] != true -> "shizukuStopped"
            config.second == "shizuku" && shizukuStatus["granted"] != true -> "permissionRequired"
            config.second == "adb" && adbStatus["paired"] != true -> "adbNotPaired"
            else -> "notConnected"
        }
        val limitConfig = policy.limits()
        return mapOf(
            "v" to 1, "enabled" to config.first, "backend" to config.second,
            "ready" to (config.first && link != null || config.first && config.second == "root" && root.status()["connected"] == true),
            "uid" to (if (config.second == "root") root.status()["uid"] else link?.uid),
            "reasonCode" to reason, "shizuku" to shizukuStatus, "adb" to adbStatus,
            "root" to root.status(), "policy" to policy.status(),
            "limits" to mapOf("defaultTimeoutMs" to ShellProtocol.DEFAULT_TIMEOUT_MS,
                "maxTimeoutMs" to limitConfig.maxTimeoutMs, "maxOutputBytes" to limitConfig.maxOutputBytes,
                "maxCommandBytes" to limitConfig.maxCommandBytes),
        )
    }

    /** Refresh an already-authorized backend without starting setup or pairing flows. */
    fun refreshAuthorizedConnection() {
        val selection = synchronized(guard) {
            if (!enabled || setupBusy || active != null) return
            backend
        }
        when (selection) {
            "root" -> if (root.status()["connected"] != true) connectRoot()
            "shizuku" -> {
                val state = shizuku.status()
                if (state["running"] == true && state["granted"] == true) connect()
            }
            "adb" -> if (adb.status()["paired"] == true) connect()
        }
    }


    fun configurePolicy(mode: String?, rules: List<String>?): Map<String, Any?> = policy.configure(mode, rules)

    fun configureLimits(limits: ShellLimits): Map<String, Any?> = policy.configureLimits(limits)

    fun shellLimits(): ShellLimits = policy.limits()

    fun resetDangerousRules(): Map<String, Any?> = policy.resetRules()

    fun connectRoot(): Map<String, Any?> {
        val selection = synchronized(guard) {
            if (!enabled || backend != "root") return mapOf("ok" to false, "errorCode" to "disabled") + status()
            if (setupBusy || active != null) return mapOf("ok" to false, "errorCode" to "busy") + status()
            setupBusy = true
            generation
        }
        val connected = try {
            root.connect { synchronized(guard) { enabled && backend == "root" && generation == selection } }
        } finally {
            synchronized(guard) { setupBusy = false }
            onChanged()
        }
        return status() + mapOf("ok" to connected, "errorCode" to if (connected) null else "rootUnavailable")
    }

    fun configure(enabled: Boolean, backend: String): Map<String, Any?> {
        if (backend != "shizuku" && backend != "adb" && backend != "root") return mapOf("ok" to false, "errorCode" to "invalidArguments")
        val changed = synchronized(guard) {
            if (this.enabled == enabled && this.backend == backend) false else {
                this.enabled = enabled; this.backend = backend; ++generation
                active?.cancelled = true
                readyLink = null
                preferences.edit().putBoolean("enabled", enabled).putString("backend", backend).apply()
                true
            }
        }
        if (changed) { adb.disconnect(); shizuku.disconnect(); root.disconnect(); onChanged() }
        return status() + mapOf("ok" to true, "errorCode" to null)
    }

    fun requiresConfirmation(command: String): Boolean = policy.shouldConfirm(command)

    fun executeRoot(command: String, timeoutMs: Long, wanted: () -> Boolean): Map<String, Any?> =
        root.execute(command, timeoutMs, policy.limits(), wanted)

    fun requestShizukuPermission(): Boolean = shizuku.requestPermission()
    fun startAdbPairing(): Map<String, Any?> = adb.startPairing()

    fun pairAdb(code: String, port: Int?): Map<String, Any?> {
        val ticket = synchronized(guard) {
            if (setupBusy || active != null) return mapOf("ok" to false, "errorCode" to "busy")
            setupBusy = true; generation
        }
        return try { adb.pair(code, port) { synchronized(guard) { generation == ticket } } }
        finally { synchronized(guard) { setupBusy = false }; onChanged() }
    }

    /** Explicit setup only. status/configure never start a privileged process. */
    fun connect(port: Int? = null): Map<String, Any?> {
        val selection = synchronized(guard) {
            if (!enabled) return mapOf("ok" to false, "errorCode" to "disabled")
            if (setupBusy || active != null) return mapOf("ok" to false, "errorCode" to "busy")
            setupBusy = true; generation to backend
        }
        val wanted = { synchronized(guard) { enabled && generation == selection.first && backend == selection.second } }
        return try {
            val connection = connection(selection.second, port, wanted)
            val link = connection.link ?: return mapOf("ok" to false, "errorCode" to connection.errorCode)
            if (!wanted()) { link.close(); return mapOf("ok" to false, "errorCode" to "cancelled") }
            readyLink = link
            status() + mapOf("ok" to true, "errorCode" to null)
        } finally { synchronized(guard) { setupBusy = false }; onChanged() }
    }

    fun execute(
        ownerId: Long,
        command: String,
        timeoutMs: Long,
        stillWanted: () -> Boolean,
        confirm: (backend: String, uid: Int) -> Decision,
    ): Map<String, Any?> {
        val limits = policy.limits()
        ShellProtocol.commandError(command)?.let { return ShellProtocol.failure(it) }
        val (bounded, timeoutNotice) = ShellProtocol.clampTimeout(timeoutMs, limits.maxTimeoutMs)
        val lease = synchronized(guard) {
            if (!enabled) return ShellProtocol.failure("disabled")
            if (setupBusy || active != null) return ShellProtocol.failure("busy")
            Lease(ownerId, generation, backend).also { active = it }
        }
        fun wanted(): Boolean = runCatching { stillWanted() }.getOrDefault(false) && synchronized(guard) {
            active === lease && !lease.cancelled && enabled && generation == lease.generation && backend == lease.backend
        }
        var restoreInterrupt = false
        try {
            if (!wanted()) return result(lease, ShellProtocol.failure("cancelled"))
            if (lease.backend == "root") {
                // Chat can submit its first job without opening the settings page.
                if (root.status()["connected"] != true && !root.connect(::wanted)) {
                    val code = if (wanted()) "rootUnavailable" else "cancelled"
                    return result(lease, ShellProtocol.failure(code))
                }
                if (!wanted()) return result(lease, ShellProtocol.failure("cancelled"))
                if (requiresConfirmation(command)) {
                    val decision = confirm("root", 0)
                    PhoneAndroidShell.confirmationError(decision)?.let { return result(lease, ShellProtocol.failure(it)) }
                }
                if (!wanted()) return result(lease, ShellProtocol.failure("cancelled"))
                lease.sent = true
                return result(lease, withNotice(executeRoot(command, bounded, ::wanted), timeoutNotice))
            }
            val connection = connection(lease.backend, null, ::wanted)
            val link = connection.link ?: return result(lease, ShellProtocol.failure(connection.errorCode ?: "connectFailed"))
            lease.link = link
            if (!wanted()) return result(lease, ShellProtocol.failure("cancelled"))
            // Read real UID on this very channel before every confirmation, not from provider status.
            if (!link.probe()) { link.close(); return result(lease, ShellProtocol.failure("identityChanged")) }
            readyLink = link
            val decision = if (requiresConfirmation(command)) confirm(lease.backend, link.uid) else Decision.ALLOW_ONCE
            if (!wanted()) return result(lease, ShellProtocol.failure("cancelled"))
            PhoneAndroidShell.confirmationError(decision)?.let { return result(lease, ShellProtocol.failure(it)) }
            var response = link.call(mapOf("op" to "start", "jobId" to lease.id,
                "command" to command, "timeoutMs" to bounded, "uid" to link.uid,
                "maxCommandBytes" to limits.maxCommandBytes, "maxTimeoutMs" to limits.maxTimeoutMs,
                "maxOutputBytes" to limits.maxOutputBytes)) {
                wanted() && synchronized(guard) {
                    if (active !== lease || lease.cancelled || generation != lease.generation || !enabled) false
                    else { lease.sent = true; true }
                }
            }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(bounded + 2_000)
            var stopSent = false
            while (response["jobId"] == lease.id && response["done"] != true) {
                if (!wanted() && !stopSent) {
                    link.call(mapOf("op" to "cancel", "jobId" to lease.id))
                    stopSent = true
                }
                if (System.nanoTime() > deadline) {
                    runCatching { link.call(mapOf("op" to "cancel", "jobId" to lease.id)) }
                    link.close()
                    return result(lease, ShellProtocol.failure("cleanupFailed", started = true))
                }
                try { Thread.sleep(50) } catch (_: InterruptedException) {
                    restoreInterrupt = true; lease.cancelled = true
                }
                response = link.call(mapOf("op" to "poll", "jobId" to lease.id))
            }
            if (response["errorCode"] == "outputIncomplete") link.close()
            return result(lease, withNotice(response, timeoutNotice))
        } catch (_: Exception) {
            val mayHaveStarted = synchronized(guard) { lease.cancelled = true; lease.sent }
            lease.link?.close()
            return result(lease, ShellProtocol.failure("transportLost", started = mayHaveStarted))
        } finally {
            synchronized(guard) { if (active === lease) active = null }
            if (restoreInterrupt) Thread.currentThread().interrupt()
            onChanged()
        }
    }

    /** A downgraded field travels with the result so the caller can re-read the real ceiling. */
    private fun withNotice(values: Map<String, Any?>, notice: String?): Map<String, Any?> {
        if (notice == null) return values
        val existing = (values["limits"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        return values + ("limits" to existing + notice)
    }

    private fun result(lease: Lease, values: Map<String, Any?>): Map<String, Any?> =
        values + mapOf("backend" to lease.backend, "uid" to (values["uid"] ?: lease.link?.uid?.takeIf { it >= 0 }))

    private fun connection(backend: String, port: Int?, wanted: () -> Boolean): ShellConnection =
        if (backend == "adb") adb.connect(port, wanted) else shizuku.connect(wanted)

    fun cancel(ownerId: Long) {
        val lease = synchronized(guard) {
            active?.takeIf { it.ownerId == ownerId }?.also { it.cancelled = true }
        } ?: return
        if (lease.link == null) {
            if (lease.backend == "adb") adb.disconnect() else if (lease.backend == "shizuku") shizuku.disconnect() else root.disconnect()
        } else cancelRemote(lease)
    }

    fun cancelAll() {
        val lease = synchronized(guard) {
            ++generation
            readyLink = null
            active?.also { it.cancelled = true }
        }
        if (lease != null) cancelRemote(lease)
        adb.disconnect(); shizuku.disconnect(); root.disconnect(); onChanged()
    }

    private fun cancelRemote(lease: Lease) {
        val link = lease.link ?: return
        Thread({
            runCatching { link.call(mapOf("op" to "cancel", "jobId" to lease.id)) }
                .onFailure { link.close() }
        }, "dsh-shell-cancel").apply { isDaemon = true; start() }
    }
}
