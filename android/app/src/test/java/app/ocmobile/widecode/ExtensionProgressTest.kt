package app.ocmobile.widecode

import app.ocmobile.data.Extension
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The install card counts: "2 of 4 · apt-get install nodejs" is the difference between a wait with a shape and a
 * spinner that might mean nothing. The numbers come from the engine's plan, so the count can never run past it.
 */
class ExtensionProgressTest {
    private fun installing(step: Int, steps: List<String>, message: String = "Installing") = Extension(
        id = "mcp:ghidra",
        kind = "mcp",
        name = "ghidra",
        state = "installing",
        steps = steps,
        step = step,
        message = message,
    )

    @Test
    fun `the line names the step that is running and how many there are`() {
        val e = installing(2, listOf("apt-get install openjdk-21-jdk", "apt-get install radare2", "download GhidraMCP"))
        assertEquals("2 of 3 · apt-get install radare2", e.progress)
        assertEquals(2f / 3f, e.progressFraction, 0.001f)
    }

    @Test
    fun `before the first step the line is the first step, not nothing`() {
        val e = installing(0, listOf("apt-get install nodejs", "npm install -g server"))
        assertEquals("1 of 2 · apt-get install nodejs", e.progress)
        assertEquals(0f, e.progressFraction, 0.001f)
    }

    @Test
    fun `a plan with no steps falls back to the engine's own sentence and no bar`() {
        val e = installing(0, emptyList(), "Cloning the repository")
        assertEquals("Cloning the repository", e.progress)
        assertEquals(-1f, e.progressFraction, 0.001f)
        // "Installing" alone says nothing new next to the state word, so it is not repeated.
        assertNull(installing(0, emptyList(), "Installing").progress)
    }

    @Test
    fun `a step past the end of the plan is clamped rather than shown as a wrong number`() {
        val e = installing(9, listOf("a", "b"))
        assertEquals("2 of 2 · b", e.progress)
        assertEquals(1f, e.progressFraction, 0.001f)
    }

    @Test
    fun `a record that is not installing has no progress at all`() {
        val done = Extension(id = "mcp:x", kind = "mcp", name = "x", state = "installed", steps = listOf("a"), step = 1)
        assertNull(done.progress)
        assertEquals(-1f, done.progressFraction, 0.001f)
    }
}
