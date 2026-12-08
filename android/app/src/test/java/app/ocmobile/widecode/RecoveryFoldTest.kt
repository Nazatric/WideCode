package app.ocmobile.widecode

import app.ocmobile.widecode.recovery.FailureClasses
import app.ocmobile.widecode.recovery.HealthResponse
import app.ocmobile.widecode.recovery.ProviderHealthSnapshot
import app.ocmobile.widecode.recovery.RecoveryApi
import app.ocmobile.widecode.recovery.RecoveryBanner
import app.ocmobile.widecode.recovery.RecoveryEvent
import app.ocmobile.widecode.recovery.RecoveryEventParser
import app.ocmobile.widecode.recovery.RecoveryPolicy
import app.ocmobile.widecode.recovery.RecoveryRepository
import app.ocmobile.widecode.recovery.RecoveryTarget
import app.ocmobile.widecode.recovery.RecoveryUiState
import app.ocmobile.widecode.recovery.NetworkStateResponse
import app.ocmobile.widecode.recovery.applyHealth
import app.ocmobile.widecode.recovery.applyNetwork
import app.ocmobile.widecode.recovery.healthSummary
import app.ocmobile.widecode.recovery.markResumed
import app.ocmobile.widecode.recovery.reduce
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryFoldTest {
    private val anthropic = RecoveryTarget("anthropic", "claude-opus")
    private val google = RecoveryTarget("google", "gemini-pro")

    @Test
    fun `retry scheduled shows progress for the failing target`() {
        val state = RecoveryUiState().reduce(
            RecoveryEvent(
                type = RecoveryEvent.RETRY_SCHEDULED,
                target = anthropic,
                failureClass = FailureClasses.RATE_LIMIT_TRANSIENT,
                attempt = 2,
                wakeAtMs = 1_000,
                message = "429",
            ),
            nowMs = 100,
        )
        assertEquals(RecoveryBanner.RETRYING, state.banner)
        assertEquals("Rate limited · anthropic / claude-opus", state.headline)
        assertEquals(anthropic.key, state.activeTargetKey)
        assertTrue(state.isRecovering)
    }

    @Test
    fun `switching model keeps the new target`() {
        val state = RecoveryUiState().reduce(
            RecoveryEvent(type = RecoveryEvent.MODEL_SWITCHED, from = anthropic, target = google, attempt = 1),
            nowMs = 1,
        )
        assertEquals(RecoveryBanner.SWITCHED, state.banner)
        assertEquals(google.key, state.activeTargetKey)
        assertEquals("from anthropic / claude-opus", state.detail)
    }

    @Test
    fun `auth required needs the user and blocks quieter states`() {
        val auth = RecoveryUiState().reduce(
            RecoveryEvent(
                type = RecoveryEvent.AUTH_REQUIRED,
                sessionID = "ses_1",
                target = anthropic,
                failureClass = FailureClasses.AUTH_TERMINAL,
                integrationID = "anthropic",
                message = "key revoked",
            ),
            nowMs = 1,
        )
        assertEquals(RecoveryBanner.NEEDS_USER, auth.banner)
        assertTrue(auth.awaitsHuman)
        assertEquals("ses_1", auth.needsUserSession)
        assertTrue(auth.resumableSessions.contains("ses_1"))

        // A later retry of a different target must not hide the outstanding human action.
        val retry = auth.reduce(
            RecoveryEvent(type = RecoveryEvent.RETRY_SCHEDULED, target = google, failureClass = FailureClasses.PROVIDER_OUTAGE),
            nowMs = 2,
        )
        assertEquals(RecoveryBanner.NEEDS_USER, retry.banner)
    }

    @Test
    fun `offline pause marks the device and the session, reconnect clears the banner`() {
        val offline = RecoveryUiState().reduce(
            RecoveryEvent(type = RecoveryEvent.PAUSED_OFFLINE, sessionID = "ses_9", failureClass = FailureClasses.NETWORK_TRANSIENT),
            nowMs = 5,
        )
        assertEquals(RecoveryBanner.OFFLINE_PAUSED, offline.banner)
        assertFalse(offline.online)
        assertEquals(listOf("ses_9"), offline.resumableSessions)

        val back = offline.applyNetwork(online = true, metered = false)
        assertEquals(RecoveryBanner.NONE, back.banner)
        assertNull(back.headline)
        assertEquals(false, back.metered)
    }

    @Test
    fun `resolved clears the banner and the paused session`() {
        val paused = RecoveryUiState().reduce(
            RecoveryEvent(type = RecoveryEvent.PAUSED_OFFLINE, sessionID = "ses_2"),
            nowMs = 1,
        )
        val resolved = paused.reduce(
            RecoveryEvent(type = RecoveryEvent.RESOLVED, sessionID = "ses_2", target = google, attempt = 3),
            nowMs = 2,
        )
        assertEquals(RecoveryBanner.NONE, resolved.banner)
        assertTrue(resolved.resumableSessions.isEmpty())
        assertEquals(google.key, resolved.activeTargetKey)
    }

    @Test
    fun `exhausted stays until the user resumes`() {
        val state = RecoveryUiState().reduce(
            RecoveryEvent(type = RecoveryEvent.EXHAUSTED, sessionID = "ses_3", message = "all cooling down"),
            nowMs = 1,
        )
        assertEquals(RecoveryBanner.EXHAUSTED, state.banner)
        val resumed = state.markResumed("ses_3")
        assertEquals(RecoveryBanner.NONE, resumed.banner)
        assertTrue(resumed.resumableSessions.isEmpty())
    }

    @Test
    fun `health response sorts targets and reports a summary`() {
        val state = RecoveryUiState().applyHealth(
            HealthResponse(
                online = true,
                metered = true,
                targets = listOf(
                    ProviderHealthSnapshot(targetKey = "openai/gpt:prod", circuitState = "OPEN", consecutiveFailures = 3, cooldownUntilMs = 5_000),
                    ProviderHealthSnapshot(targetKey = "anthropic/claude:", circuitState = "CLOSED"),
                ),
            ),
            nowMs = 10,
        )
        assertEquals(listOf("anthropic/claude:", "openai/gpt:prod"), state.targets.map { it.targetKey })
        assertEquals(true, state.metered)
        assertEquals("1 of 2 targets cooling down.", state.healthSummary(1_000))
        assertEquals("1 of 2 targets in an open circuit.", state.healthSummary(9_000))
        assertEquals("Cooling down", state.targets[1].stateLabel(1_000))
    }

    @Test
    fun `parser accepts sse lines, wrapped events, and ignores everything else`() {
        val line = """data: {"type":"recovery.retry_scheduled","sessionID":"ses_1","attempt":2,"wakeAtMs":5}"""
        val event = RecoveryEventParser.parse(line)!!
        assertEquals(RecoveryEvent.RETRY_SCHEDULED, event.type)
        assertEquals("ses_1", event.sessionID)

        val wrapped = """{"data":{"type":"recovery.resolved","attempt":1}}"""
        assertEquals(RecoveryEvent.RESOLVED, RecoveryEventParser.parse(wrapped)!!.type)

        assertNull(RecoveryEventParser.parse("data: [DONE]"))
        assertNull(RecoveryEventParser.parse("""{"type":"session.updated"}"""))
        assertNull(RecoveryEventParser.parse(""))
        assertNull(RecoveryEventParser.parse("<html>not json</html>"))
    }

    @Test
    fun `repository folds events and survives an unreachable engine`() = runBlocking {
        val api = FakeApi()
        val repository = RecoveryRepository(api, now = { 42L })
        assertTrue(repository.onLine("""{"type":"recovery.retry_scheduled","failureClass":"PROVIDER_OUTAGE","attempt":1}"""))
        assertFalse(repository.onLine("""{"type":"message.part.updated"}"""))
        assertEquals(RecoveryBanner.RETRYING, repository.state.value.banner)

        api.fail = true
        assertFalse(repository.refresh())
        assertFalse(repository.savePolicy(RecoveryPolicy(enabled = false)))
        assertFalse(repository.resume("ses_x"))
        // The fold from the stream is intact even though the API is down.
        assertEquals(RecoveryBanner.RETRYING, repository.state.value.banner)

        api.fail = false
        assertTrue(repository.refresh())
        assertEquals(1, repository.state.value.targets.size)
        assertTrue(repository.setNetwork(online = true, metered = false))
        assertTrue(repository.resume("ses_y"))
    }

    private class FakeApi : RecoveryApi {
        var fail = false

        private fun <T> answer(value: T): T {
            if (fail) throw java.io.IOException("engine unreachable")
            return value
        }

        override suspend fun health(): HealthResponse = answer(
            HealthResponse(
                online = true,
                targets = listOf(ProviderHealthSnapshot(targetKey = "google/gemini:")),
            ),
        )

        override suspend fun policy(): RecoveryPolicy = answer(RecoveryPolicy(enabled = true, chunkTimeoutMs = 45_000))

        override suspend fun putPolicy(policy: RecoveryPolicy): RecoveryPolicy = answer(policy)

        override suspend fun resetHealth(targetKey: String?) {
            answer(Unit)
        }

        override suspend fun postNetworkState(online: Boolean, metered: Boolean?): NetworkStateResponse =
            answer(NetworkStateResponse(online = online, metered = metered, paused = !online))

        override suspend fun resumeSession(sessionID: String) {
            answer(Unit)
        }
    }
}
