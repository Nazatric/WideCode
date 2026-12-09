package app.ocmobile.widecode

import app.ocmobile.data.ConnectorSecrets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What a person types into a connector's secret field. The rule is the same one the dialog follows: a line that is
 * neither `KEY=VALUE` nor `Name: value` is *named* rather than guessed at, because a guess puts a token in a header
 * nobody sends and the connector fails with an empty 401 instead.
 */
class ConnectorSecretsParseTest {
    @Test
    fun `key equals value lines, and header lines, both parse`() {
        val (values, bad) = ConnectorSecrets.parse(
            """
            # a comment
            GITHUB_TOKEN=ghp_abc123

            X-Api-Key: s3cr3t
            """.trimIndent(),
        )
        assertTrue(bad.isEmpty())
        assertEquals(mapOf("GITHUB_TOKEN" to "ghp_abc123", "X-Api-Key" to "s3cr3t"), values)
    }

    @Test
    fun `a quoted value keeps its content and loses its quotes`() {
        val (values, _) = ConnectorSecrets.parse("""TOKEN="a b c"""")
        assertEquals("a b c", values["TOKEN"])
        val (single, _) = ConnectorSecrets.parse("TOKEN='a b c'")
        assertEquals("a b c", single["TOKEN"])
    }

    @Test
    fun `the first separator wins, so a URL in a value survives`() {
        val (values, bad) = ConnectorSecrets.parse("DATABASE_URL=postgres://user:pw@host:5432/db")
        assertTrue(bad.isEmpty())
        assertEquals("postgres://user:pw@host:5432/db", values["DATABASE_URL"])
    }

    @Test
    fun `a line with no separator is reported, not silently dropped`() {
        val (values, bad) = ConnectorSecrets.parse("GITHUB_TOKEN=abc\njust-a-token\nAPI_KEY=xyz")
        assertEquals(listOf("just-a-token"), bad)
        assertEquals(setOf("GITHUB_TOKEN", "API_KEY"), values.keys)
        // Nothing after the bad line is lost: one mistake does not throw away the rest of the form.
        assertEquals("xyz", values["API_KEY"])
    }

    @Test
    fun `a name with no value is reported too`() {
        val (values, bad) = ConnectorSecrets.parse("EMPTY=\n=oops")
        assertTrue(values.isEmpty())
        assertEquals(listOf("EMPTY=", "=oops"), bad)
    }
}
