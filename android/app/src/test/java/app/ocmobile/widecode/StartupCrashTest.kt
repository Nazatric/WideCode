package app.ocmobile.widecode

import app.ocmobile.data.BugReport
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Closed the moment I opened it" has to be distinguishable from "closed after twenty minutes", because only the first
 * one is worth a recovery screen on the next launch. The crash file records the launch it belonged to; the decision is
 * a pure function so it can be argued with here instead of on a phone.
 */
class StartupCrashTest {
    private val launch = 1_700_000_000_000L

    @Test
    fun `a crash a second after launch is a startup crash`() {
        assertTrue(BugReport.isStartupCrash(crashedAt = launch, wroteAt = launch + 900, launchAt = launch + 60_000))
    }

    @Test
    fun `a crash at the edge of the window still counts, one past it does not`() {
        assertTrue(BugReport.isStartupCrash(launch, launch + BugReport.LAUNCH_WINDOW_MS, launch + 60_000))
        assertFalse(BugReport.isStartupCrash(launch, launch + BugReport.LAUNCH_WINDOW_MS + 1, launch + 60_000))
    }

    @Test
    fun `a crash in a long session is not reported as a startup crash`() {
        assertFalse(BugReport.isStartupCrash(launch, launch + 20 * 60_000, launch + 3_600_000))
    }

    @Test
    fun `a crash file from days ago is history, not a symptom of this install`() {
        assertFalse(BugReport.isStartupCrash(launch, launch + 500, launch + 3 * 24 * 3_600_000))
    }

    @Test
    fun `a file with no launch marker cannot claim to be a startup crash`() {
        // Older builds wrote no `launch=` line; the file's own timestamp then says nothing about how the app died.
        assertFalse(BugReport.isStartupCrash(null, launch + 500, launch + 60_000))
    }
}
