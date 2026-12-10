package app.ocmobile.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * The v2 wire, read into the shapes the rest of this app speaks.
 *
 * WideCode's engine is OpenCode 2.x. Its JSON is not 1.x's JSON: a session message carries its own `type` and, for a
 * reply, a `content` array instead of `{info, parts}`; a session's directory lives in `location`; a turn reports itself
 * with `session.execution.*` instead of `session.status`. The screens, the cards, the diff viewer and the recovery
 * banner were written against the old shapes and there are tens of thousands of lines of them, so the translation
 * happens here, in one file with tests, rather than scattered through the UI.
 *
 * Two rules keep this honest:
 *  - Reading is total. Every field is optional and a shape this does not recognise becomes an empty part or a
 *    skipped message, never an exception: a new part type upstream must not stop a chat from opening.
 *  - Writing is explicit. Request bodies live next to the call that sends them in [OpenCodeApi], so a rename shows up
 *    as one failing assertion instead of a silent 400 on someone's phone.
 */
object V2 {
    // ---------- sessions ----------

    fun time(o: JsonObject, archived: Long? = null): TimeInfo {
        val t = o.obj("time") ?: JsonObject(emptyMap())
        return TimeInfo(
            created = t.long("created") ?: 0,
            updated = t.long("updated") ?: t.long("created") ?: 0,
            completed = t.long("idle") ?: t.long("completed"),
            archived = t.long("archived") ?: archived,
        )
    }

    fun modelRef(o: JsonObject?): ModelRef? {
        if (o == null) return null
        val provider = o.str("providerID") ?: return null
        return ModelRef(modelID = o.str("modelID") ?: o.str("id"), providerID = provider, variant = o.str("variant"))
    }

    fun tokens(o: JsonObject?): Tokens? {
        if (o == null) return null
        val cache = o.obj("cache")
        return Tokens(
            input = o.long("input") ?: 0,
            output = o.long("output") ?: 0,
            reasoning = o.long("reasoning") ?: 0,
            total = o.long("total"),
            cache = CacheTokens(read = cache?.long("read") ?: 0, write = cache?.long("write") ?: 0),
        )
    }

    /** `PublicSessionInfo` → the app's `Session`. */
    fun session(o: JsonObject): Session = Session(
        id = o.str("id") ?: "",
        title = o.str("title") ?: "",
        directory = o.obj("location")?.str("directory") ?: o.str("directory") ?: "",
        projectID = o.str("projectID"),
        parentID = o.str("parentID"),
        cost = o.dbl("cost"),
        tokens = tokens(o.obj("tokens")),
        time = time(o),
        agent = o.str("agent"),
        model = modelRef(o.obj("model")),
        summary = o.obj("metadata"),
    )

    /** A list response wraps its rows in `data`; an older server sent a bare array. Both are read. */
    fun rows(el: JsonElement?): List<JsonObject> = when (el) {
        is JsonArray -> el.mapNotNull { it as? JsonObject }
        is JsonObject -> (el["data"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        else -> emptyList()
    }

    /**
     * One object, however the engine wraps it.
     *
     * Every v2 route that returns a single thing wraps it as `{data: {...}}` — creating a session, forking one,
     * fetching one, the default model. [rows] only ever unwrapped a `data` *array*, so all of those read as empty and
     * the caller said "The engine did not return the new session": the first message anyone sent, on every device.
     */
    fun row(el: JsonElement?): JsonObject? = when (el) {
        is JsonObject -> (el["data"] as? JsonObject) ?: el.takeIf { it["_tag"] == null && it.isNotEmpty() }
        else -> null
    }

    fun sessions(el: JsonElement?): List<Session> = rows(el).map(::session).filter { it.id.isNotEmpty() }

    // ---------- messages ----------

    /**
     * One v2 session message → `{info, parts}`.
     *
     * `user` carries `text` and `files`; `assistant` carries `content`; `synthetic`, `system`, `skill`, `shell` and
     * `compaction` become text or tool parts so the timeline shows them where they happened; `idle`, `model-switched`,
     * `agent-switched` and `location-switched` are state changes rather than content and become a marker part only when
     * they matter to the reader (a model switch, which the chat shows as an inline badge).
     */
    fun message(o: JsonObject): MessageWithParts? {
        val id = o.str("id") ?: return null
        val type = o.str("type") ?: return null
        val created = o.obj("time")?.long("created") ?: 0
        val sessionId = o.str("sessionID") ?: ""
        val parts = ArrayList<Part>()

        fun part(json: JsonObject) = parts.add(Part(json))

        when (type) {
            "user" -> {
                val text = o.str("text").orEmpty()
                part(
                    buildJsonObject {
                        put("id", "$id:t"); put("messageID", id); put("type", "text"); put("text", text)
                    },
                )
                (o["files"] as? JsonArray).orEmpty().forEachIndexed { index, file ->
                    val f = file as? JsonObject ?: return@forEachIndexed
                    part(
                        buildJsonObject {
                            put("id", "$id:f$index"); put("messageID", id); put("type", "file")
                            put("url", f.str("uri") ?: f.str("url") ?: "")
                            put("mime", f.str("mime") ?: f.str("mediaType") ?: "application/octet-stream")
                            put("filename", f.str("name") ?: f.str("filename") ?: "file")
                        },
                    )
                }
            }

            "assistant" -> (o["content"] as? JsonArray).orEmpty().forEachIndexed { index, item ->
                val content = item as? JsonObject ?: return@forEachIndexed
                part(contentPart(id, index, content))
            }

            "synthetic", "system" -> part(
                buildJsonObject {
                    put("id", "$id:p"); put("messageID", id); put("type", "text")
                    put("text", o.str("text").orEmpty()); put("synthetic", true)
                },
            )

            "skill" -> part(
                buildJsonObject {
                    put("id", "$id:p"); put("messageID", id); put("type", "text")
                    put("text", o.str("text").orEmpty()); put("synthetic", true)
                },
            )

            "shell" -> part(
                buildJsonObject {
                    put("id", "$id:p"); put("messageID", id); put("type", "tool"); put("tool", "bash")
                    put("callID", o.str("shellID") ?: "$id:p")
                    put("state", shellState(o))
                },
            )

            "compaction" -> part(
                buildJsonObject {
                    put("id", "$id:p"); put("messageID", id); put("type", "text")
                    put("text", o.str("summary").orEmpty()); put("synthetic", true)
                },
            )

            "model-switched" -> {
                val model = o.obj("model")
                part(
                    buildJsonObject {
                        put("id", "$id:p"); put("messageID", id); put("type", "model-switched")
                        put("modelID", model?.str("modelID") ?: ""); put("providerID", model?.str("providerID") ?: "")
                    },
                )
            }

            "idle", "agent-switched", "location-switched" -> return null
            else -> return null
        }

        val info = MessageInfo(
            id = id,
            sessionID = sessionId,
            role = if (type == "user") "user" else "assistant",
            time = TimeInfo(created = created, completed = o.obj("time")?.long("completed") ?: 0),
            model = modelRef(o.obj("model")),
            modelID = o.obj("model")?.str("modelID"),
            providerID = o.obj("model")?.str("providerID"),
            agent = o.str("agent"),
            cost = o.dbl("cost"),
            tokens = tokens(o.obj("tokens")),
            finish = o.str("finish"),
            error = o.obj("error"),
        )
        return MessageWithParts(info, parts)
    }

    /** One entry of an assistant message's `content` array. */
    private fun contentPart(messageID: String, index: Int, c: JsonObject): JsonObject {
        val partId = c.str("id") ?: "$messageID:c$index"
        return when (c.str("type")) {
            "text" -> buildJsonObject {
                put("id", partId); put("messageID", messageID); put("type", "text"); put("text", c.str("text").orEmpty())
            }
            "reasoning" -> buildJsonObject {
                put("id", partId); put("messageID", messageID); put("type", "reasoning"); put("text", c.str("text").orEmpty())
                c.obj("time")?.long("completed")?.let { put("time", buildJsonObject { put("end", it) }) }
            }
            "tool" -> buildJsonObject {
                put("id", partId); put("messageID", messageID); put("type", "tool")
                put("tool", c.str("name") ?: "tool"); put("callID", c.str("id") ?: partId)
                put("state", toolState(c.obj("state")))
            }
            else -> buildJsonObject {
                put("id", partId); put("messageID", messageID); put("type", "text"); put("text", "")
            }
        }
    }

    /**
     * v2 tool state → the shape the cards read.
     *
     * The differences that matter: v2 splits a finished call into `content` (an array of text or file blocks) while
     * the cards read one `output` string, and v2 keeps a running call's partial input as `input` (a string) rather
     * than an object, so a card cannot read `.input.filePath` until the call is running.
     */
    fun toolState(state: JsonObject?): JsonObject {
        if (state == null) return buildJsonObject { put("status", "pending") }
        val status = when (state.str("status")) {
            "streaming" -> "pending"
            "running", "pending", "completed", "error" -> state.str("status")!!
            else -> "pending"
        }
        return buildJsonObject {
            put("status", status)
            when (val input = state["input"]) {
                is JsonObject -> put("input", input)
                // a streaming input is raw JSON text that does not parse yet: keep it aside rather than dropping it
                is JsonPrimitive -> {
                    put("input", JsonObject(emptyMap()))
                    input.contentOrNull?.takeIf { it.isNotBlank() }?.let { put("partial", it) }
                }
                else -> Unit
            }
            state.obj("metadata")?.let { put("metadata", it) }
            val error = state.obj("error")
            if (error != null) put("error", error.str("message") ?: error.str("type") ?: "The tool failed")
            val content = state["content"] as? JsonArray
            if (content != null) {
                val text = content.mapNotNull { item ->
                    (item as? JsonObject)?.takeIf { it.str("type") == "text" }?.str("text")
                }.joinToString("")
                if (text.isNotBlank()) put("output", text)
                val files = content.filterIsInstance<JsonObject>().filter { it.str("type") == "file" }
                if (files.isNotEmpty()) {
                    put(
                        "attachments",
                        buildJsonArray {
                            files.forEach { f ->
                                add(
                                    buildJsonObject {
                                        put("url", f.str("url") ?: f.str("uri") ?: "")
                                        put("mime", f.str("mime") ?: f.str("mediaType") ?: "")
                                        put("filename", f.str("name") ?: f.str("filename") ?: "file")
                                    },
                                )
                            }
                        },
                    )
                }
            }
            state.str("title")?.let { put("title", it) }
        }
    }

    private fun shellState(o: JsonObject): JsonObject = buildJsonObject {
        val status = when (o.str("status")) {
            "running" -> "running"
            "exited" -> "completed"
            else -> "error"
        }
        put("status", status)
        put("input", buildJsonObject { put("command", o.str("command").orEmpty()) })
        val output = when (val out = o["output"]) {
            is JsonPrimitive -> out.contentOrNull
            is JsonObject -> out.str("text")
            else -> null
        }
        put("output", output.orEmpty())
        o.long("exit")?.let { if (status == "completed" && it != 0L) put("status", "error") }
    }

    /** `GET /api/session/:id/message` → the messages a chat shows, in order. */
    fun messages(el: JsonElement?): List<MessageWithParts> = rows(el).mapNotNull(::message)

    /** One message response, `{data: ...}`. */
    fun messageResponse(el: JsonElement?): MessageWithParts? = message(rows(el).firstOrNull() ?: return null)

    // ---------- models, agents, providers ----------

    fun model(o: JsonObject): ModelInfo = ModelInfo(
        id = o.str("modelID") ?: o.str("id") ?: "",
        name = o.str("name") ?: o.str("modelID") ?: "",
        providerID = o.str("providerID") ?: "",
        family = o.str("family"),
        status = o.str("status"),
        capabilities = o.obj("capabilities")?.let { c ->
            Caps(
                reasoning = c.bool("reasoning") ?: false,
                attachment = c.bool("attachment") ?: c.bool("attachments") ?: false,
                toolcall = c.bool("toolcall") ?: c.bool("tool_call") ?: true,
                input = c.obj("input")?.let { i ->
                    Modalities(
                        text = i.bool("text") ?: true, image = i.bool("image") ?: false, pdf = i.bool("pdf") ?: false,
                        audio = i.bool("audio") ?: false, video = i.bool("video") ?: false,
                    )
                },
            )
        },
        limit = o.obj("limit")?.let { Limit(context = it.long("context") ?: 0, output = it.long("output") ?: 0) },
        cost = (o["cost"] as? JsonArray)?.firstOrNull() as? JsonObject,
        variants = (o["variants"] as? JsonArray)?.mapNotNull { v ->
            val vo = v as? JsonObject ?: return@mapNotNull null
            (vo.str("id") ?: vo.str("name"))?.let { it to vo }
        }?.toMap(),
        release_date = o.obj("time")?.long("released")?.let { java.time.Instant.ofEpochMilli(it).toString() },
    )

    fun models(el: JsonElement?): List<ModelInfo> = rows(el).map(::model).filter { it.id.isNotEmpty() && it.providerID.isNotEmpty() }

    fun agent(o: JsonObject): AgentInfo = AgentInfo(
        name = o.str("name") ?: o.str("id") ?: "",
        description = o.str("description"),
        mode = o.str("mode") ?: "primary",
        hidden = o.bool("hidden") ?: false,
    )

    fun agents(el: JsonElement?): List<AgentInfo> = rows(el).map(::agent).filter { it.name.isNotEmpty() }

    /** The model list grouped the way the pickers want it, with the server's default filled in. */
    fun providers(models: List<ModelInfo>, default: ModelRef?): ProvidersResponse {
        val byProvider = models.groupBy { it.providerID }.map { (id, list) ->
            ProviderInfo(id = id, name = id, models = list.associateBy { it.id })
        }
        return ProvidersResponse(
            providers = byProvider,
            default = buildMap {
                default?.providerID?.let { p -> default.model.takeIf { it.isNotEmpty() }?.let { put(p, it) } }
            },
        )
    }

    // ---------- permissions ----------

    /** v2 names the tool call `action` and its targets `resources`; the app calls them `permission` and `patterns`. */
    fun permission(o: JsonObject): PermissionReq? {
        val id = o.str("id") ?: return null
        val source = o.obj("source")
        return PermissionReq(
            id = id,
            sessionID = o.str("sessionID") ?: "",
            permission = o.str("action") ?: o.str("permission") ?: "",
            patterns = (o["resources"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?: (o["patterns"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?: emptyList(),
            metadata = o.obj("metadata") ?: JsonObject(emptyMap()),
            callID = source?.str("id"),
        )
    }

    fun permissions(el: JsonElement?): List<PermissionReq> = rows(el).mapNotNull(::permission)

    fun question(o: JsonObject): QuestionReq? {
        val id = o.str("id") ?: return null
        val fields = o.arr("fields") ?: o.arr("questions") ?: return null
        return QuestionReq(
            id = id,
            sessionID = o.str("sessionID") ?: "",
            questions = fields.mapNotNull { f ->
                val fo = f as? JsonObject ?: return@mapNotNull null
                QuestionItem(
                    question = fo.str("question") ?: fo.str("label") ?: "",
                    header = fo.str("header") ?: fo.str("title") ?: "",
                    options = (fo["options"] as? JsonArray).orEmpty().mapNotNull { opt ->
                        val oo = opt as? JsonObject ?: return@mapNotNull null
                        QuestionOption(oo.str("label") ?: "", oo.str("description") ?: "")
                    },
                    multiple = fo.bool("multiple") ?: false,
                    custom = fo.bool("custom") ?: true,
                )
            },
        )
    }

    fun questions(el: JsonElement?): List<QuestionReq> = rows(el).mapNotNull(::question)
}
