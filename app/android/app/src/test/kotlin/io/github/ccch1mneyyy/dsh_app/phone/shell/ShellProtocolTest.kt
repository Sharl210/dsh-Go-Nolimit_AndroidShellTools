package io.github.ccch1mneyyy.dsh_app.phone.shell

import org.junit.Assert.*
import org.junit.Test

class ShellProtocolTest {
    @Test fun emptyAndBlankCommandsAreRejected() {
        assertEquals("invalidCommand", ShellProtocol.commandError(""))
        assertEquals("invalidCommand", ShellProtocol.commandError(" \t\n"))
    }

    @Test fun lengthIsNeverARejection() {
        // A command longer than any ceiling still runs; the ceiling is a reported budget.
        assertNull(ShellProtocol.commandError("a".repeat(200_000)))
        assertNull(ShellProtocol.commandError("\u4e2d".repeat(100_000)))
    }

    @Test fun nulAndInvisibleControlsAreRejected() {
        for (code in (0..31) + (127..159) + (0x202a..0x202e) + (0x2066..0x2069) + listOf(0x061c, 0x200e, 0x200f)) {
            if (code in listOf(9, 10, 13)) continue
            assertEquals("code " + code, "invalidCommand", ShellProtocol.commandError("echo " + code.toChar()))
        }
    }

    @Test fun newlinesTabsAndShellMetacharactersArePreserved() {
        assertNull(ShellProtocol.commandError("printf " + "'x';" + "\n\techo y\r\n"))
        assertNull(ShellProtocol.commandError("echo \u4e2d\u6587 && (true | cat)"))
    }

    @Test fun timeoutOutsideTheCeilingIsClampedNotRefused() {
        assertEquals(60_000L to null, ShellProtocol.clampTimeout(60_000, 60_000))
        assertEquals(100L to null, ShellProtocol.clampTimeout(100, 60_000))
        val (clamped, notice) = ShellProtocol.clampTimeout(120_000, 60_000)
        assertEquals(60_000L, clamped)
        assertNotNull(notice)
        assertTrue(checkNotNull(notice).contains("120000"))
        // A larger ceiling is honored as entered.
        assertEquals(600_000L to null, ShellProtocol.clampTimeout(600_000, 600_000))
        // A non-positive request falls back to the default with a notice.
        val (fallback, fallbackNotice) = ShellProtocol.clampTimeout(0, 60_000)
        assertEquals(ShellProtocol.DEFAULT_TIMEOUT_MS, fallback)
        assertNotNull(fallbackNotice)
    }

    @Test fun outputBudgetIsCappedByTheTransportNotByTheUser() {
        assertEquals(64 * 1024 to null, ShellProtocol.clampOutput(64 * 1024, 8 * 1024 * 1024))
        val (capped, notice) = ShellProtocol.clampOutput(64 * 1024 * 1024, ShellProtocol.BINDER_FRAME_BYTES)
        assertEquals(ShellProtocol.BINDER_FRAME_BYTES, capped)
        assertNotNull(notice)
        // ADB frames carry far more than a Binder transaction does.
        assertTrue(ShellProtocol.ADB_FRAME_BYTES > ShellProtocol.BINDER_FRAME_BYTES)
        assertEquals(ShellProtocol.ADB_FRAME_BYTES, ShellProtocol.frameBytes("adb"))
        assertEquals(ShellProtocol.BINDER_FRAME_BYTES, ShellProtocol.frameBytes("shizuku"))
    }

    @Test fun configuredLimitsAcceptAnyPositiveValue() {
        assertTrue(ShellLimits.valid(ShellLimits(1, 1, 1)))
        assertTrue(ShellLimits.valid(ShellLimits(10_000_000, 86_400_000, 10_000_000)))
        assertFalse(ShellLimits.valid(ShellLimits(0, 1000, 1024)))
        assertFalse(ShellLimits.valid(ShellLimits(1024, 0, 1024)))
        assertFalse(ShellLimits.valid(ShellLimits(1024, 1000, 0)))
    }

    @Test fun actualUidMustMatchExplicitBackend() {
        assertTrue(ShellProtocol.validUid("adb", 2000))
        assertFalse(ShellProtocol.validUid("adb", 0))
        assertTrue(ShellProtocol.validUid("shizuku", 2000))
        assertTrue(ShellProtocol.validUid("shizuku", 0))
        assertFalse(ShellProtocol.validUid("shizuku", 10_000))
        // Identity comes from `su -c id -u` on the same root channel, so root only runs as uid 0.
        assertTrue(ShellProtocol.validUid("root", 0))
        assertFalse(ShellProtocol.validUid("root", 2000))
    }

    @Test fun failureHasConsistentSafeResultShape() {
        val failure = ShellProtocol.failure("cancelled")
        assertEquals(false, failure["started"])
        assertEquals(false, failure["ok"])
        assertEquals("", failure["stdout"])
        assertEquals("", failure["stderr"])
        assertNull(failure["exitCode"])
        assertEquals(false, failure["timedOut"])
        assertEquals(false, failure["truncated"])
        assertEquals(true, failure["cancelled"])
        assertEquals(true, ShellProtocol.failure("timeout")["timedOut"])
    }
}
