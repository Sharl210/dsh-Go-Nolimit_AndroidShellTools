package io.github.ccch1mneyyy.dsh_app.phone.shell

/**
 * Configured ceilings for one Android Shell command.
 *
 * These are settings the user owns, not protocol limits: whatever the user enters is what
 * applies. There is deliberately no hard maximum — a bigger value never becomes "invalid".
 */
data class ShellLimits(
    val maxCommandBytes: Int = ShellProtocol.DEFAULT_COMMAND_BYTES,
    val maxTimeoutMs: Long = ShellProtocol.DEFAULT_TIMEOUT_MS,
    val maxOutputBytes: Int = ShellProtocol.MAX_OUTPUT_BYTES,
) {
    companion object {
        /**
         * Only guards values that cannot mean anything at all (zero or negative). Anything a
         * user can type into the limits page is accepted as entered.
         */
        fun valid(value: ShellLimits): Boolean = value.maxCommandBytes > 0 &&
            value.maxTimeoutMs > 0 && value.maxOutputBytes > 0
    }
}

/** Deliberately independent of the virtual-display protocol. */
object ShellProtocol {
    const val REVISION = "dsh.android-shell.v1"
    const val TAG = "dsh.android-shell"
    const val DEFAULT_TIMEOUT_MS = 240_000L
    const val MAX_OUTPUT_BYTES = 64 * 1024
    const val DEFAULT_COMMAND_BYTES = 40 * 1024
    const val RPC_TIMEOUT_MS = 5_000L

    /** ADB carries length-prefixed frames over a stream, so only memory bounds a reply. */
    const val ADB_FRAME_BYTES = 8 * 1024 * 1024

    /** Shizuku replies travel in one Binder transaction; the platform ceiling is about 1 MiB. */
    const val BINDER_FRAME_BYTES = 256 * 1024

    fun frameBytes(backend: String): Int =
        if (backend == "adb") ADB_FRAME_BYTES else BINDER_FRAME_BYTES

    /**
     * A capture budget the transport can actually return in one reply. The user's own budget
     * wins whenever it fits; otherwise the reply is capped and the caller is told the real
     * figure, instead of the command being refused.
     */
    fun clampOutput(maxOutputBytes: Int, frameBytes: Int): Pair<Int, String?> =
        if (maxOutputBytes <= frameBytes) maxOutputBytes to null
        else frameBytes to
            "maxOutputBytes=$maxOutputBytes 超过该通道单次返回上限 $frameBytes，本次按 $frameBytes 截断。" + // l10n:keep agent tool result
            "下次请直接填不超过 $frameBytes 的值（对应设置项 maxOutputBytes）。" // l10n:keep agent tool result

    /**
     * Only content that cannot be executed or approved meaningfully is refused. Length is a
     * reported budget, never a rejection: a long command still runs.
     */
    fun commandError(command: String): String? = when {
        command.isBlank() -> "invalidCommand"
        command.any { c ->
            (c.code in 0..31 && c != '\n' && c != '\r' && c != '\t') ||
                c.code in 127..159 || c.code in 0x202a..0x202e || c.code in 0x2066..0x2069 ||
                c.code == 0x061c || c.code == 0x200e || c.code == 0x200f
        } -> "invalidCommand"
        else -> null
    }

    /**
     * Clamps a requested timeout into the configured range instead of refusing it. Returns the
     * timeout to use plus a notice when the request had to be adjusted.
     */
    fun clampTimeout(timeoutMs: Long, maxTimeoutMs: Long): Pair<Long, String?> = when {
        timeoutMs > maxTimeoutMs -> maxTimeoutMs to
            "timeout_ms=$timeoutMs 超出当前上限 $maxTimeoutMs，已按 $maxTimeoutMs 执行。" + // l10n:keep agent tool result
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
