package io.github.ccch1mneyyy.dsh_app.phone

import io.github.ccch1mneyyy.dsh_app.phone.shell.ShellLimits
import io.github.ccch1mneyyy.dsh_app.phone.shell.ShellProtocol
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

/** Real parser, Core, Tasks and session admission; only native execution and UI are fakes. */
class PhoneAndroidShellTest {
    private class Fixture : AutoCloseable {
        val tasks = PhoneTasks()
        val log = ActionLog()
        var enabled = true
        var locked = false
        var gateAvailable = true
        var backendAvailable = true
        var backend = "shizuku"
        var uid = 2000
        var policies = PhonePolicies()
        var decision = Decision.ALLOW_ONCE
        var beforeConfirm: () -> Unit = {}
        var onConfirm: (ConfirmRequest) -> Unit = {}
        var afterConfirm: () -> Unit = {}
        var result: Map<String, Any?> = receipt()
        var shellLimits = ShellLimits()
        var executorCalls = 0
        var dispatches = 0
        var capturedOwner: Long? = null
        var capturedCommand: String? = null
        var capturedTimeout: Long? = null
        var capturedLive: (() -> Boolean)? = null
        val asks = mutableListOf<ConfirmRequest>()
        val statuses = mutableListOf<String?>()
        val executor = PhoneShellExecutor { ownerId, command, timeoutMs, stillWanted, confirm ->
            executorCalls++
            capturedOwner = ownerId
            capturedCommand = command
            capturedTimeout = timeoutMs
            capturedLive = stillWanted
            beforeConfirm()
            val decision = confirm(backend, uid)
            afterConfirm()
            val error = PhoneAndroidShell.confirmationError(decision)
            if (!stillWanted()) PhoneAndroidShell.failure("cancelled")
            else if (error != null) PhoneAndroidShell.failure(error)
            else { dispatches++; result }
        }
        val env = object : PhoneEnv {
            override fun enabled() = this@Fixture.enabled
            override fun policies() = this@Fixture.policies
            override fun isLocked() = locked
            override fun androidShell() = executor.takeIf { backendAvailable }
            override fun androidShellLimits() = shellLimits
            override fun gate() = if (!gateAvailable) null else object : UserGate {
                override fun confirm(request: ConfirmRequest): Decision {
                    asks += request
                    onConfirm(request)
                    return decision
                }
                override fun handoff(reason: String, timeoutMs: Long): HandoffResult = error("unexpected handoff")
                override fun status(text: String?) { statuses += text }
            }
            override fun driver(screen: PhoneScreen): PhoneDriver? = error("shell must not read a screen")
            override fun a11yState(): A11yState = error("shell must not require accessibility")
            override fun backgroundUnavailable(): String = error("shell must not use a display backend")
            override fun system(): SystemApi = error("shell must not resolve an application")
            override fun zone() = ZoneId.of("UTC")
            override fun notifyFix(kind: String) = error("shell must not request accessibility")
        }
        val core = PhoneCore(env, tasks, log)
        fun call(command: String = "printf test", extra: Map<String, Any?> = emptyMap()) =
            core.call(PhoneToolCatalog.ANDROID_SHELL, mapOf("command" to command) + extra)
        fun direct(owner: PhoneTasks.Owner) = PhoneAndroidShell.run(
            PhoneAndroidShell.Request("printf test", 100), owner, tasks, SerialWorker.Scope(),
            env.androidShell(), env::enabled, env::isLocked, env::gate, PhoneUiText.DEFAULT)
        override fun close() { core.worker.shutdown() }
    }

    private fun parse(command: Any?, extra: Map<String, Any?> = emptyMap(), limit: Int = ShellProtocol.DEFAULT_COMMAND_BYTES,
                      timeoutLimit: Long = ShellProtocol.DEFAULT_TIMEOUT_MS) =
        PhoneAndroidShell.parse(Args(mapOf("command" to command) + extra),
            ShellLimits(maxCommandBytes = limit, maxTimeoutMs = timeoutLimit))

    @Test fun parserPreservesTheEntireCommandAndUsesTheDefaultTimeout() {
        val command = " \tprintf '%s\n' 'a;b'\r\nprintf done\n "
        val request = checkNotNull(parse(command))
        assertEquals(command, request.command)
        assertEquals(240_000L, request.timeoutMs)
        assertEquals(100L, checkNotNull(parse("id", mapOf("timeout_ms" to 100))).timeoutMs)
        assertEquals(60_000L, checkNotNull(parse("id", mapOf("timeout_ms" to 60_000L))).timeoutMs)
    }

    @Test fun timeoutAboveTheCeilingIsClampedAndReportedRatherThanRefused() {
        val request = checkNotNull(parse("id", mapOf("timeout_ms" to 120_000L), timeoutLimit = 60_000L))
        assertEquals(60_000L, request.timeoutMs)
        assertEquals(1, request.notices.size)
        assertTrue(request.notices.single().contains("120000"))
        assertTrue(request.notices.single().contains("60000"))
        // At or under the ceiling nothing is reported.
        assertTrue(checkNotNull(parse("id", mapOf("timeout_ms" to 60_000L), timeoutLimit = 60_000L)).notices.isEmpty())
        // A timeout above the default but within an enlarged ceiling is honored verbatim.
        assertEquals(120_000L, checkNotNull(parse("id", mapOf("timeout_ms" to 120_000L), timeoutLimit = 600_000L)).timeoutMs)
    }

    @Test fun oversizedOrOverlongInputIsReportedInsteadOfRejected() {
        val over = "x".repeat(4097)
        val request = checkNotNull(parse(over, limit = 4096))
        assertEquals(over, request.command)
        assertTrue(request.notices.single().contains("4097"))
        assertTrue(checkNotNull(parse("x".repeat(4096), limit = 4096)).notices.isEmpty())
        // A user ceiling larger than any default is accepted as entered.
        assertTrue(checkNotNull(parse("x".repeat(100_000), limit = 200_000)).notices.isEmpty())
    }

    @Test fun commandRequiresARealNonblankStringAndOnlyDocumentedKeys() {
        for (command in listOf(null, true, 1, 1L, listOf("id"), "", " \t\r\n"))
            assertNull("must reject command=$command", parse(command))
        assertNull(PhoneAndroidShell.parse(Args(emptyMap())))
        for (key in listOf("backend", "uid", "background", "screen", "max_output_bytes", "confirm"))
            assertNull("must reject extra key $key", parse("id", mapOf(key to null)))
    }

    @Test fun nonNumericTimeoutIsStillRejectedAndNonPositiveOnesFallBack() {
        // Only values that are not integers at all remain a parse failure.
        for (timeout in listOf(null, true, "100", "[100]", " 100 ", 100.0, 100.5,
                Double.NaN, Double.POSITIVE_INFINITY))
            assertNull("must reject timeout=$timeout", parse("id", mapOf("timeout_ms" to timeout)))
        // Zero and negatives are budgets the caller got wrong, not syntax errors.
        for (timeout in listOf(-1, 0)) {
            val request = checkNotNull(parse("id", mapOf("timeout_ms" to timeout)))
            assertEquals(240_000L, request.timeoutMs)
            assertEquals(1, request.notices.size)
        }
    }

    @Test fun commandLimitCountsUtf8BytesRatherThanUtf16Characters() {
        // The configured limit is a byte budget: 40 KiB by default, caller-overridable.
        val limit = ShellProtocol.DEFAULT_COMMAND_BYTES
        assertEquals(40 * 1024, limit)
        assertNotNull(parse("x".repeat(limit)))
        assertNotNull(parse("x".repeat(limit + 1)))
        // Two bytes per character: the budget counts UTF-8 bytes, not UTF-16 units.
        assertTrue(checkNotNull(parse("\u00e9".repeat(limit / 2))).notices.isEmpty())
        assertTrue(checkNotNull(parse("\u00e9".repeat(limit / 2) + "x")).notices.isNotEmpty())
        val emoji = "\ud83d\ude00"
        assertTrue(checkNotNull(parse(emoji.repeat(limit / 4))).notices.isEmpty())
        assertTrue(checkNotNull(parse(emoji.repeat(limit / 4) + "x")).notices.isNotEmpty())
        // A lower configured ceiling is measured in bytes and still only reported.
        assertTrue(checkNotNull(parse("x".repeat(2049), limit = 2048)).notices.isNotEmpty())
        assertTrue(checkNotNull(parse("x".repeat(2048), limit = 2048)).notices.isEmpty())
    }

    @Test fun hiddenControlAndBidiCharactersCannotChangeWhatThePersonApproves() {
        val forbidden = listOf(0x061c) + (0..31).filter { it !in listOf(9, 10, 13) } + (0x7f..0x9f) +
            (0x200e..0x200f) + (0x202a..0x202e) + (0x2066..0x2069)
        for (code in forbidden)
            assertNull("must reject U+${code.toString(16)}", parse("printf a" + code.toChar() + "b"))
        assertNotNull(parse("printf a\t\r\nprintf b\n"))
    }

    @Test fun invalidArgumentsNeverReachBackendOrConfirmation() {
        Fixture().use { f ->
            for (extra in listOf(mapOf("timeout_ms" to "100"), mapOf("timeout_ms" to null), mapOf("uid" to 0))) {
                val out = f.call(extra = extra)
                assertTrue(out.isError)
                assertEquals("invalidArguments", (Json.parse(out.text) as Map<*, *>)["errorCode"])
            }
            assertEquals(0, f.executorCalls)
            assertTrue(f.asks.isEmpty())
        }
    }

    @Test fun mcpIgnoresExtraShellArgumentsWithoutChangingTheApproval() {
        Fixture().use { f ->
            val command = "printf hello"
            val description = "read-only check"
            val server = McpServer(PhoneToolCatalog.listJson(), { name, args, _ -> f.core.call(name, args) })
            fun result(args: Map<String, Any?>): Map<*, *> {
                val request = Json.write(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to "tools/call",
                    "params" to mapOf("name" to PhoneToolCatalog.ANDROID_SHELL, "arguments" to args)))
                return (Json.parse(checkNotNull(server.handle(request))) as Map<*, *>)["result"] as Map<*, *>
            }
            val response = result(mapOf("command" to command, "description" to description, "unused" to true))
            assertEquals(false, response["isError"])
            val content = (response["content"] as List<*>).map { (it as Map<*, *>)["text"] as String }
            assertEquals(true, (Json.parse(content.first()) as Map<*, *>)["started"])
            // Map iteration order is not part of the contract; both names must appear.
            assertTrue(content.last().startsWith("已忽略多余字段 ["))
            assertTrue(content.last().contains("\"description\""))
            assertTrue(content.last().contains("\"unused\""))
            assertTrue(content.last().endsWith("当前工具不需要这些字段。"))
            assertFalse(content.last().contains(description))
            assertEquals(command, f.capturedCommand)
            assertTrue(f.asks.single().sentence.contains(command))
            assertFalse(f.asks.single().sentence.contains(description))
            assertEquals(1, f.dispatches)
            val invalid = result(mapOf("command" to command, "timeout_ms" to "5000", "description" to description))
            assertEquals(true, invalid["isError"])
            assertEquals(1, f.executorCalls)
        }
    }

    @Test fun mcpDropsUndeclaredFieldsOnAnyToolAndStillHandsOverTheRest() {
        val seen = mutableMapOf<String, Map<String, Any?>>()
        val server = McpServer(PhoneToolCatalog.listJson(), { name, args, _ ->
            seen[name] = args
            ToolOutput("ok")
        })
        fun call(name: String, args: Map<String, Any?>): Map<*, *> {
            val request = Json.write(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to "tools/call",
                "params" to mapOf("name" to name, "arguments" to args)))
            return (Json.parse(checkNotNull(server.handle(request))) as Map<*, *>)["result"] as Map<*, *>
        }
        fun texts(response: Map<*, *>) = (response["content"] as List<*>).map { (it as Map<*, *>)["text"] as String }

        // android_shell keeps the command and loses both undeclared fields.
        val shell = call(PhoneToolCatalog.ANDROID_SHELL,
            mapOf("command" to "printf ok", "timeout_ms" to 1000, "description" to "note", "unused" to true))
        // Integers arrive as Long after the JSON round trip, so compare in that type.
        assertEquals(mapOf("command" to "printf ok", "timeout_ms" to 1000L), seen[PhoneToolCatalog.ANDROID_SHELL])
        val shellNotice = texts(shell).last()
        assertTrue(shellNotice.startsWith("已忽略多余字段 ["))
        assertTrue(shellNotice.contains("\"description\""))
        assertTrue(shellNotice.contains("\"unused\""))
        assertFalse(shellNotice.contains("note"))

        // Declared fields survive verbatim next to the drop.
        val tap = call(PhoneToolCatalog.TAP, mapOf("screen" to "main", "id" to 1, "extra" to "1"))
        assertEquals(mapOf("screen" to "main", "id" to 1L), seen[PhoneToolCatalog.TAP])
        assertEquals("已忽略多余字段 [\"extra\"]。当前工具不需要这些字段。", texts(tap).last())

        // Nested step objects stay intact: run() accepts arbitrary keys inside a step.
        call(PhoneToolCatalog.RUN, mapOf("steps" to listOf(mapOf("do" to "key", "key" to "back", "anything" to 2)),
            "unknown_top_level" to true))
        assertEquals(mapOf<String, Any?>("steps" to listOf(mapOf("do" to "key", "key" to "back", "anything" to 2L))),
            seen[PhoneToolCatalog.RUN])

        // A call with nothing undeclared reports nothing extra.
        assertEquals(listOf("ok"), texts(call(PhoneToolCatalog.SCREEN, mapOf("detail" to true))))
    }

    @Test fun mcpReportsDroppedNamesOnlyAndNeverTheirValues() {
        val seen = mutableMapOf<String, Map<String, Any?>>()
        val server = McpServer(PhoneToolCatalog.listJson(), { name, args, _ -> seen[name] = args; ToolOutput("ok") })
        val many = linkedMapOf<String, Any?>("command" to "printf ok", "secret" to "sk-live-do-not-echo",
            "lin\u0007e" to 1, "z".repeat(80) to 2)
        for (index in 0 until 5) many["extra_$index"] = index
        val request = Json.write(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to "tools/call",
            "params" to mapOf("name" to PhoneToolCatalog.ANDROID_SHELL, "arguments" to many)))
        val result = (Json.parse(checkNotNull(server.handle(request))) as Map<*, *>)["result"] as Map<*, *>
        val notice = (result["content"] as List<*>).map { (it as Map<*, *>)["text"] as String }.last()
        assertTrue("values must never be echoed", !notice.contains("sk-live-do-not-echo"))
        assertTrue("a control character cannot break the notice", notice.contains("lin\uFFFD"))
        assertTrue("a long name is shortened", notice.contains("z".repeat(63) + "…"))
        assertFalse(notice.contains("z".repeat(64)))
        assertTrue("the remainder is counted", notice.contains("另有"))
        // The command itself is what reached the tool.
        assertEquals("printf ok", seen[PhoneToolCatalog.ANDROID_SHELL]?.get("command"))
        assertEquals(setOf("command"), seen[PhoneToolCatalog.ANDROID_SHELL]?.keys)
    }

    @Test fun defaultTimeoutIsFourMinutes() {
        Fixture().use { f ->
            val out = f.call()
            assertFalse(out.isError)
            assertEquals(240_000L, f.capturedTimeout)
            // Nothing was adjusted, so no downgrade line is attached.
            assertFalse(out.text.contains("超出当前上限"))
            assertFalse(out.text.contains("timeout_ms="))
        }
    }

    @Test fun aTimeoutAboveTheCeilingRunsAnywayAndReportsTheClamp() {
        Fixture().use { f ->
            f.shellLimits = ShellLimits(maxTimeoutMs = 60_000)
            val out = f.call(extra = mapOf("timeout_ms" to 120_000))
            assertFalse(out.isError)
            assertEquals(1, f.dispatches)
            // The command ran with the ceiling rather than being refused.
            assertEquals(60_000L, f.capturedTimeout)
            assertTrue(out.text.contains("120000"))
            assertTrue(out.text.contains("60000"))
            assertTrue(out.text.contains("已按 60000 执行"))
        }
    }

    @Test fun completeCommandBackendUidAndOriginalOwnerAppearInOneCommandPromptOnly() {
        Fixture().use { f ->
            val command = " \tprintf '%s\n' 'literal;command'\nprintf next\n "
            val out = f.call(command, mapOf("timeout_ms" to 100))
            assertFalse(out.isError)
            assertNull(out.image)
            assertNull(out.focusObservation)
            assertEquals(command, f.capturedCommand)
            assertEquals(100L, f.capturedTimeout)
            assertEquals(f.tasks.snapshot().id, f.capturedOwner)
            val ask = f.asks.single()
            assertTrue(ask.sentence.endsWith(command))
            assertTrue(ask.sentence.contains("shizuku"))
            assertTrue(ask.sentence.contains("2000"))
            assertTrue(f.tasks.isCurrent(checkNotNull(ask.owner)))
            assertTrue(ask.allowRound)
            assertFalse(ask.firstInApp)
            assertNull(ask.packageName)
            assertNull(ask.appLabel)
            assertNull(ask.visualScope)
            assertEquals(1, f.dispatches)
        }
    }

    @Test fun onlyOnceOrTheShellsOwnRoundGrantCanAuthorizeACommand() {
        for (decision in Decision.entries) Fixture().use { f ->
            f.decision = decision
            val out = f.call()
            val allowed = decision == Decision.ALLOW_ONCE || decision == Decision.ALLOW_APP_FOR_TASK
            assertEquals("decision=$decision", !allowed, out.isError)
            assertEquals("decision=$decision", if (allowed) 1 else 0, f.dispatches)
            assertEquals(1, f.asks.size)
            // 取消这一条命令不等于停止本轮。
            if (decision == Decision.STOP) assertFalse(f.tasks.isStopped())
        }
    }

    @Test fun taskAndAppWaiversAndAlwaysModeNeverSkipOrPersistShellConfirmation() {
        Fixture().use { f ->
            f.tasks.begin()
            f.tasks.waive()
            f.tasks.approve("example.app")
            f.policies = PhonePolicies(confirmMode = ConfirmMode.ALWAYS)
            repeat(2) { assertFalse(f.call().isError) }
            assertEquals(2, f.asks.size)
            assertEquals(2, f.dispatches)
        }
    }

    @Test fun shellRoundGrantSkipsTheSameChannelForTheRestOfTheTurnOnly() {
        Fixture().use { f ->
            f.decision = Decision.ALLOW_APP_FOR_TASK
            assertFalse(f.call().isError)
            assertEquals(1, f.asks.size)
            assertEquals(1, f.dispatches)
            // 本轮同一通道的后续命令不再询问。
            assertFalse(f.call().isError)
            assertEquals(1, f.asks.size)
            assertEquals(2, f.dispatches)
            // 下一轮是新任务：重新询问。
            f.tasks.endTask(); f.tasks.begin()
            assertFalse(f.call().isError)
            assertEquals(2, f.asks.size)
            assertEquals(3, f.dispatches)
        }
    }

    @Test fun unavailableUserGateOrBackendDoesNotDispatch() {
        Fixture().use { f ->
            f.gateAvailable = false
            assertTrue(f.call().isError)
            assertEquals(0, f.dispatches)
            assertTrue(f.asks.isEmpty())
        }
        Fixture().use { f ->
            f.backendAvailable = false
            val out = f.call()
            assertTrue(out.isError)
            assertEquals("unsupported", (Json.parse(out.text) as Map<*, *>)["errorCode"])
            assertEquals(0, f.executorCalls)
        }
    }

    @Test fun unavailableConfirmationIsNotReportedAsAUserDenial() {
        for (available in listOf(false, true)) Fixture().use { f ->
            f.gateAvailable = available
            f.decision = Decision.UNAVAILABLE
            val out = f.call()
            assertTrue(out.isError)
            assertEquals("confirmationUnavailable", (Json.parse(out.text) as Map<*, *>)["errorCode"])
            assertEquals(0, f.dispatches)
        }
        Fixture().use { f ->
            f.decision = Decision.DENY
            val out = f.call()
            assertEquals("confirmationDenied", (Json.parse(out.text) as Map<*, *>)["errorCode"])
            assertEquals(0, f.dispatches)
        }
    }

    @Test fun shellAcceptsOnlyOnceOrItsOwnRoundGrant() {
        for (decision in listOf(Decision.ALLOW_VISUAL_FOR_TASK, Decision.DENY)) {
            assertEquals("decision=$decision", "confirmationDenied", PhoneAndroidShell.confirmationError(decision))
        }
        assertNull(PhoneAndroidShell.confirmationError(Decision.ALLOW_ONCE))
        assertNull(PhoneAndroidShell.confirmationError(Decision.ALLOW_APP_FOR_TASK))
        assertEquals("cancelled", PhoneAndroidShell.confirmationError(Decision.STOP))
        assertEquals("confirmationUnavailable", PhoneAndroidShell.confirmationError(Decision.UNAVAILABLE))
    }

    @Test fun unansweredApprovalIsDistinctFromUserDenialAndCommandTimeout() {
        Fixture().use { f ->
            f.decision = Decision.TIMEOUT
            val out = f.call()
            val result = Json.parse(out.text) as Map<*, *>
            assertTrue(out.isError)
            assertEquals("confirmationTimeout", result["errorCode"])
            assertEquals("用户未回应确认卡；命令没有执行。", result["message"])
            assertEquals(false, result["started"])
            assertEquals(false, result["timedOut"])
            assertEquals(false, result["cancelled"])
            assertEquals(1, f.asks.size)
            assertEquals(120_000L, f.asks.single().timeoutMs)
            assertEquals(0, f.dispatches)
        }
        Fixture().use { f ->
            f.result = receipt() + mapOf("errorCode" to "timeout", "timedOut" to true)
            val out = f.call()
            val result = Json.parse(out.text) as Map<*, *>
            assertTrue(out.isError)
            assertEquals("timeout", result["errorCode"])
            assertEquals(true, result["started"])
            assertEquals(true, result["timedOut"])
            assertFalse(result.containsKey("message"))
            assertEquals(1, f.dispatches)
        }
    }

    @Test fun backendAndActualUidMustBeRecognizedBeforeAsking() {
        for ((backend, uid) in listOf("adb" to 2000, "shizuku" to 0, "shizuku" to 2000,
                "adb" to 0, "adb" to 10000, "shizuku" to -1, "unknown" to 0)) Fixture().use { f ->
            f.backend = backend
            f.uid = uid
            val valid = (backend == "adb" && uid == 2000) || (backend == "shizuku" && uid in setOf(0, 2000))
            assertEquals(!valid, f.call().isError)
            assertEquals(if (valid) 1 else 0, f.asks.size)
            assertEquals(if (valid) 1 else 0, f.dispatches)
        }
    }

    @Test fun lockOrMasterOffBeforeInvocationNeverReachesBackend() {
        Fixture().use { f ->
            f.locked = true
            val out = f.call()
            assertTrue(out.isError)
            assertEquals("locked", (Json.parse(out.text) as Map<*, *>)["errorCode"])
            assertEquals(0, f.executorCalls)
        }
        Fixture().use { f ->
            f.enabled = false
            val out = f.call()
            assertTrue(out.isError)
            assertTrue(out.text.contains("手机操控已在 DSH 设置里关闭"))
            assertEquals(0, f.executorCalls)
            assertFalse(f.tasks.isActive)
        }
    }

    @Test fun staleOwnerPausedTaskAndInterruptedThreadDoNotEnterNativeExecution() {
        Fixture().use { f ->
            val owner = (f.tasks.begin() as PhoneTasks.Begin.Go).owner
            f.tasks.endTask()
            f.tasks.begin()
            assertEquals("stopped", f.direct(owner)["errorCode"])
            assertEquals(0, f.executorCalls)
        }
        Fixture().use { f ->
            val owner = (f.tasks.begin() as PhoneTasks.Begin.Go).owner
            f.tasks.setPaused(true)
            assertEquals("stopped", f.direct(owner)["errorCode"])
            assertEquals(0, f.executorCalls)
        }
        Fixture().use { f ->
            val owner = (f.tasks.begin() as PhoneTasks.Begin.Go).owner
            Thread.currentThread().interrupt()
            try {
                assertEquals("stopped", f.direct(owner)["errorCode"])
                assertEquals(0, f.executorCalls)
            } finally { Thread.interrupted() }
        }
    }

    @Test fun changedOwnerLockOrMasterBeforeConfirmationDoesNotAskOrDispatch() {
        assertRevocations(expectedAsks = 0) { f, revoke -> f.beforeConfirm = { revoke(f) } }
    }

    @Test fun changedOwnerLockOrMasterDuringConfirmationDoesNotDispatch() {
        assertRevocations { f, revoke -> f.onConfirm = { revoke(f) } }
    }

    @Test fun changedOwnerLockOrMasterAfterConfirmationIsStillRejectedAtDispatch() {
        assertRevocations { f, revoke -> f.afterConfirm = { revoke(f) } }
    }

    private fun assertRevocations(expectedAsks: Int = 1, install: (Fixture, (Fixture) -> Unit) -> Unit) {
        val revocations: List<(Fixture) -> Unit> = listOf(
            { it.enabled = false }, { it.locked = true }, { it.tasks.stop("test stop") },
            { it.tasks.endTask(); it.tasks.begin(); Unit }, { it.tasks.setPaused(true) })
        for ((index, revoke) in revocations.withIndex()) Fixture().use { f ->
            install(f, revoke)
            assertTrue("revocation=$index", f.call().isError)
            assertEquals("revocation=$index", 0, f.dispatches)
            assertEquals("revocation=$index", expectedAsks, f.asks.size)
            assertFalse(checkNotNull(f.capturedLive).invoke())
        }
    }

    @Test fun nonzeroOrMissingExitAndFailureFlagsAreNeverReportedAsSuccess() {
        val failures = listOf(mapOf("exitCode" to 9), mapOf("exitCode" to null),
            mapOf("exitCode" to "0"), mapOf("exitCode" to 0.5), mapOf("exitCode" to 4_294_967_296L),
            mapOf("started" to false), mapOf("timedOut" to true),
            mapOf("cancelled" to true), mapOf("errorCode" to "connectionLost"))
        for (changes in failures) Fixture().use { f ->
            f.result = receipt() + changes
            val out = f.call()
            assertTrue("receipt=$changes", out.isError)
            assertEquals(Json.write(f.result), out.text)
        }
        Fixture().use { f ->
            f.result = receipt() + mapOf("exitCode" to 0L, "truncated" to true)
            assertFalse(f.call().isError)
        }
    }

    @Test fun commandAndOutputAreNeverWrittenToActionLogOrStatus() {
        Fixture().use { f ->
            val command = "printf secret-command-marker"
            f.result = receipt() + mapOf("stdout" to "private-output-marker", "stderr" to "private-error-marker")
            assertFalse(f.call(command).isError)
            f.decision = Decision.DENY
            assertTrue(f.call(command).isError)
            val recorded = Json.write(f.log.toMaps(100)) + f.statuses.toString()
            for (privateText in listOf(command, "secret-command-marker", "private-output-marker", "private-error-marker"))
                assertFalse(recorded.contains(privateText))
            assertEquals(listOf("Android Shell", "Android Shell"), f.log.toMaps(100).map { it["summary"] })
        }
    }

    @Test fun shellUsesMainAndGlobalUnknownAppLeaseWithoutAccessibilityOrAnAppLookup() {
        Fixture().use { f ->
            val owner = (f.tasks.begin() as PhoneTasks.Begin.Go).owner
            val prepared = f.core.prepareCall(PhoneToolCatalog.ANDROID_SHELL, mapOf("command" to "id"), owner)
            assertTrue(prepared is Either.Right)
            val call = (prepared as Either.Right).value
            assertEquals(listOf(PhoneScreen.MAIN), call.screens)
            assertTrue(call.unknownApp)
            assertNull(call.knownApp)
            val ids = AtomicLong()
            val sessions = PhoneTaskSessions(System::currentTimeMillis, ids::incrementAndGet,
                { tasks, _ -> PhoneCore(f.env, tasks, f.log, f.core.worker) }, f.tasks, f.core)
            try {
                val server = McpServer(PhoneToolCatalog.listJson(), { _, _, _ -> error("unexpected dispatch") })
                val request = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{
                    "name":"android_shell","arguments":{"command":"id","timeout_ms":5000},
                    "_meta":{"dsh-go/phone-caller":{"v":1,"sessionId":"session-shell","runId":"run","callId":"call","runLifecycle":1}}}}"""
                val dispatch = server.dispatch(request) as McpServer.Dispatch.Call
                assertEquals(PhoneCaller("session-shell", "run", "call", 1), dispatch.caller)
                assertFalse(sessions.run(sessions.admit(dispatch.caller), dispatch.name, dispatch.args).isError)
                assertEquals(5000L, f.capturedTimeout)
                val task = sessions.all().single { it.sessionId == "session-shell" }
                assertTrue(task.holdsUnknownApp)
                assertTrue(task.heldApps.isEmpty())
                assertFalse(sessions.snapshot().single { it["sessionId"] == "session-shell" }["backgroundSlot"] as Boolean)
                assertEquals(1, f.dispatches)
            } finally { sessions.retire() }
        }
    }

    companion object {
        private fun receipt(): Map<String, Any?> = linkedMapOf(
            "started" to true, "backend" to "shizuku", "uid" to 2000, "exitCode" to 0,
            "stdout" to "test", "stderr" to "", "timedOut" to false, "cancelled" to false,
            "truncated" to false, "errorCode" to null)
    }
}
