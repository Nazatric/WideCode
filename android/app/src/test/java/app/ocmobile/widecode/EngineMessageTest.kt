package app.ocmobile.widecode

import app.ocmobile.runtime.EngineMessage
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Could not read the engine checksum (404)" was the whole of what the first real install said, after downloading 40 MB
 * of Ubuntu. The number is the HTTP response; the fact is that nothing had been published for the build to install.
 */
class EngineMessageTest {
    @Test
    fun `a missing release is described as a build problem, not an HTTP status`() {
        val m = EngineMessage.forStatus(404)!!
        assertTrue(m, m.contains(EngineMessage.NAME))
        // It must not read like something the person did wrong, and it must offer the way out that exists.
        assertTrue(m, m.contains("published", ignoreCase = true))
        assertTrue(m, m.contains("retry", ignoreCase = true) || m.contains("file", ignoreCase = true))
    }

    @Test
    fun `a refused or unavailable GitHub has its own sentence`() {
        assertNotNull(EngineMessage.forStatus(403))
        assertNotNull(EngineMessage.forStatus(429))
        // A server error is worth one sentence and no more: the person's next move is the same either way.
        assertTrue(EngineMessage.forStatus(503)!!.contains("GitHub"))
    }

    @Test
    fun `statuses that mean nothing to a person keep the caller's message`() {
        // 200 is not a failure at all, and 418 says nothing useful; the caller already has a better line.
        assertNull(EngineMessage.forStatus(200))
        assertNull(EngineMessage.forStatus(418))
    }
}
