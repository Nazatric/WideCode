package app.ocmobile.live

import app.ocmobile.api.EngineEndpoint
import app.ocmobile.api.OpenCodeApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * The app's real client against a real engine.
 *
 * Every other test here is a shape written down twice: once in the engine's schema and once in the Kotlin that reads it.
 * That is exactly how `v1.0.0` shipped with a chat screen that said "The engine did not return the new session" — the
 * engine was fine, the client was reading a `{data: {...}}` envelope as if it had to be an array — and no unit test could
 * see it, because the only thing that ever disagreed was the server.
 *
 * So CI boots the compiled engine on localhost and runs these against it. The tests are skipped, not failed, when no
 * engine is offered (`WIDECODE_LIVE_ENGINE_URL`), so a plain `testDebugUnitTest` on a laptop still works.
 */
class LiveEngineContractTest {
    private val url = System.getenv("WIDECODE_LIVE_ENGINE_URL").orEmpty().trimEnd('/')
    private val password = System.getenv("WIDECODE_LIVE_ENGINE_PASSWORD").orEmpty()

    private lateinit var api: OpenCodeApi
    private lateinit var directory: String

    @Before
    fun pointAtTheEngine() {
        assumeTrue("no live engine: set WIDECODE_LIVE_ENGINE_URL", url.isNotEmpty())
        api = OpenCodeApi(endpoint = EngineEndpoint(url, password))
        directory = runBlocking { api.serverDirectory() ?: error("the engine did not say where it is") }
        assertTrue("the engine's own directory must exist: $directory", directory.startsWith("/"))
    }

    @Test(timeout = 120_000)
    fun `health answers with a version`() = runBlocking {
        val version = api.healthVersionOrThrow()
        assertNotNull("GET /api/info must carry a version", version)
        assertTrue("a version, not an empty string: $version", version!!.isNotBlank())
    }

    /** Critical fix 1: the first message anyone sends. */
    @Test(timeout = 120_000)
    fun `a session is created with an id the app can use`() = runBlocking {
        val session = api.createSession(directory, title = "contract test")
        assertTrue("POST /api/session must return an id, got '${session.id}'", session.id.isNotBlank())
        assertTrue("the id the engine made: ${session.id}", session.id.startsWith("ses_"))
        // The title came back, so this is the session that was asked for and not something else.
        assertEquals("contract test", session.title)
    }

    @Test(timeout = 120_000)
    fun `the sidebar sees the session it just created`() = runBlocking {
        val session = api.createSession(directory, title = "listed")
        val rows = api.listSessions(directory)
        assertTrue("GET /api/session must list ${session.id}", rows.any { it.id == session.id })
        assertTrue("the row carries its title", rows.first { it.id == session.id }.title == "listed")
    }

    /** Critical fix 1, second half: the prompt must be accepted, and the message must come back in the transcript. */
    @Test(timeout = 120_000)
    fun `a prompt is accepted and appears in the transcript`() = runBlocking {
        val session = api.createSession(directory, title = "prompt")
        val parts = kotlinx.serialization.json.buildJsonArray {
            add(kotlinx.serialization.json.buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("text"))
                put("text", kotlinx.serialization.json.JsonPrimitive("hi"))
            })
        }
        api.promptAsync(session.id, directory, parts, providerID = null, modelID = null, agent = null, variant = null)
        val messages = api.messages(session.id, directory, limit = 50)
        assertTrue("the prompt must be in the transcript", messages.isNotEmpty())
        assertTrue(
            "the user's own message must be there: ${messages.map { it.info.role }}",
            messages.any { it.info.role == "user" },
        )
    }

    /** Critical fix 2: Discover. */
    @Test(timeout = 120_000)
    fun `the catalog loads and a request parks as pending`() = runBlocking {
        val catalog = api.extensionCatalog()
        assertTrue("GET /api/extensions/catalog must not be empty", catalog.isNotEmpty())
        assertTrue("every entry names a source", catalog.all { it.source.isNotBlank() })

        val record = api.extensionRequest("builtin:phone", "mcp", "Phone", directory = directory)
        assertTrue("the record has an id", record.id.isNotBlank())
        assertTrue(
            "asking must park the record as pending or already installed, never fail: ${record.state}",
            record.state == "pending" || record.state == "installed",
        )
        assertTrue("and it is listed", api.extensions(directory).any { it.id == record.id })
    }

    /** Critical fix 3: Connectors. */
    @Test(timeout = 180_000)
    fun `the phone connector can be switched on and off`() = runBlocking {
        val record = api.extensionRequest("builtin:phone", "mcp", "Phone", directory = directory)
        val approved = api.extensionApprove(record.id)
        assertEquals("an approval must end installed, not failed", "installed", approved.state)

        val on = api.extensionToggle(approved.id, true)
        // Whether the bridge itself answers is the app's business (it is not running in CI); the *engine call* must
        // succeed and must say something about the connection instead of throwing or snapping back silently.
        assertNotNull("switching on must report a connection state", on.status)
        val off = api.extensionToggle(approved.id, false)
        assertEquals("switching off must report disabled", "disabled", off.status)
    }

    @Test(timeout = 120_000)
    fun `connectors list is readable, empty or not`() = runBlocking {
        val status = api.mcpStatus()
        // The screen paints this object; it must parse with no servers as well as with some.
        assertNotNull(status)
    }
}
