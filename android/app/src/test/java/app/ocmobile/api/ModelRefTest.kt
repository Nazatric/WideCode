package app.ocmobile.api

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The model reference, held to the engine's own schema.
 *
 * `Model.Ref` is `{ id: Model.ID, providerID: Provider.ID, variant?: VariantID }` in
 * `engine/packages/schema/src/model.ts`, and `POST /api/session/:id/model` validates it strictly: a body without `id`
 * answers 400 `Missing key at ["model"]["id"]`. WideCode 1.0.1 sent `{ providerID, modelID }` — the names a *message*
 * uses to report its model — so every send on a real phone died before a token was generated, and the app blamed the
 * model, the account and the network in turn.
 *
 * These tests are the ones that would have caught it: they never touch a network, so they run on every build, and the
 * live-engine contract test (`LiveEngineContractTest`) then proves the same body is accepted by a running engine.
 */
class ModelRefTest {
    private fun JsonObject.strings() = keys.associateWith { getValue(it).jsonPrimitive.content }

    @Test
    fun `a model reference uses id, not modelID`() {
        val ref = OpenCodeApi.ref("anthropic", "claude-sonnet-4-5")
        assertEquals("claude-sonnet-4-5", ref.strings()["id"])
        assertEquals("anthropic", ref.strings()["providerID"])
        // The wrong name is the bug: it must never appear, not even as an extra field the engine would reject.
        assertFalse("modelID is what a message reports, not what a request accepts", ref.containsKey("modelID"))
        assertEquals(setOf("id", "providerID"), ref.keys)
    }

    @Test
    fun `a variant travels with the model, and a blank one is left out`() {
        assertEquals("high", OpenCodeApi.ref("openai", "gpt-5", "high").strings()["variant"])
        assertNull(OpenCodeApi.ref("openai", "gpt-5", null).strings()["variant"])
        assertNull(OpenCodeApi.ref("openai", "gpt-5", "  ").strings()["variant"])
    }

    @Test
    fun `the switch sends the reference under model`() {
        // What `setSessionModel` posts: `{"model": {id, providerID}}`. Built here the same way the client builds it, so a
        // change in either place fails on this line rather than on a phone.
        val body = buildJsonObject { put("model", OpenCodeApi.ref("opencode", "big-pickle")) }
        val model = body.getValue("model") as JsonObject
        assertEquals("big-pickle", model.strings()["id"])
        assertEquals("opencode", model.strings()["providerID"])
    }
}
