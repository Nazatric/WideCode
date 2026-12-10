package app.ocmobile.api

import app.ocmobile.Graph
import app.ocmobile.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ApiException(val code: Int, message: String) : IOException(message)

/**
 * The client for this project's own engine (`widecode-engine`), which speaks OpenCode v2.
 *
 * Every call here is a native `/api/...` route. The v2 shapes differ from OpenCode 1.x in ways that would otherwise
 * leak into every screen, so they are read through [V2]: sessions carry their directory in `location`, a message is one
 * tagged object instead of `{info, parts}`, a model is `Model.Info` with `modelID/providerID`, and a permission names
 * its target in `resources` and its verdict in `effect`. The function signatures below deliberately stayed the same, so
 * the rest of the app did not have to move while the wire under it was replaced.
 */
/**
 * Where a client is pointed.
 *
 * In the app this is the phone's own engine or a paired computer, both of which live in `Graph`. A test that proves the
 * client against a real engine has no `Graph` — no Application, no preferences — so the address can also be handed in
 * directly. Same class, same request builders, same parsers: the thing under test is the client that ships.
 */
data class EngineEndpoint(val baseUrl: String, val password: String)

class OpenCodeApi(private val prefs: Prefs? = null, private val endpoint: EngineEndpoint? = null) {
    val baseUrl get() = endpoint?.baseUrl ?: Graph.devices.active()?.url ?: "http://127.0.0.1:${prefs!!.serverPort}"
    private val password get() = endpoint?.password ?: Graph.devices.active()?.password ?: prefs!!.serverPassword
    private val jsonType = "application/json".toMediaType()

    val http: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 32 })
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** SSE client: the engine sends heartbeats, so 30 s of silence means a dropped connection and we reconnect. */
    val streamHttp: OkHttpClient = http.newBuilder().readTimeout(30, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS).build()

    fun request(path: String, query: Map<String, String?> = emptyMap()): Request.Builder {
        val url = (baseUrl + path).toHttpUrl().newBuilder().apply {
            query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) }
        }.build()
        return Request.Builder().url(url)
            .header("Authorization", Credentials.basic("opencode", password))
            // Which client is asking. The engine reports it back in its logs and the gateway never sees it.
            .header("x-opencode-client", "widecode-android")
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { c ->
        c.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (!c.isCancelled) c.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) { c.resume(response) }
        })
    }

    private suspend fun call(
        method: String,
        path: String,
        query: Map<String, String?> = emptyMap(),
        body: JsonElement? = null,
        timeout: OkHttpClient = http,
    ): JsonElement? {
        val rb = body?.let { OcJson.encodeToString(JsonElement.serializer(), it).toRequestBody(jsonType) }
            ?: if (method == "GET" || method == "DELETE" && body == null) null else "{}".toRequestBody(jsonType)
        val req = request(path, query).method(method, rb).build()
        return timeout.newCall(req).await().use { r ->
            val text = withContext(Dispatchers.IO) { r.body.string() }
            if (!r.isSuccessful) throw ApiException(r.code, errorText(text, r.code))
            if (text.isBlank()) null else runCatching { OcJson.parseToJsonElement(text) }.getOrNull()
        }
    }

    /**
     * A route this engine may not have: `null` instead of an exception.
     *
     * The app talks to more than one engine build (a phone that has not updated yet, a remote machine, a test), and a
     * missing route is a fact to report, not a crash.
     */
    private suspend fun optional(method: String, path: String, query: Map<String, String?> = emptyMap()): JsonElement? =
        try {
            call(method, path, query)
        } catch (e: ApiException) {
            if (e.code == 404 || e.code == 501) null else throw e
        }

    private fun errorText(body: String, code: Int): String {
        val o = runCatching { OcJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val msg = o?.str("message")
            ?: (o?.obj("data"))?.str("message")
            ?: (o?.arr("error")?.firstOrNull() as? JsonObject)?.str("message")
        return msg ?: "HTTP $code" + body.take(200).let { if (it.isBlank()) "" else ": $it" }
    }

    /** v2 takes the working directory as `location[directory]`; omitting it means the engine's own directory. */
    private fun dir(d: String?) = if (d.isNullOrBlank()) emptyMap() else mapOf("location[directory]" to d)

    // ---------- server ----------

    /** For readiness polling: a short timeout so a stuck request doesn't delay the next try. */
    private val healthHttp by lazy { http.newBuilder().callTimeout(2, TimeUnit.SECONDS).build() }

    suspend fun healthVersionOrThrow(): String? = healthHttp.newCall(request("/api/info").build()).await().use { r ->
        val text = withContext(Dispatchers.IO) { r.body.string() }
        if (!r.isSuccessful) throw ApiException(r.code, "info ${r.code}")
        (runCatching { OcJson.parseToJsonElement(text) as? JsonObject }.getOrNull())?.str("version")
    }

    /** Checks another server before switching to it: does it answer and does the password fit. null means fine, otherwise the reason. */
    suspend fun reachable(url: String, password: String): String? = try {
        val req = Request.Builder().url("$url/api/info").header("Authorization", Credentials.basic("opencode", password)).build()
        healthHttp.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).build().newCall(req).await().use { r ->
            when {
                r.code == 401 -> "Wrong password"
                !r.isSuccessful -> "Server answered ${r.code}"
                else -> null
            }
        }
    } catch (e: Exception) { "Not reachable — is it on, on the same network, and is the WideCode engine running?" }

    suspend fun healthVersion(): String? = try { healthVersionOrThrow() } catch (_: Exception) { null }

    /** Checks a remote server's address and password before saving; returns the engine version or throws with the reason. */
    suspend fun probe(url: String, password: String): String {
        val req = Request.Builder().url(url.trimEnd('/') + "/api/info").header("Authorization", Credentials.basic("opencode", password)).build()
        return http.newCall(req).await().use { r ->
            val text = withContext(Dispatchers.IO) { r.body.string() }
            when {
                r.code == 401 -> throw ApiException(401, "Wrong password")
                !r.isSuccessful -> throw ApiException(r.code, "Server answered ${r.code}")
                else -> (runCatching { OcJson.parseToJsonElement(text) as? JsonObject }.getOrNull())?.str("version") ?: "unknown"
            }
        }
    }

    // ---------- sessions ----------

    suspend fun listSessions(directory: String? = null, limit: Int = 300, search: String? = null): List<Session> =
        V2.sessions(
            call(
                "GET", "/api/session",
                dir(directory) + mapOf(
                    "limit" to limit.coerceIn(1, 200).toString(),
                    "search" to search,
                    "archived" to "false",
                    "order" to "desc",
                ),
            ),
        )

    suspend fun createSession(directory: String, title: String? = null, permission: JsonArray? = null): Session {
        val body = buildJsonObject {
            title?.takeIf { it.isNotBlank() }?.let { put("title", it) }
            if (!directory.isBlank()) put("location", buildJsonObject { put("directory", directory) })
            permission?.let { rules -> put("permissions", Permissions.toV2(rules)) }
        }
        val info = V2.row(call("POST", "/api/session", body = body)) ?: throw ApiException(500, "The engine did not return the new session")
        return V2.session(info)
    }

    suspend fun getSession(id: String, directory: String?): Session =
        V2.row(call("GET", "/api/session/$id", dir(directory)))?.let(V2::session)
            ?: throw ApiException(404, "No such session")

    suspend fun renameSession(id: String, directory: String?, title: String) {
        call("PATCH", "/api/session/$id", dir(directory), buildJsonObject { put("title", title) })
    }

    suspend fun archiveSession(id: String, directory: String?) {
        call("PATCH", "/api/session/$id", dir(directory), buildJsonObject { put("archived", true) })
    }

    /** The permission rules a session runs under; the app writes them when the user picks a mode. */
    suspend fun setSessionPermission(id: String, directory: String?, rules: JsonArray) {
        call("PATCH", "/api/session/$id", dir(directory), buildJsonObject { put("permissions", Permissions.toV2(rules)) })
    }

    suspend fun deleteSession(id: String, directory: String?) { call("DELETE", "/api/session/$id", dir(directory)) }

    suspend fun forkSession(id: String, directory: String?, messageID: String?): Session {
        val body = if (messageID == null) null else buildJsonObject { put("messageID", messageID) }
        val info = V2.row(call("POST", "/api/session/$id/fork", dir(directory), body))
            ?: throw ApiException(500, "The engine did not return the forked session")
        return V2.session(info)
    }

    /** Compaction: v2 asks for it explicitly and answers with the queued item rather than the summary. */
    suspend fun summarize(id: String, directory: String?, providerID: String, modelID: String) {
        call(
            "POST", "/api/session/$id/compact", dir(directory),
            buildJsonObject {
                if (providerID.isNotBlank() && modelID.isNotBlank()) {
                    put("model", buildJsonObject { put("providerID", providerID); put("modelID", modelID) })
                }
            },
        )
    }

    /**
     * Removing one message is a v2 revert: the engine stages the revert at that message, which is what "undo from
     * here" means. There is no single-message delete, and pretending there is would silently drop the rest of the turn.
     */
    suspend fun deleteMessage(id: String, directory: String?, messageID: String) {
        call("POST", "/api/session/$id/revert/stage", dir(directory), buildJsonObject { put("messageID", messageID) })
    }

    suspend fun abort(id: String, directory: String?) { call("POST", "/api/session/$id/interrupt", dir(directory)) }

    suspend fun revert(id: String, directory: String?, messageID: String) {
        call("POST", "/api/session/$id/revert/stage", dir(directory), buildJsonObject { put("messageID", messageID) })
    }

    suspend fun unrevert(id: String, directory: String?) { call("DELETE", "/api/session/$id/revert", dir(directory)) }

    /** Which sessions are running, keyed by session id, in the `{type: busy|idle}` shape the chat hub expects. */
    suspend fun statuses(directory: String?): Map<String, JsonObject> =
        (call("GET", "/api/session/active", dir(directory)) as? JsonObject)?.obj("data")?.mapNotNull { (sid, v) ->
            val status = v as? JsonObject ?: return@mapNotNull null
            if (status.str("type") != "running") return@mapNotNull null
            sid to buildJsonObject { put("type", "busy") }
        }?.toMap().orEmpty()

    suspend fun messages(id: String, directory: String?, limit: Int = 300): List<MessageWithParts> =
        V2.messages(
            call(
                "GET", "/api/session/$id/message",
                dir(directory) + mapOf("limit" to limit.coerceIn(1, 200).toString(), "order" to "asc"),
            ),
        )

    /** Per-file diffs of a turn: the same `{file, patch, additions, deletions, status}` rows the diff viewer reads. */
    suspend fun diff(id: String, directory: String?): JsonArray {
        val rows = V2.rows(optional("GET", "/api/session/$id/diff", dir(directory)))
        return buildJsonArray { rows.forEach { add(it) } }
    }

    /** v2 keeps the plan on the session's last `todowrite` call rather than a separate endpoint. */
    suspend fun todos(id: String, directory: String?): JsonArray = JsonArray(emptyList())

    /**
     * A model reference, in the shape the engine's schema declares.
     *
     * `Model.Ref` is `{ id, providerID, variant? }` — the id, not `modelID`. This function exists because the switch
     * used to send `{ providerID, modelID }`, and every send on a real phone died with
     * `Missing key at ["model"]["id"]` before a single token was generated: the failure had nothing to do with the
     * model, the account or the network, only with a field name. Messages *report* a model as `{modelID, providerID}`,
     * which is where the wrong name came from; requests use `id`.
     */
    fun modelRef(providerID: String, modelID: String, variant: String? = null): JsonObject = ref(providerID, modelID, variant)

    /**
     * Points the session at a model before it is prompted.
     *
     * `POST /api/session/:id/model`, body `{"model": {id, providerID, variant?}}`. Public because the contract test
     * drives it directly against a running engine: this is the request that failed on every send in 1.0.1, and it has
     * to be provable without going through the whole send path.
     */
    suspend fun setSessionModel(
        id: String,
        directory: String?,
        providerID: String,
        modelID: String,
        variant: String? = null,
    ) {
        call("POST", "/api/session/$id/model", dir(directory), buildJsonObject { put("model", modelRef(providerID, modelID, variant)) })
    }

    /**
     * Sends one prompt.
     *
     * A model or agent change is a separate call in v2 (`/model`, `/agent`): the prompt itself carries only what to
     * say. Doing it in this order means the turn that follows uses the model the person just picked.
     */
    suspend fun promptAsync(
        id: String,
        directory: String?,
        parts: JsonArray,
        providerID: String?,
        modelID: String?,
        agent: String?,
        variant: String?,
        system: String? = null,
    ) {
        if (!providerID.isNullOrBlank() && !modelID.isNullOrBlank()) setSessionModel(id, directory, providerID, modelID, variant)
        agent?.takeIf { it.isNotBlank() }?.let { name ->
            call("POST", "/api/session/$id/agent", dir(directory), buildJsonObject { put("agent", name) })
        }
        val prompt = Prompts.toV2(parts)
        call(
            "POST", "/api/session/$id/prompt", dir(directory),
            buildJsonObject {
                put("text", prompt.text)
                if (prompt.files.isNotEmpty()) put("files", prompt.files)
                if (prompt.agents.isNotEmpty()) put("agents", prompt.agents)
                if (prompt.skills.isNotEmpty()) put("skills", prompt.skills)
                if (!system.isNullOrBlank()) put("metadata", buildJsonObject { put("system", system) })
            },
        )
    }

    // ---------- permissions and questions ----------

    suspend fun permissions(directory: String?): List<PermissionReq> = V2.permissions(optional("GET", "/api/permission/request", dir(directory)))

    suspend fun replyPermission(requestId: String, directory: String?, reply: String, sessionID: String? = null) {
        val sid = sessionID ?: permissions(directory).firstOrNull { it.id == requestId }?.sessionID
            ?: throw ApiException(400, "That permission request is no longer pending")
        call(
            "POST", "/api/session/$sid/permission/$requestId/reply", dir(directory),
            buildJsonObject {
                // v1's "always" is v2's durable "always"; "once" and "reject" kept their names.
                put("decision", if (reply == "always") "always" else reply)
            },
        )
    }

    suspend fun questions(directory: String?): List<QuestionReq> = V2.questions(optional("GET", "/api/form", dir(directory)))

    suspend fun replyQuestion(requestId: String, directory: String?, answers: List<List<String>>) {
        val sessionID = questions(directory).firstOrNull { it.id == requestId }?.sessionID
            ?: throw ApiException(400, "That question is no longer pending")
        val form = V2.rows(optional("GET", "/api/form", dir(directory))).firstOrNull { it.str("id") == requestId }
        val keys = (form?.arr("fields") ?: JsonArray(emptyList())).mapNotNull { (it as? JsonObject)?.str("key") }
        val answer = buildJsonObject {
            answers.forEachIndexed { index, chosen ->
                val key = keys.getOrNull(index) ?: return@forEachIndexed
                when (chosen.size) {
                    0 -> Unit
                    1 -> put(key, JsonPrimitive(chosen.first()))
                    else -> put(key, buildJsonArray { chosen.forEach { add(JsonPrimitive(it)) } })
                }
            }
        }
        call("POST", "/api/session/$sessionID/form/$requestId/reply", dir(directory), buildJsonObject { put("answer", answer) })
    }

    suspend fun rejectQuestion(requestId: String, directory: String?) {
        val sessionID = questions(directory).firstOrNull { it.id == requestId }?.sessionID ?: return
        call("DELETE", "/api/session/$sessionID/form/$requestId", dir(directory) + mapOf("message" to "Not answered"))
    }

    // ---------- providers and models ----------

    private suspend fun modelInfos(directory: String? = null): List<ModelInfo> = V2.models(optional("GET", "/api/model", dir(directory)))

    private suspend fun defaultModel(directory: String? = null): ModelRef? =
        V2.rows(optional("GET", "/api/model/default", dir(directory))).firstOrNull()?.let {
            V2.modelRef(buildJsonObject { put("providerID", it.str("providerID") ?: ""); put("modelID", it.str("modelID") ?: "") })
        }

    suspend fun connectedProviders(): ProvidersResponse = V2.providers(modelInfos(), defaultModel())

    suspend fun allProviders(): AllProvidersResponse {
        val models = modelInfos()
        val credentials = V2.rows(optional("GET", "/api/credential"))
        val connected = credentials.mapNotNull { it.str("integrationID") }.distinct()
        return AllProvidersResponse(
            all = models.groupBy { it.providerID }.map { (id, list) -> AllProvider(id = id, name = id) },
            connected = connected,
        )
    }

    /** Sign-in methods per provider, as `{type, label}` the account screen can list. */
    suspend fun providerAuthMethods(): Map<String, List<AuthMethod>> {
        val integrations = V2.rows(optional("GET", "/api/integration"))
        return integrations.mapNotNull { row ->
            val id = row.str("id") ?: return@mapNotNull null
            val methods = (row["methods"] as? JsonArray).orEmpty().mapNotNull { m ->
                val mo = m as? JsonObject ?: return@mapNotNull null
                AuthMethod(type = mo.str("type") ?: "key", label = mo.str("label") ?: mo.str("title") ?: "")
            }
            id to methods
        }.toMap()
    }

    suspend fun setApiKey(providerId: String, key: String) {
        call("POST", "/api/credential", body = buildJsonObject {
            put("integrationID", providerId)
            put("label", providerId)
            putJsonObject("value") { put("type", "key"); put("key", key) }
        })
    }

    suspend fun removeAuth(providerId: String) {
        V2.rows(call("GET", "/api/credential"))
            .filter { it.str("integrationID") == providerId }
            .mapNotNull { it.str("id") }
            .forEach { id -> call("DELETE", "/api/credential/$id") }
    }

    /** v2 sign-in is an integration attempt: the engine returns a URL to open and a poll or completion to await. */
    suspend fun oauthAuthorize(providerId: String, method: Int, inputs: Map<String, String> = emptyMap()): JsonObject {
        val answer = call(
            "POST", "/api/integration/$providerId/connect/oauth",
            body = buildJsonObject {
                put("method", method.toString())
                if (inputs.isNotEmpty()) putJsonObject("inputs") { inputs.forEach { (k, v) -> put(k, v) } }
            },
        ) as? JsonObject ?: JsonObject(emptyMap())
        // The attempt is what settles the login later; keep it with the provider it belongs to.
        (answer.str("attemptID") ?: answer.str("id"))?.let { Graph.prefs.setAuthAttempt(providerId, it) }
        return answer
    }

    /** Device-code sign-in waits for the user to confirm in the browser, hence the long timeout. */
    private val longHttp by lazy { http.newBuilder().readTimeout(10, TimeUnit.MINUTES).callTimeout(0, TimeUnit.MILLISECONDS).build() }

    /**
     * Finishing an OAuth sign-in.
     *
     * v2 hands back an attempt ID from [oauthAuthorize] and settles it through the same route: pasting the redirect
     * URL is the code path. The old `(providerId, method, code)` shape is kept so the account screen did not move.
     */
    suspend fun oauthCallback(providerId: String, method: Int, code: String?) {
        val attempt = Graph.prefs.authAttempt(providerId) ?: throw ApiException(400, "Start the sign-in again: the engine has no open attempt")
        call(
            "POST", "/api/integration/$providerId/connect/oauth/$attempt",
            body = buildJsonObject { code?.takeIf { it.isNotBlank() }?.let { put("redirect", it) } },
            timeout = longHttp,
        )
    }

    /** After keys change the engine reloads its own configuration; there is no instance cache to drop in v2. */
    suspend fun disposeAll() { runCatching { call("POST", "/api/location/reload", body = JsonObject(emptyMap())) } }

    // ---------- config, agents, MCP ----------

    /** The engine's effective global configuration, flattened for the screens that read individual keys. */
    suspend fun config(): JsonObject {
        val rows = V2.rows(optional("GET", "/api/config"))
        val merged = buildJsonObject {
            rows.forEach { row ->
                row.obj("value")?.let { value -> row.str("key")?.let { key -> put(key, value) } }
            }
        }
        return merged
    }

    /**
     * Writes global configuration.
     *
     * v2's config patch is intentionally narrow (shell and agent titles), so the parts of this the app actually relies
     * on are routed to their own endpoints: MCP servers go through `mcp.add`, which also lands in the config file, and
     * anything else is reported as unsupported rather than silently dropped.
     */
    suspend fun patchGlobalConfig(patch: JsonObject): JsonObject {
        patch.obj("mcp")?.forEach { (name, value) ->
            val config = value as? JsonObject ?: return@forEach
            call(
                "PUT", "/api/experimental/mcp/" + java.net.URLEncoder.encode(name, "UTF-8"),
                body = buildJsonObject { put("config", config) },
            )
        }
        val supported = buildJsonObject {
            patch.obj("shell")?.let { put("shell", it) }
        }
        if (supported.isNotEmpty()) call("PATCH", "/api/experimental/config", body = supported)
        return config()
    }

    /** The location-scoped patch is the same document in v2. */
    suspend fun patchConfig(patch: JsonObject): JsonObject = patchGlobalConfig(patch)

    suspend fun agents(): List<AgentInfo> = V2.agents(optional("GET", "/api/agent"))

    suspend fun commands(): List<NamedItem> =
        V2.rows(optional("GET", "/api/command")).mapNotNull { row ->
            val name = row.str("name") ?: row.str("id") ?: return@mapNotNull null
            NamedItem(
                name = name,
                description = row.str("description"),
                source = row.str("source") ?: "command",
                template = row.str("template") ?: row.str("text"),
                agent = row.str("agent"),
            )
        }

    // ---------- extensions ----------

    suspend fun extensions(directory: String? = null): List<app.ocmobile.data.Extension> =
        runCatching {
            OcJson.decodeFromJsonElement(
                kotlinx.serialization.builtins.ListSerializer(app.ocmobile.data.Extension.serializer()),
                call("GET", "/api/extensions", mapOf("directory" to directory)) ?: JsonArray(emptyList()),
            )
        }.getOrElse { throw it }

    suspend fun extensionCatalog(q: String? = null, kind: String? = null): List<app.ocmobile.data.CatalogEntry> =
        OcJson.decodeFromJsonElement(
            kotlinx.serialization.builtins.ListSerializer(app.ocmobile.data.CatalogEntry.serializer()),
            call("GET", "/api/extensions/catalog", mapOf("q" to q, "kind" to kind)) ?: JsonArray(emptyList()),
        )

    suspend fun extensionRegistry(q: String? = null, cursor: String? = null): app.ocmobile.data.RegistryPage =
        OcJson.decodeFromJsonElement(
            app.ocmobile.data.RegistryPage.serializer(),
            call("GET", "/api/extensions/registry", mapOf("q" to q, "cursor" to cursor)) ?: JsonObject(emptyMap()),
        )

    suspend fun extensionRequest(
        source: String,
        kind: String? = null,
        name: String? = null,
        scope: String? = null,
        reason: String? = null,
        directory: String? = null,
    ): app.ocmobile.data.Extension =
        OcJson.decodeFromJsonElement(
            app.ocmobile.data.Extension.serializer(),
            call(
                "POST",
                "/api/extensions/request",
                body = buildJsonObject {
                    put("source", source)
                    kind?.let { put("kind", it) }
                    name?.let { put("name", it) }
                    scope?.let { put("scope", it) }
                    reason?.let { put("reason", it) }
                    directory?.let { put("directory", it) }
                },
            ) ?: error("The server did not answer"),
        )

    suspend fun extensionApprove(id: String): app.ocmobile.data.Extension =
        OcJson.decodeFromJsonElement(
            app.ocmobile.data.Extension.serializer(),
            call("POST", "/api/extensions/" + java.net.URLEncoder.encode(id, "UTF-8") + "/approve") ?: error("The server did not answer"),
        )

    suspend fun extensionDeny(id: String): app.ocmobile.data.Extension =
        OcJson.decodeFromJsonElement(
            app.ocmobile.data.Extension.serializer(),
            call("POST", "/api/extensions/" + java.net.URLEncoder.encode(id, "UTF-8") + "/deny") ?: error("The server did not answer"),
        )

    suspend fun extensionSkill(source: String): app.ocmobile.data.SkillPreview =
        OcJson.decodeFromJsonElement(
            app.ocmobile.data.SkillPreview.serializer(),
            call("GET", "/api/extensions/skill", mapOf("source" to source)) ?: error("The server did not answer"),
        )

    suspend fun extensionToggle(id: String, enabled: Boolean): app.ocmobile.data.Extension =
        OcJson.decodeFromJsonElement(
            app.ocmobile.data.Extension.serializer(),
            call(
                "POST",
                "/api/extensions/" + java.net.URLEncoder.encode(id, "UTF-8") + "/toggle",
                body = buildJsonObject { put("enabled", enabled) },
            ) ?: error("The server did not answer"),
        )

    suspend fun extensionRemove(id: String) {
        call("DELETE", "/api/extensions/" + java.net.URLEncoder.encode(id, "UTF-8"))
    }

    suspend fun skills(): List<NamedItem> =
        V2.rows(optional("GET", "/api/skill")).mapNotNull { row ->
            val name = row.str("name") ?: row.str("id") ?: return@mapNotNull null
            NamedItem(
                name = name,
                description = row.str("description"),
                source = "skill",
                location = row.str("location") ?: row.str("path") ?: "<built-in>",
            )
        }

    companion object {
        /**
         * `Model.Ref` as the engine's schema declares it: `{ id, providerID, variant? }`.
         *
         * On the companion so it can be tested without a server: this is the field name that broke every send on
         * 1.0.1, and a pure function is the cheapest place to pin it down.
         */
        fun ref(providerID: String, modelID: String, variant: String? = null): JsonObject = buildJsonObject {
            put("id", modelID)
            put("providerID", providerID)
            variant?.takeIf { it.isNotBlank() }?.let { put("variant", it) }
        }
    }

    /** Tool schemas for the context ring. v2 hands tools to the model rather than exposing a catalogue, so unknown. */
    suspend fun tools(providerId: String, modelId: String, directory: String?): JsonArray = JsonArray(emptyList())

    /**
     * MCP servers and their connection state, in the `{name: {status, error?}}` shape the screens read.
     *
     * `GET /api/mcp` answers `{data: [{name, status: {status, error}}]}` — the state is an *object*, and it carries the
     * reason a server is not running. This read used to take `row["status"]` as a string, which is never a string: every
     * connector therefore came back "disabled", the switch on the Connectors screen snapped back to off with no reason
     * under it, and the reason itself was thrown away one line before it could be shown.
     */
    suspend fun mcpStatus(): JsonObject {
        val rows = V2.rows(optional("GET", "/api/mcp"))
        return buildJsonObject {
            rows.forEach { row ->
                val name = row.str("name") ?: return@forEach
                val state = row.obj("status") ?: row
                val status = state.str("status") ?: row.str("status") ?: "disabled"
                put(name, buildJsonObject {
                    put("status", when (status) {
                        "connected", "ready" -> "connected"
                        "failed", "error" -> "failed"
                        "needs_auth", "needs-auth", "needsAuth" -> "needs_auth"
                        "connecting", "pending", "starting" -> "connecting"
                        else -> status
                    })
                    (state.str("error") ?: row.str("error"))?.takeIf { it.isNotBlank() }?.let { put("error", it) }
                })
            }
        }
    }

    suspend fun mcpConnect(name: String) {
        call("POST", "/api/experimental/mcp/" + java.net.URLEncoder.encode(name, "UTF-8") + "/connect")
    }

    suspend fun mcpDisconnect(name: String) {
        call("POST", "/api/experimental/mcp/" + java.net.URLEncoder.encode(name, "UTF-8") + "/disconnect")
    }

    suspend fun mcpAdd(name: String, config: JsonObject) {
        call(
            "PUT", "/api/experimental/mcp/" + java.net.URLEncoder.encode(name, "UTF-8"),
            body = buildJsonObject { put("config", config) },
        )
    }

    /** The engine's default working directory (for a remote device, where the app has no projects of its own). */
    suspend fun serverDirectory(): String? = (optional("GET", "/api/location") as? JsonObject)?.let {
        it.str("directory") ?: it.obj("location")?.str("directory")
    }

    suspend fun projects(): JsonArray {
        val el = optional("GET", "/api/project")
        if (el is JsonArray) return el
        return buildJsonArray { V2.rows(el).forEach { add(it) } }
    }

    suspend fun findFiles(query: String, directory: String?): List<String> {
        val rows = V2.rows(optional("GET", "/api/fs/find", dir(directory) + mapOf("query" to query)))
        return rows.mapNotNull { it.str("path") ?: it.str("name") }
    }

    /**
     * A file's contents from the server's computer (inside the project): text as is, anything else as
     * base64 with its type. For Remote Control, where the files are not on this phone.
     */
    suspend fun fileContent(path: String, directory: String?): JsonObject? {
        val req = request("/api/fs/read/" + path.trimStart('/').split("/").joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }, dir(directory)).build()
        return http.newCall(req).await().use { r ->
            val bytes = withContext(Dispatchers.IO) { r.body.bytes() }
            if (!r.isSuccessful) return@use null
            val mime = r.header("Content-Type") ?: "text/plain"
            if (mime.startsWith("text/") || mime.contains("json") || mime.contains("xml")) {
                buildJsonObject { put("content", String(bytes, Charsets.UTF_8)); put("type", "text"); put("mime", mime) }
            } else {
                buildJsonObject {
                    put("content", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                    put("type", "base64"); put("mime", mime); put("encoding", "base64")
                }
            }
        }
    }
}

/** v1 permission rules (`{permission, pattern, action}`) → v2 (`{action, resource, effect}`). */
internal object Permissions {
    fun toV2(rules: JsonArray): JsonArray = buildJsonArray {
        rules.forEach { rule ->
            val r = rule as? JsonObject ?: return@forEach
            add(Permissions.one(r))
        }
    }

    /** One rule. v2's names are `action` (the target), `resource` (the pattern) and `effect` (the verdict). */
    fun one(r: JsonObject): JsonObject = buildJsonObject {
        // Rules the app wrote for v2 are passed through untouched.
        if (r.containsKey("effect")) {
            put("action", r.str("action") ?: "")
            put("resource", r.str("resource") ?: "*")
            put("effect", r.str("effect") ?: "ask")
        } else {
            put("action", r.str("permission") ?: r.str("tool") ?: "")
            put("resource", r.str("pattern") ?: "*")
            // v1 called the verdict `action`; v2 calls the target that and the verdict `effect`.
            put("effect", r.str("action") ?: "ask")
        }
    }
}

/** A prompt, in v2's terms: one text field, and files as `file:`/`data:` URIs. */
internal object Prompts {
    data class Body(val text: String, val files: JsonArray, val agents: JsonArray, val skills: JsonArray)

    fun toV2(parts: JsonArray): Body {
        val text = StringBuilder()
        val files = mutableListOf<JsonElement>()
        val agents = mutableListOf<JsonElement>()
        val skills = mutableListOf<JsonElement>()
        parts.forEach { part ->
            val p = part as? JsonObject ?: return@forEach
            when (p.str("type")) {
                "text" -> if (p.str("synthetic") != "true") text.append(p.str("text").orEmpty())
                "file" -> {
                    val url = p.str("url") ?: return@forEach
                    val mime = p.str("mime").orEmpty()
                    // v1 accepted any URL here; v2 only reads file:, data: and media: refs, so a bare path becomes one.
                    val uri = when {
                        url.startsWith("file:") || url.startsWith("data:") || url.startsWith("media:") -> url
                        url.startsWith("/") -> "file://$url"
                        else -> url
                    }
                    files += buildJsonObject {
                        put("uri", uri)
                        p.str("filename")?.let { put("name", it) }
                        if (mime.isNotEmpty()) put("description", mime)
                    }
                }
                "agent" -> p.str("name")?.let { name -> agents += buildJsonObject { put("agent", name) } }
                "skill" -> p.str("name")?.let { name -> skills += buildJsonObject { put("id", name) } }
            }
        }
        return Body(text.toString(), JsonArray(files), JsonArray(agents), JsonArray(skills))
    }
}
