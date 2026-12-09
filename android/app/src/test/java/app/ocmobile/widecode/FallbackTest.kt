package app.ocmobile.widecode

import app.ocmobile.data.Fallback
import app.ocmobile.data.Fallback.Lane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two profiles are a promise: the account stays signed in while a step continues as a guest, and the order the
 * lanes are tried in is the one the Settings paragraph describes.
 */
class FallbackTest {
    private fun route(provider: String, model: String) = Fallback.Route(
        provider, model, model,
        Fallback.lane(provider, model, free = freeOf(provider, model), subscription = provider == "opencode-go"),
    )

    private fun freeOf(provider: String, model: String) = model == "grok-code"

    @Test
    fun `an account subscription and its paid models are the account lane`() {
        assertEquals(Lane.Account, Fallback.lane("opencode-go", "gpt-5", free = false, subscription = true))
        assertEquals(Lane.Account, Fallback.lane("anthropic", "claude-sonnet-4-5", free = false, subscription = false))
        assertEquals(Lane.Account, Fallback.lane("github-copilot", "gpt-4.1", free = false, subscription = true))
    }

    @Test
    fun `a free gateway model is the guest lane, and a paid one is not`() {
        assertEquals(Lane.Guest, Fallback.lane("opencode", "grok-code", free = true, subscription = false))
        assertEquals(Lane.Account, Fallback.lane("opencode", "claude-opus-4-5", free = false, subscription = false))
    }

    @Test
    fun `free routes of their own get their own lanes`() {
        assertEquals(Lane.OpenRouterFree, Fallback.lane("openrouter", "deepseek/deepseek-r1:free", free = false, subscription = false))
        assertEquals(Lane.OpenRouterFree, Fallback.lane("openrouter", "qwen-2.5-72b-free", free = false, subscription = false))
        assertEquals(Lane.Account, Fallback.lane("openrouter", "anthropic/claude-sonnet-4.5", free = false, subscription = false))
        assertEquals(Lane.GeminiFree, Fallback.lane("google", "gemini-2.5-flash", free = false, subscription = false))
        assertEquals(Lane.Account, Fallback.lane("google", "gemini-2.5-pro", free = false, subscription = false))
    }

    @Test
    fun `after the account runs out the guest lanes come before the account again`() {
        val all = listOf(
            route("opencode-go", "gpt-5"),
            route("opencode", "grok-code"),
            route("openrouter", "deepseek/deepseek-r1:free"),
            route("google", "gemini-2.5-flash"),
        )
        val current = all.first()
        val next = Fallback.next(all, current)
        assertEquals(Lane.Guest, next?.lane)
        // and the guest lanes keep their own order
        assertEquals(Lane.OpenRouterFree, Fallback.next(all, next)?.lane)
    }

    @Test
    fun `another model of the same lane is tried before changing lanes`() {
        val all = listOf(
            Fallback.Route("opencode-go", "gpt-5", "GPT-5", Lane.Account),
            Fallback.Route("opencode-go", "gpt-5-mini", "GPT-5 mini", Lane.Account),
            Fallback.Route("opencode", "grok-code", "Grok Code", Lane.Guest),
        )
        assertEquals("gpt-5-mini", Fallback.next(all, all.first())?.model)
    }

    @Test
    fun `a lane is never chosen twice and the current one is never returned`() {
        val all = listOf(Fallback.Route("opencode", "grok-code", "Grok", Lane.Guest))
        assertNull(Fallback.next(all, all.first()))
    }

    @Test
    fun `a provider whose allowance is gone is skipped`() {
        val all = listOf(
            Fallback.Route("openrouter", "a:free", "A", Lane.OpenRouterFree),
            Fallback.Route("google", "gemini-2.5-flash", "Flash", Lane.GeminiFree),
        )
        assertEquals(Lane.GeminiFree, Fallback.next(all, null, avoidProviders = setOf("openrouter"))?.lane)
    }

    @Test
    fun `the handoff says the login and the history are untouched`() {
        val s = Fallback.handoff(Lane.Account, Lane.Guest, "Grok Code")
        assertTrue(s.contains("Grok Code"))
        assertTrue(s.contains("login is untouched"))
        assertTrue(s.contains("keeps its history"))
        assertEquals("Continuing on Grok Code.", Fallback.handoff(Lane.Guest, Lane.Guest, "Grok Code"))
    }

    @Test
    fun `the notification names the profile that took over`() {
        assertEquals("Grok Code (guest, no login) took over.", Fallback.shortHandoff(Lane.Guest, "Grok Code"))
        assertEquals("A (OpenRouter free) took over.", Fallback.shortHandoff(Lane.OpenRouterFree, "A"))
        assertTrue(Fallback.hasGuestLane(listOf(Fallback.Route("opencode", "grok-code", "Grok", Lane.Guest))))
        assertTrue(!Fallback.hasGuestLane(listOf(Fallback.Route("opencode-go", "gpt-5", "GPT-5", Lane.Account))))
    }
}
