package app.ocmobile.widecode

import app.ocmobile.widecode.network.ConnectionSnapshot
import app.ocmobile.widecode.recovery.RecoveryApiClient
import app.ocmobile.widecode.runtime.CrashLoopGuard
import app.ocmobile.widecode.runtime.EngineIntegrity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class EngineIntegrityTest {
    @Test
    fun `verifies a matching digest and rejects everything else`() {
        val file = Files.createTempFile("widecode-engine", ".bin").toFile()
        try {
            file.writeBytes(byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 0x02, 0x01, 0x01))
            val digest = EngineIntegrity.sha256(file)
            assertEquals(64, digest.length)
            assertTrue(EngineIntegrity.verify(file, digest))
            assertTrue(EngineIntegrity.verify(file, "sha256:${digest.uppercase()}"))
            assertTrue(EngineIntegrity.verify(file, "  ${digest}  "))

            assertFalse(EngineIntegrity.verify(file, digest.dropLast(1) + "0"))
            assertFalse(EngineIntegrity.verify(file, "not-a-digest"))

            // Editing the binary invalidates the digest: that download is never executed.
            file.appendBytes(byteArrayOf(0x00))
            assertFalse(EngineIntegrity.verify(file, digest))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `an empty or missing file never verifies`() {
        val empty = Files.createTempFile("widecode-empty", ".bin").toFile()
        val missing = File(empty.parentFile, "widecode-missing-${System.nanoTime()}.bin")
        try {
            assertFalse(EngineIntegrity.verify(empty, EngineIntegrity.sha256(ByteArray(0))))
            assertFalse(EngineIntegrity.verify(missing, "a".repeat(64)))
            assertEquals("widecode-engine-linux-arm64", EngineIntegrity.BINARY_NAME)
        } finally {
            empty.delete()
        }
    }
}

class CrashLoopGuardTest {
    @Test
    fun `restarts with a growing pause while under the ceiling`() {
        val guard = CrashLoopGuard(maxRestartsInWindow = 3, windowMs = 60_000, backoffStepMs = 5_000)
        val first = guard.recordCrash(1_000)
        assertTrue(first is CrashLoopGuard.Decision.Restart)
        assertEquals(5_000L, (first as CrashLoopGuard.Decision.Restart).delayMs)

        val second = guard.recordCrash(2_000) as CrashLoopGuard.Decision.Restart
        assertEquals(10_000L, second.delayMs)

        val third = guard.recordCrash(3_000) as CrashLoopGuard.Decision.Restart
        assertEquals(20_000L, third.delayMs)
    }

    @Test
    fun `gives up after the ceiling inside the window`() {
        val guard = CrashLoopGuard(maxRestartsInWindow = 3, windowMs = 60_000)
        guard.recordCrash(0)
        guard.recordCrash(100)
        guard.recordCrash(200)
        val decision = guard.recordCrash(300)
        assertTrue(decision is CrashLoopGuard.Decision.GiveUp)
        assertEquals(4, (decision as CrashLoopGuard.Decision.GiveUp).crashesInWindow)
        assertTrue(decision.reason.contains("4 times"))
    }

    @Test
    fun `old crashes leave the window and reset clears it`() {
        val guard = CrashLoopGuard(maxRestartsInWindow = 1, windowMs = 10_000)
        guard.recordCrash(0)
        guard.recordCrash(500)
        assertTrue(guard.recordCrash(1_000) is CrashLoopGuard.Decision.GiveUp)
        // Ten seconds later the earlier crashes no longer count.
        assertTrue(guard.recordCrash(30_000) is CrashLoopGuard.Decision.Restart)
        guard.reset()
        assertEquals(0, guard.crashesInWindow)
    }
}

class ConnectionSnapshotTest {
    @Test
    fun `metering only exists while online`() {
        assertEquals(ConnectionSnapshot(online = true, metered = true), ConnectionSnapshot.of(true, true))
        assertEquals(ConnectionSnapshot(online = false, metered = null), ConnectionSnapshot.of(false, true))
        assertEquals(ConnectionSnapshot(online = true, metered = null), ConnectionSnapshot.of(true, null))
    }
}

class RecoveryAuthTest {
    @Test
    fun `basic auth encodes the opencode user`() {
        // Base64 of "opencode:secret" — what the engine expects on its API routes.
        assertEquals("Basic b3BlbmNvZGU6c2VjcmV0", RecoveryApiClient.authorizationHeader("opencode", "secret"))
    }
}
