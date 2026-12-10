package io.github.ccch1mneyyy.dsh_app.phone

import io.github.ccch1mneyyy.dsh_app.phone.shell.ShellLimits
import io.github.ccch1mneyyy.dsh_app.phone.shell.ShellProtocol

/** The native backend is selected only by App settings, never by model arguments. */
fun interface PhoneShellExecutor {
    fun execute(ownerId: Long, command: String, timeoutMs: Long, stillWanted: () -> Boolean,
                confirm: (String, Int) -> Decision): Map<String, Any?>
}

/** A separate grant: UI app/task waivers deliberately have no effect here. */
object PhoneAndroidShell {
    const val DEFAULT_TIMEOUT_MS = ShellProtocol.DEFAULT_TIMEOUT_MS

    /** 本轮允许 key for shell commands (they have no target app). */
    const val GRANT = "android-shell"

    /**
     * A parsed command plus the adjustments applied to it.
     *
     * [notices] is always reported back to the caller, so a downgraded field is visible in the
     * result instead of turning the whole command into an error.
     */
    data class Request(val command: String, val timeoutMs: Long, val notices: List<String> = emptyList())

    /**
     * A timeout or byte ceiling outside the configured range is clamped and reported.
     * The optional description is caller metadata and is never used for execution or approval.
     */
    fun parse(args: Args, limits: ShellLimits = ShellLimits()): Request? {
        if (!ShellLimits.valid(limits) || !args.onlyKeys("command", "timeout_ms", "description")) return null
        if (args.provided("description") && args.strictText("description") == null) return null
        val command = args.strictText("command") ?: return null
        if (!validCommand(command)) return null
        val notices = mutableListOf<String>()
        val commandBytes = command.toByteArray(Charsets.UTF_8).size
        if (commandBytes > limits.maxCommandBytes) {
            notices += "command 有 $commandBytes 字节，超过当前上限 ${limits.maxCommandBytes}，已照常执行。" + // l10n:keep agent tool result
                "下次可把上限调高（设置项 maxCommandBytes），或拆成多条命令。" // l10n:keep agent tool result
        }
        val requested = if (args.provided("timeout_ms")) args.strictInt("timeout_ms")?.toLong() ?: return null
            else DEFAULT_TIMEOUT_MS
        val (timeout, notice) = ShellProtocol.clampTimeout(requested, limits.maxTimeoutMs)
        if (notice != null) notices += notice
        return Request(command, timeout, notices)
    }

    /** Blank and hidden control characters are refused; length is the user's own budget. */
    fun validCommand(command: String): Boolean = command.isNotBlank() && command.none {
        (it.code < 32 && it !in "\n\r\t") || it.code in 0x7f..0x9f ||
            it.code == 0x061c || it.code in 0x200e..0x200f || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069
    }

    fun failure(code: String): Map<String, Any?> = linkedMapOf(
        "started" to false, "backend" to null, "uid" to null, "exitCode" to null,
        "stdout" to "", "stderr" to "", "timedOut" to false, "cancelled" to (code == "cancelled"),
        "truncated" to false, "errorCode" to code,
    )

    /** Shell grants are per command; unavailable or unanswered UI is not a user denial. */
    fun confirmationError(decision: Decision): String? = when (decision) {
        Decision.ALLOW_ONCE, Decision.ALLOW_APP_FOR_TASK -> null
        Decision.UNAVAILABLE -> "confirmationUnavailable"
        Decision.TIMEOUT -> "confirmationTimeout"
        Decision.STOP -> "cancelled"
        else -> "confirmationDenied"
    }

    fun run(request: Request, owner: PhoneTasks.Owner, tasks: PhoneTasks, scope: SerialWorker.Scope,
            executor: PhoneShellExecutor?, enabled: () -> Boolean, locked: () -> Boolean,
            gate: () -> UserGate?, ui: PhoneUiText): Map<String, Any?> {
        fun live() = tasks.isCurrent(owner) && !tasks.isPaused && enabled() && !locked() &&
            !Thread.currentThread().isInterrupted
        // 通道未开启 / 锁屏 / 本轮已结束 refuse this one command; they never end the turn.
        if (!enabled()) return failure("disabled")
        if (locked()) return failure("locked")
        if (!tasks.isCurrent(owner) || tasks.isPaused || Thread.currentThread().isInterrupted) return failure("stopped")
        if (executor == null) return failure("unsupported")
        val result = executor.execute(owner.taskId, request.command, request.timeoutMs, ::live) { backend, uid ->
            if (!live()) Decision.STOP
            else if (!(backend == "adb" && uid == 2000 || backend == "shizuku" && uid in setOf(0, 2000) || backend == "root" && uid == 0)) Decision.DENY
            else if (tasks.hasGrant(null, GRANT)) Decision.ALLOW_ONCE
            else {
                val prompt = ConfirmRequest(
                    ui.get("phone_shell_confirm",
                        "执行 Android 系统命令（%1\$s，UID %2\$s）。这可能修改系统或应用数据；屏幕操作的免确认不适用：\n\n%3\$s",
                        backend, uid.toString(), request.command), // l10n:keep test default
                    appLabel = null, packageName = null, firstInApp = false, owner = owner,
                )
                val decision = scope.userWait { if (live()) gate()?.confirm(prompt) ?: Decision.UNAVAILABLE else Decision.STOP }
                if (decision == Decision.ALLOW_APP_FOR_TASK) tasks.confirmIfCurrent(owner, grant = PhoneTasks.grantKey(null, GRANT))
                if (live()) decision else Decision.STOP
            }
        }
        val reported = if (result["errorCode"] == "confirmationTimeout")
            result + ("message" to "用户未回应确认卡；命令没有执行。") // l10n:keep agent tool result
        else result
        if (request.notices.isEmpty()) return reported
        // Downgraded values travel with the result instead of failing the command.
        val existing = (reported["limits"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        return reported + ("limits" to existing + request.notices)
    }
}
