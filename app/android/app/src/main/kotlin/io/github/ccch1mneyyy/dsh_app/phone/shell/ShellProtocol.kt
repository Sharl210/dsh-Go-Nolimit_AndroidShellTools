package io.github.ccch1mneyyy.dsh_app.phone.shell

/**
 * Configured ceilings for one Android Shell command.
 *
 * The user owns these numbers: whatever the limits page stores is what applies. The only
 * guard is that a stored value cannot be zero or negative, and anything above the program's
 * own ceiling is clamped and reported rather than rejected.
 */
data class ShellLimits(
    val maxCommandBytes: Int = ShellProtocol.DEFAULT_COMMAND_BYTES,
    val maxTimeoutMs: Long = ShellProtocol.DEFAULT_TIMEOUT_MS,
    val maxOutputBytes: Int = ShellProtocol.MAX_OUTPUT_BYTES,
) {
    companion object {
        fun valid(value: ShellLimits): Boolean = value.maxCommandBytes > 0 &&
            value.maxTimeoutMs > 0 && value.maxOutputBytes > 0
    }
}

/** Deliberately independent of the virtual-display protocol. */
object ShellProtocol {
    const val REVISION = "dsh.android-shell.v1"
    const val TAG = "dsh.android-shell"
    const val DEFAULT_TIMEOUT_MS = 240_000L
    const val DEFAULT_COMMAND_BYTES = 40 * 1024
    const val MAX_OUTPUT_BYTES = 64 * 1024
    const val RPC_TIMEOUT_MS = 5_000L

    /**
     * The program's own ceiling. Far above anything daily use reaches, so a normal setting
     * never hits it, but it stays a real number the app can state and enforce.
     */
    const val HARD_MAX_COMMAND_BYTES = 1024 * 1024
    const val HARD_MAX_TIMEOUT_MS = 24 * 60 * 60 * 1000L
    const val HARD_MAX_OUTPUT_BYTES = 8 * 1024 * 1024

    /** Keeps a stored setting executable: non-positive falls back, oversized is clamped. */
    fun clampLimits(value: ShellLimits): ShellLimits = ShellLimits(
        maxCommandBytes = if (value.maxCommandBytes > 0) minOf(value.maxCommandBytes, HARD_MAX_COMMAND_BYTES)
            else DEFAULT_COMMAND_BYTES,
        maxTimeoutMs = if (value.maxTimeoutMs > 0) minOf(value.maxTimeoutMs, HARD_MAX_TIMEOUT_MS)
            else DEFAULT_TIMEOUT_MS,
        maxOutputBytes = if (value.maxOutputBytes > 0) minOf(value.maxOutputBytes, HARD_MAX_OUTPUT_BYTES)
            else MAX_OUTPUT_BYTES,
    )

    /**
     * Only content that cannot be executed or approved meaningfully is refused. Length is a
     * reported budget, never a rejection: a long command still runs.
     */
    fun commandError(command: String): String? = when {
        command.isBlank() -> "invalidCommand"
        command.any { c ->
            (c.code in 0..31 && c != '\n' && c != '\r' && c != '\t') ||
                c.code in 127..159 || c.code in 0x202a..0x202e || c.code in 0x2066..0x2069 ||
                c.code == 0x061c || c.code in 0x200e..0x200f
        } -> "invalidCommand"
        else -> null
    }

    /**
     * Clamps a requested timeout into the configured range instead of refusing it. Returns the
     * timeout to use plus a notice when the request had to be adjusted.
     */
    fun clampTimeout(timeoutMs: Long, maxTimeoutMs: Long): Pair<Long, String?> = when {
        timeoutMs > maxTimeoutMs -> maxTimeoutMs to
            "timeout_ms=$timeoutMs 超过当前上限 $maxTimeoutMs，已按 $maxTimeoutMs 执行。" + // l10n:keep agent tool result
            "下次请直接填 $maxTimeoutMs（上限可在 Android Shell 的执行限制里调整，对应设置项 maxTimeoutMs）。" // l10n:keep agent tool result
        timeoutMs < 1 -> DEFAULT_TIMEOUT_MS to
            "timeout_ms=$timeoutMs 不是有效正数，已按默认 $DEFAULT_TIMEOUT_MS 执行。" + // l10n:keep agent tool result
            "下次请填 1 到 $maxTimeoutMs 之间的值。" // l10n:keep agent tool result
        else -> timeoutMs to null
    }

    fun validUid(backend: String, uid: Int): Boolean = when (backend) {
        "adb" -> uid == 2000
        "shizuku" -> uid == 2000 || uid == 0
        "root" -> uid == 0
        else -> false
    }

    fun failure(code: String, started: Boolean = false): Map<String, Any?> = mapOf(
        "ok" to false, "started" to started, "errorCode" to code,
        "stdout" to "", "stderr" to "", "exitCode" to null,
        "timedOut" to (code == "timeout"), "cancelled" to (code == "cancelled"), "truncated" to false,
    )
}

internal data class ShellSnapshot(
    val jobId: String,
    val started: Boolean,
    val done: Boolean,
    val stdout: String,
    val stderr: String,
    val exitCode: Int?,
    val timedOut: Boolean,
    val cancelled: Boolean,
    val truncated: Boolean,
    val errorCode: String?,
    val notices: List<String> = emptyList(),
) {
    fun map(): Map<String, Any?> = mapOf(
        "ok" to (errorCode == null), "jobId" to jobId, "started" to started,
        "done" to done, "stdout" to stdout, "stderr" to stderr,
        "exitCode" to exitCode, "timedOut" to timedOut,
        "cancelled" to cancelled, "truncated" to truncated, "errorCode" to errorCode,
        "limits" to notices,
    )
}
