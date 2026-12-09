package app.ocmobile.widecode

import app.ocmobile.runtime.RootfsSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Ubuntu image is unpacked once and then holds someone's projects, dev tools and skills, so "is this image out of
 * date?" has to be answerable without ever being a guess: a wrong yes costs all of that to satisfy.
 */
class RootfsRefreshTest {
    private val wanted = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"

    @Test
    fun `no image is nothing to compare`() {
        // A first install: there is no Ubuntu yet, so there is nothing stale about it.
        assertEquals(RootfsSpec.State.Missing, RootfsSpec.state(ready = false, stamp = null, wanted = wanted))
        assertEquals(RootfsSpec.State.Missing, RootfsSpec.state(ready = false, stamp = wanted, wanted = wanted))
        assertFalse(RootfsSpec.isStale(RootfsSpec.State.Missing))
    }

    @Test
    fun `an image that predates the stamp is adopted, not called out of date`() {
        // Every install from before this existed is in this state, and the app cannot tell which base it came from.
        // Reporting it as stale would delete Ubuntu for nothing, so it is settled silently instead.
        val state = RootfsSpec.state(ready = true, stamp = null, wanted = wanted)
        assertEquals(RootfsSpec.State.Unknown, state)
        assertTrue(RootfsSpec.adopt(state))
        assertFalse(RootfsSpec.isStale(state))
        assertEquals(RootfsSpec.State.Unknown, RootfsSpec.state(ready = true, stamp = "  ", wanted = wanted))
    }

    @Test
    fun `the same base is current`() {
        assertEquals(RootfsSpec.State.Current, RootfsSpec.state(true, wanted, wanted))
        // The file is written by us and may have a trailing newline or different case; neither is a new base.
        assertEquals(RootfsSpec.State.Current, RootfsSpec.state(true, "$wanted\n", wanted))
        assertEquals(RootfsSpec.State.Current, RootfsSpec.state(true, wanted.uppercase(), wanted.lowercase()))
        assertFalse(RootfsSpec.adopt(RootfsSpec.State.Current))
        assertFalse(RootfsSpec.isStale(RootfsSpec.State.Current))
    }

    @Test
    fun `a different base is stale, and only that`() {
        val stale = RootfsSpec.state(true, "0".repeat(64), wanted)
        assertEquals(RootfsSpec.State.Stale, stale)
        assertTrue(RootfsSpec.isStale(stale))
        // Stale is never adopted: the point of noticing is to keep saying it until the person acts.
        assertFalse(RootfsSpec.adopt(stale))
        // A shortened or truncated digest is not a match either.
        assertTrue(RootfsSpec.isStale(RootfsSpec.state(true, wanted.take(12), wanted)))
    }
}
