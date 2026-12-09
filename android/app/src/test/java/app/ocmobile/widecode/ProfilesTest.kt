package app.ocmobile.widecode

import app.ocmobile.data.Profiles
import app.ocmobile.data.Profiles.Lane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two profiles are a promise: the account stays signed in while a step continues as a guest, and the order the
 * lanes are tried in is the one the Settings paragraph describes.
 */
class ProfilesTest {
    private fun route(provider: String, model: String) = Profiles.Route(
        provider, model, model,
        Profiles.lane(provider, model, free = freeOf(provider, model), subscription = provider == "opencode-go"),
    )

    private fun freeOf(provider: String, model: String) = model == "grok-code"

    @Test
    fun `an account subscription and its paid models are the account lane`() {
        assertEquals(Lane.Account, Profiles.lane("opencode-go", "gpt-5", free = false, subscription = true))
        assertEquals(Lane.Account, Profiles.lane("anthropic", "claude-sonnet-4-5", free = false, subscription = false))
        assertEquals(Lane.Account, Profiles.lane("github-copilot", "gpt-4.1", free = false, subscription = true))
    }

    @Test
    fun `a free gateway model is the guest lane, and a paid one is not`() {
        assertEquals(Lane.Guest, Profiles.lane("opencode", "grok-code", free = true, subscription = false))
        assertEquals(Lane.Account, Profiles.lane("opencode", "claude-opus-4-5", free = false, subscription = false))
    }

    @Test
    fun `free routes of their own get their own lanes`() {
        assertEquals(Lane.OpenRouterFree, Profiles.lane("openrouter", "deepseek/deepseek-r1:free", free = false, subscription = false))
        assertEquals(Lane.OpenRouterFree, Profiles.lane("openrouter", "qwen-2.5-72b-free", free = false, subscription = false))
        assertEquals(Lane.Account, Profiles.lane("openrouter", "anthropic/claude-sonnet-4.5", free = false, subscription = false))
        assertEquals(Lane.GeminiFree, Profiles.lane("google", "gemini-2.5-flash", free = false, subscription = false))
        assertEquals(Lane.Account, Profiles.lane("google", "gemini-2.5-pro", free = false, subscription = false))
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
        val next = Profiles.next(all, current)
        assertEquals(Lane.Guest, next?.lane)
        // and the guest lanes keep their own order
        assertEquals(Lane.OpenRouterFree, Profiles.next(all, next)?.lane)
    }

    @Test
    fun `another model of the same lane is tried before changing lanes`() {
        val all = listOf(
            Profiles.Route("opencode-go", "gpt-5", "GPT-5", Lane.Account),
            Profiles.Route("opencode-go", "gpt-5-mini", "GPT-5 mini", Lane.Account),
            Profiles.Route("opencode", "grok-code", "Grok Code", Lane.Guest),
        )
        assertEquals("gpt-5-mini", Profiles.next(all, all.first())?.model)
    }

    @Test
    fun `a lane is never chosen twice and the current one is never returned`() {
        val all = listOf(Profiles.Route("opencode", "grok-code", "Grok", Lane.Guest))
        assertNull(Profiles.next(all, all.first()))
    }

    @Test
    fun `a provider whose allowance is gone is skipped`() {
        val all = listOf(
            Profiles.Route("openrouter", "a:free", "A", Lane.OpenRouterFree),
            Profiles.Route("google", "gemini-2.5-flash", "Flash", Lane.GeminiFree),
        )
        assertEquals(Lane.GeminiFree, Profiles.next(all, null, avoidProviders = setOf("openrouter"))?.lane)
    }

    @Test
    fun `the handoff says the login and the history are untouched`() {
        val s = Profiles.handoff(Lane.Account, Lane.Guest, "Grok Code")
        assertTrue(s.contains("Grok Code"))
        assertTrue(s.contains("login is untouched"))
        assertTrue(s.contains("keeps its history"))
        assertEquals("Continuing on Grok Code.", Profiles.handoff(Lane.Guest, Lane.Guest, "Grok Code"))
    }

    @Test
    fun `the notification names the profile that took over`() {
        assertEquals("Grok Code (guest, no login) took over.", Profiles.shortHandoff(Lane.Guest, "Grok Code"))
        assertEquals("A (OpenRouter free) took over.", Profiles.shortHandoff(Lane.OpenRouterFree, "A"))
        assertTrue(Profiles.hasGuestLane(listOf(Profiles.Route("opencode", "grok-code", "Grok", Lane.Guest))))
        assertTrue(!Profiles.hasGuestLane(listOf(Profiles.Route("opencode-go", "gpt-5", "GPT-5", Lane.Account))))
    }
}
