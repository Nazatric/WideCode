package app.ocmobile.live

import app.ocmobile.api.EngineEndpoint
import app.ocmobile.api.OpenCodeApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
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

    /**
     * `v1.0.2`, bug 1, proved on a running engine: the model switch takes `{id, providerID}`, and the shape that broke
     * every send is refused by the same server with the same 400 the phone showed.
     */
    @Test(timeout = 120_000)
    fun `a model switch is accepted with the reference the schema declares`() = runBlocking {
        val session = api.createSession(directory, title = "model ref")
        val (providerID, modelID) = pickModel()
        // The call the app makes before every prompt: `POST /api/session/:id/model` with `{"model": {id, providerID}}`.
        api.setSessionModel(session.id, directory, providerID, modelID, variant = null)

        // And the body that used to be sent, on the same session: a contract that accepted both shapes would let the
        // bug come back unnoticed, so this has to keep being refused.
        val (code, body) = postModelRaw(
            session.id,
            buildJsonObject { put("model", buildJsonObject { put("providerID", providerID); put("modelID", modelID) }) },
        )
        assertEquals("the modelID shape must still be refused, got $code: $body", 400, code)
        // The body is JSON, so the path arrives escaped: {"message":"Missing key\n  at [\"model\"][\"id\"]"}.
        assertTrue("the engine names the missing key, as the phone showed: $body", body.contains("Missing key"))
        // Not the exact escaping: the body is JSON, and a formatting change in the engine's errors must not fail a
        // contract test. What matters is that it points at model→id rather than at the model itself.
        assertTrue("and the path it names is model→id: $body", body.contains("model") && body.contains("id"))
    }

    /** `v1.0.2`, bug 1, end to end: a prompt sent with a real model reference is accepted, not 400. */
    @Test(timeout = 180_000)
    fun `a prompt with a real model reference is accepted`() = runBlocking {
        val session = api.createSession(directory, title = "prompt with model")
        val (providerID, modelID) = pickModel()
        val parts = kotlinx.serialization.json.buildJsonArray {
            add(kotlinx.serialization.json.buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("text"))
                put("text", kotlinx.serialization.json.JsonPrimitive("hi"))
            })
        }
        // No provider key is configured in CI, so the turn itself may end in an error event — but the *request* must be
        // accepted. A `Missing key` here is the exact failure of 1.0.1, and it throws out of promptAsync.
        api.promptAsync(session.id, directory, parts, providerID, modelID, agent = null, variant = null)
        val messages = api.messages(session.id, directory, limit = 50)
        assertTrue("the user's message must be in the transcript", messages.any { it.info.role == "user" })
    }

    /** `v1.0.2`, bug 8: the Plugins tab must have something in it. */
    @Test(timeout = 120_000)
    fun `the catalog carries plugins, not only servers and skills`() = runBlocking {
        val plugins = api.extensionCatalog(kind = "plugin")
        assertTrue("GET /api/extensions/catalog?kind=plugin must return the shipped plugins, got ${plugins.size}", plugins.size >= 3)
        assertTrue("they are npm packages, which is what the installer runs", plugins.all { it.source.startsWith("npm:") })
    }

    /** `v1.0.2`, bug 7: the Ghidra entry is the headless server that can start on a phone. */
    @Test(timeout = 120_000)
    fun `the shipped Ghidra entry is the headless one`() = runBlocking {
        val ghidra = api.extensionCatalog(kind = "mcp").first { it.id == "ghidra" }
        assertEquals("github:samudoria/ghidra-headless-mcp", ghidra.source)
        assertTrue("it needs Python and Ghidra: ${ghidra.requirements}", ghidra.requirements.orEmpty().containsAll(listOf("python", "ghidra")))
    }

    /** `v1.0.2`, bug 7: the app's own bridge is listed from the start, never as something waiting to be added. */
    @Test(timeout = 120_000)
    fun `the phone bridge is already installed`() = runBlocking {
        val rows = api.extensions(directory)
        val phone = rows.firstOrNull { it.name == "phone" && it.kind == "mcp" }
        assertNotNull("the phone connector must be in the list without asking: ${rows.map { it.id }}", phone)
        assertTrue("and it must not be pending: ${phone!!.state}", phone.state == "installed")
    }

    /** `v1.0.2`, bug 5 and 7: a server that cannot connect carries the reason, in the same read the row paints. */
    @Test(timeout = 180_000)
    fun `a connector that cannot connect carries its reason`() = runBlocking {
        // Nothing listens on port 1: the connection is refused immediately rather than timing out.
        api.mcpAdd(
            "contract-dead",
            buildJsonObject { put("type", "remote"); put("url", "http://127.0.0.1:1/mcp"); put("enabled", true) },
        )
        runCatching { api.mcpConnect("contract-dead") }
        val status = api.mcpStatus()
        val row = status["contract-dead"] as? JsonObject
        assertNotNull("the server must be listed: ${status.keys}", row)
        assertEquals("failed", row!!["status"]?.jsonPrimitive?.content)
        val error = row["error"]?.jsonPrimitive?.content.orEmpty()
        assertTrue("the row must carry why it failed, got '$error'", error.isNotBlank())
        // Cleaned up so a second run of the same engine starts from the same place. A try/catch, not a `runCatching`:
        // this method's expression body has to end in Unit, and a trailing `Result` is an initialization error for the
        // whole JUnit class — which is how the first build of this release failed with only "initializationError".
        try {
            api.mcpDisconnect("contract-dead")
        } catch (_: Throwable) {
            // nothing to clean up if it was never connected
        }
    }

    /** A provider and model the engine itself lists, so the test never invents ids. */
    private suspend fun pickModel(): Pair<String, String> {
        for (provider in api.connectedProviders().providers) {
            val model = provider.models.keys.firstOrNull { it.isNotBlank() }
            if (model != null) return provider.id to model
        }
        error("the engine listed no models, so the model-switch contract cannot be checked")
    }

    /** Posts a raw body to the model route, bypassing the client's own builder, and returns the status and the body. */
    private fun postModelRaw(sessionId: String, body: JsonObject): Pair<Int, String> {
        val target = URL("$url/api/session/$sessionId/model?directory=" + URLEncoder.encode(directory, "UTF-8"))
        val connection = (target.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 30_000
            setRequestProperty("content-type", "application/json")
            setRequestProperty("authorization", "Basic " + Base64.getEncoder().encodeToString("opencode:$password".toByteArray()))
        }
        return try {
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            code to (runCatching { stream?.readBytes()?.decodeToString() }.getOrNull() ?: "")
        } finally {
            connection.disconnect()
        }
    }
}
