package app.ocmobile.widecode.recovery

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * The recovery endpoints of the on-device engine, spoken over the same localhost HTTP server the chat uses.
 *
 * The app owns the password and hands it to the engine as `OPENCODE_PASSWORD` (recovered from the Android Keystore on
 * launch), so every call authenticates as the `opencode` user with HTTP Basic auth — the OpenCode v2 scheme.
 */
interface RecoveryApi {
    suspend fun health(): HealthResponse
    suspend fun policy(): RecoveryPolicy
    suspend fun putPolicy(policy: RecoveryPolicy): RecoveryPolicy
    suspend fun resetHealth(targetKey: String? = null)
    suspend fun postNetworkState(online: Boolean, metered: Boolean?): NetworkStateResponse
    suspend fun resumeSession(sessionID: String)
}

class RecoveryApiClient(
    private val baseUrl: () -> String,
    private val password: () -> String,
    private val user: String = "opencode",
    private val client: OkHttpClient = defaultClient,
) : RecoveryApi {
    companion object {
        private val contentType = "application/json".toMediaType()

        /** The engine is on loopback, so a short connect timeout and a generous read timeout is the right shape. */
        val defaultClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        /** `Basic` header value for the `opencode` user; extracted so a unit test can check the encoding. */
        fun authorizationHeader(user: String, password: String): String {
            val raw = "$user:$password".toByteArray(Charsets.UTF_8)
            return "Basic " + Base64.getEncoder().encodeToString(raw)
        }
    }

    private fun url(path: String): String = baseUrl().trimEnd('/') + path

    private fun builder(path: String): Request.Builder =
        Request.Builder().url(url(path)).header("Authorization", authorizationHeader(user, password()))

    private fun get(path: String) = builder(path).get()

    private fun post(path: String, body: String) = builder(path).post(body.toRequestBody(contentType))

    private fun put(path: String, body: String) = builder(path).put(body.toRequestBody(contentType))

    private suspend fun execute(request: Request, allowEmpty: Boolean = false): String = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            val text = (response.body?.string()).orEmpty()
            if (!response.isSuccessful) throw RecoveryHttpException(response.code, text)
            if (allowEmpty) "" else text
        }
    }

    override suspend fun health(): HealthResponse = RecoveryJson.decodeFromString(execute(get("/api/recovery/health").build()))

    override suspend fun policy(): RecoveryPolicy = RecoveryJson.decodeFromString(execute(get("/api/recovery/policy").build()))

    override suspend fun putPolicy(policy: RecoveryPolicy): RecoveryPolicy {
        val body = RecoveryJson.encodeToString(policy)
        return RecoveryJson.decodeFromString(execute(put("/api/recovery/policy", body).build()))
    }

    override suspend fun resetHealth(targetKey: String?) {
        val body = RecoveryJson.encodeToString(HealthResetPayload(targetKey))
        execute(post("/api/recovery/health/reset", body).build(), allowEmpty = true)
    }

    override suspend fun postNetworkState(online: Boolean, metered: Boolean?): NetworkStateResponse {
        val body = RecoveryJson.encodeToString(NetworkStatePayload(online, metered))
        return RecoveryJson.decodeFromString(execute(post("/api/recovery/network-state", body).build()))
    }

    override suspend fun resumeSession(sessionID: String) {
        execute(post("/api/recovery/session/$sessionID/resume", "{}").build(), allowEmpty = true)
    }
}

/**
 * The engine's stream sends every event as one JSON object, sometimes wrapped in `{ "data": ... }` and sometimes as an
 * SSE `data:` line. Both shapes arrive here; anything that is not a `recovery.*` event is ignored.
 */
object RecoveryEventParser {
    private val ignoredLines = setOf("", "[DONE]")

    /** Extracts the JSON payload from an SSE line or returns the line itself when it already is JSON. */
    fun payloadOf(line: String): String? {
        val trimmed = line.trim()
        if (trimmed in ignoredLines) return null
        if (trimmed.startsWith("data:")) return trimmed.removePrefix("data:").trim().ifEmpty { null }
        return trimmed
    }

    fun parse(line: String): RecoveryEvent? {
        val payload = payloadOf(line) ?: return null
        if (!payload.startsWith("{")) return null
        val element = runCatching { RecoveryJson.parseToJsonElement(payload) }.getOrNull() ?: return null
        val obj = element as? kotlinx.serialization.json.JsonObject ?: return null
        val body = if (obj.containsKey("type")) obj else (obj["data"] as? kotlinx.serialization.json.JsonObject) ?: return null
        val type = body["type"]?.jsonPrimitive?.content ?: return null
        if (!RecoveryEvent.isRecovery(type)) return null
        return runCatching { RecoveryJson.decodeFromJsonElement(RecoveryEvent.serializer(), body) }.getOrNull()
    }
}

/** Small helper so callers can log a readable body without importing kotlinx.json everywhere. */
internal fun String.previewJson(): String = take(300)
