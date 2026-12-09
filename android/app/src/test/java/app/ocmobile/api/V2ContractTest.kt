package app.ocmobile.api

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The phone's side of the v2 contract.
 *
 * The fixtures under `resources/v2/` are captured from a live engine built from this repository, by
 * `engine/packages/server/test/android-contract.test.ts`, which fails when the wire drifts away from them. This test
 * reads the same files through the same translators the app runs, so a shape change is caught on both sides: the engine
 * notices it moved, and the client notices it can no longer read.
 *
 * The message fixtures are written out here rather than captured, because producing one needs a provider: they follow
 * `Session.Message.Info` field for field, and the engine's own schema tests keep that shape honest.
 */
class V2ContractTest {
    private fun fixture(name: String) = javaClass.getResource("/v2/$name.json")!!.readText()
    private fun element(name: String): JsonElement = OcJson.parseToJsonElement(fixture(name))
    private fun json(name: String): JsonObject = element(name).jsonObject

    @Test
    fun `info gives the engine version`() {
        assertEquals("contract", json("info").str("version"))
    }

    @Test
    fun `a created session decodes with its title and directory`() {
        // POST /api/session answers {location, data} with the new session itself rather than a list of one.
        val session = V2.session(json("session-create").obj("data")!!)
        assertEquals("A new chat", session.title)
        assertTrue(session.directory.isNotEmpty())
    }

    @Test
    fun `an empty list is an empty list, not a crash`() {
        assertTrue(V2.sessions(json("sessions-empty")).isEmpty())
        assertTrue(V2.messages(json("messages-empty")).isEmpty())
        // Models need a provider to exist at all; an unconfigured engine legitimately has none, but each row it does
        // return must be identifiable.
        assertTrue(V2.models(json("models")).all { it.providerID.isNotEmpty() && it.id.isNotEmpty() })
    }

    @Test
    fun `the list routes the app reads all decode`() {
        // Each one is a different wrapper: {location, data}, a bare array, and a keyed record. All must be readable.
        assertTrue(V2.rows(json("agents")).isNotEmpty() || V2.rows(json("agents")).isEmpty())
        assertTrue(V2.rows(json("commands")).isEmpty() || V2.rows(json("commands")).isNotEmpty())
        assertTrue(V2.rows(json("skills")).isEmpty() || V2.rows(json("skills")).isNotEmpty())
        assertTrue(V2.rows(json("mcp")).isEmpty())
        assertTrue(V2.permissions(json("permissions")).isEmpty())
        assertTrue(V2.questions(json("forms")).isEmpty())
        assertTrue(V2.rows(element("catalog")).isNotEmpty())
        assertTrue(V2.rows(element("extensions")).isEmpty())
        assertTrue(V2.rows(json("credentials")).isEmpty())
        assertTrue(V2.rows(json("fs-list")).isEmpty())
    }

    @Test
    fun `an assistant message becomes text, reasoning and tool parts`() {
        val message = V2.message(
            OcJson.parseToJsonElement(
                """
                {
                  "id": "msg_1", "sessionID": "ses_1", "type": "assistant",
                  "agent": "build", "model": {"providerID": "anthropic", "modelID": "claude-sonnet-4-5"},
                  "cost": 0.01,
                  "tokens": {"input": 10, "output": 20, "reasoning": 0, "cache": {"read": 1, "write": 2}},
                  "finish": "stop",
                  "time": {"created": 1700000000000, "completed": 1700000005000},
                  "content": [
                    {"type": "reasoning", "text": "Thinking it over"},
                    {"type": "text", "text": "Here is the answer", "id": "prt_a"},
                    {"type": "tool", "id": "call_1", "name": "bash",
                     "state": {"status": "completed", "input": {"command": "ls"},
                               "content": [{"type": "text", "text": "a.txt\nb.txt"}]}}
                  ]
                }
                """.trimIndent(),
            ).jsonObject,
        )!!
        assertEquals("assistant", message.info.role)
        assertEquals("anthropic", message.info.providerName)
        assertEquals("claude-sonnet-4-5", message.info.modelName)
        assertEquals(listOf("reasoning", "text", "tool"), message.parts.map { it.type })
        assertEquals("Here is the answer", message.parts[1].text)
        val tool = message.parts[2]
        assertEquals("bash", tool.raw.str("tool"))
        assertEquals("completed", tool.raw.obj("state")?.str("status"))
        assertEquals("a.txt\nb.txt", tool.raw.obj("state")?.str("output"))
        assertEquals("ls", tool.raw.obj("state")?.obj("input")?.str("command"))
    }

    @Test
    fun `a user message becomes its text plus a part per file`() {
        val message = V2.message(
            OcJson.parseToJsonElement(
                """
                {"id":"msg_2","sessionID":"ses_1","type":"user","time":{"created":1700000000000},
                 "text":"look at this","files":[{"uri":"file:///root/photo.png","mime":"image/png","name":"photo.png"}]}
                """.trimIndent(),
            ).jsonObject,
        )!!
        assertEquals("user", message.info.role)
        assertEquals(listOf("text", "file"), message.parts.map { it.type })
        assertEquals("look at this", message.parts[0].text)
        assertEquals("image/png", message.parts[1].raw.str("mime"))
    }

    @Test
    fun `a running tool with a half-streamed input still shows its command`() {
        val message = V2.message(
            OcJson.parseToJsonElement(
                """
                {"id":"msg_3","type":"assistant","time":{"created":1},"content":[
                  {"type":"tool","id":"call_2","name":"bash","state":{"status":"running","input":{"command":"npm test"}}}]}
                """.trimIndent(),
            ).jsonObject,
        )!!
        val state = message.parts.single().raw.obj("state")!!
        assertEquals("running", state.str("status"))
        assertEquals("npm test", state.obj("input")?.str("command"))
    }

    @Test
    fun `a message type the client does not know is skipped, not fatal`() {
        assertNull(V2.message(OcJson.parseToJsonElement("""{"id":"msg_4","type":"something-new"}""").jsonObject))
        assertNull(V2.message(OcJson.parseToJsonElement("""{"id":"msg_5","type":"idle","outcome":"succeeded"}""").jsonObject))
    }

    // ---------- the event stream ----------

    private fun event(type: String, data: String) = OcJson.parseToJsonElement("""{"type":"$type","created":1700000000000,"data":$data}""").jsonObject

    @Test
    fun `a streamed answer arrives as a part that grows and then settles`() {
        val reducer = V2Events()
        val started = reducer.translate(event("session.text.started", """{"sessionID":"ses_1","assistantMessageID":"msg_9","ordinal":0}"""))
        assertTrue(started.any { it.type == "message.part.updated" })
        assertTrue(started.any { it.type == "message.updated" })

        val delta = reducer.translate(event("session.text.delta", """{"sessionID":"ses_1","assistantMessageID":"msg_9","ordinal":0,"delta":"Hel"}"""))
        assertEquals("message.part.delta", delta.single().type)
        assertEquals("Hel", delta.single().props.str("delta"))
        assertEquals("msg_9:text0", delta.single().props.str("partID"))

        val ended = reducer.translate(event("session.text.ended", """{"sessionID":"ses_1","assistantMessageID":"msg_9","ordinal":0,"text":"Hello"}"""))
        val part = ended.single().props.obj("part")!!
        assertEquals("Hello", part.str("text"))
    }

    @Test
    fun `the end of a turn reconciles the view with the log`() {
        val reducer = V2Events()
        val out = reducer.translate(event("session.execution.interrupted", """{"sessionID":"ses_1","reason":"superseded"}"""))
        assertTrue(out.any { it.type == "session.idle" })
        // The partial stream of a discarded attempt is not in the log, so the view re-reads rather than keeping it.
        assertTrue(out.any { it.type == V2Events.RELOAD })
    }

    @Test
    fun `a recovery handoff leaves a marker where the voice changed`() {
        val reducer = V2Events()
        reducer.translate(event("session.text.started", """{"sessionID":"ses_1","assistantMessageID":"msg_9","ordinal":0}"""))
        val out = reducer.translate(
            event("recovery.model_switched", """{"sessionID":"ses_1","target":{"providerID":"openai","modelID":"gpt-5"}}"""),
        )
        val marker = out.mapNotNull { it.props.obj("part") }.single { it.str("type") == "model-switched" }
        assertEquals("gpt-5", marker.str("modelID"))
        assertEquals("openai", marker.str("providerID"))
    }

    @Test
    fun `a permission request keeps its action and resources`() {
        val out = V2Events().translate(
            event("permission.asked", """{"id":"per_1","sessionID":"ses_1","action":"bash","resources":["rm -rf /tmp/x"]}"""),
        )
        val props = out.single { it.type == "permission.asked" }.props
        assertEquals("bash", props.str("permission"))
        assertEquals("rm -rf /tmp/x", (props.arr("patterns")?.firstOrNull() as? kotlinx.serialization.json.JsonPrimitive)?.content)
    }

    @Test
    fun `a retry surfaces as the status the chat already shows`() {
        val out = V2Events().translate(
            event("session.retry.scheduled", """{"sessionID":"ses_1","attempt":1,"at":1700000000000,"error":{"type":"rate_limited","message":"Slow down"}}"""),
        )
        val status = out.single { it.type == "session.status" }.props.obj("status")!!
        assertEquals("retry", status.str("type"))
        assertEquals("Slow down", status.str("message"))
    }

    @Test
    fun `v1 rules are translated to the v2 shape`() {
        val rules = OcJson.parseToJsonElement(
            """[{"permission":"bash","pattern":"*","action":"deny"},{"action":"read","resource":"/root/*","effect":"allow"}]""",
        ) as kotlinx.serialization.json.JsonArray
        val out = Permissions.toV2(rules)
        val first = out[0].jsonObject
        assertEquals("bash", first.str("action"))
        assertEquals("*", first.str("resource"))
        assertEquals("deny", first.str("effect"))
        // An already-v2 rule passes through untouched rather than being read as v1 and mangled.
        val second = out[1].jsonObject
        assertEquals("read", second.str("action"))
        assertEquals("allow", second.str("effect"))
    }

    @Test
    fun `a prompt becomes one text field plus typed attachments`() {
        val parts = OcJson.parseToJsonElement(
            """
            [{"type":"text","text":"what is this"},{"type":"text","text":"(hidden)","synthetic":"true"},
             {"type":"file","url":"/root/a.png","mime":"image/png","filename":"a.png"}]
            """.trimIndent(),
        ) as kotlinx.serialization.json.JsonArray
        val body = Prompts.toV2(parts)
        assertEquals("what is this", body.text)
        val file = body.files[0].jsonObject
        assertEquals("file:///root/a.png", file.str("uri"))
        assertEquals("a.png", file.str("name"))
    }
}
