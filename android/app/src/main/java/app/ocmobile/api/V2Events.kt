package app.ocmobile.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * v2 events, turned into the events the rest of this app already understands.
 *
 * The engine streams a turn as fragments — `session.text.started`, then a delta per token, then `session.text.ended`
 * with the whole value — where 1.x sent whole parts. The chat's cards, its token-by-token text and its reasoning blocks
 * were built on whole parts, so this replays the fragments as `message.part.updated` (create) plus
 * `message.part.delta` (append) plus a final `message.part.updated` (replace with the authoritative text). The chat
 * already coalesces those to one frame, which is why streaming stays smooth rather than flickering.
 *
 * Two habits keep the timeline honest:
 *  - A turn's end always emits [RELOAD], so the view is reconciled against the durable log. A discarded attempt, a
 *    superseded step or a model handoff therefore leaves no ghost text behind: whatever the log does not contain
 *    disappears, and nothing is duplicated.
 *  - State changes that only matter when they happen (a model handoff during recovery) become a marker part in the
 *    message they happened in, so the reader sees "why did the answer change voice" exactly there.
 */
class V2Events {
    data class Out(val type: String, val props: JsonObject)

    /** The assistant message currently streaming, so a marker or a discard can attach to the right place. */
    private var streaming: String? = null
    private var markers = 0

    fun reset() {
        streaming = null
        markers = 0
    }

    fun translate(event: JsonObject): List<Out> {
        val type = event.str("type") ?: return emptyList()
        val data = event.obj("data") ?: JsonObject(emptyMap())
        val sessionID = data.str("sessionID") ?: ""
        val out = ArrayList<Out>(2)

        fun emit(name: String, props: JsonObject) = out.add(Out(name, props))

        fun part(partJson: JsonObject) = emit("message.part.updated", buildJsonObject { put("part", partJson) })

        fun messageUpdated(messageID: String, extra: JsonObject = JsonObject(emptyMap())) {
            if (messageID.isBlank()) return
            emit(
                "message.updated",
                buildJsonObject {
                    put("info", buildJsonObject {
                        put("id", messageID)
                        put("sessionID", sessionID)
                        put("role", "assistant")
                        put("time", buildJsonObject { put("created", event.long("created") ?: System.currentTimeMillis()) })
                        extra.forEach { (k, v) -> put(k, v) }
                    })
                },
            )
        }

        fun textPart(messageID: String, kind: String, ordinal: Long, text: String) = part(
            buildJsonObject {
                put("id", "$messageID:$kind$ordinal")
                put("messageID", messageID)
                put("type", kind)
                put("text", text)
            },
        )

        fun delta(messageID: String, kind: String, ordinal: Long, fragment: String) = emit(
            "message.part.delta",
            buildJsonObject {
                put("messageID", messageID)
                put("partID", "$messageID:$kind$ordinal")
                put("field", "text")
                put("delta", fragment)
            },
        )

        when (type) {
            "session.created" -> emit(
                "session.created",
                buildJsonObject { put("info", sessionInfo(event, data)) },
            )

            "session.renamed" -> emit(
                "session.updated",
                buildJsonObject { put("info", sessionInfo(event, data)) },
            )

            "session.archived", "session.unarchived" -> emit(
                "session.updated",
                buildJsonObject {
                    put("info", sessionInfo(event, data).let { info ->
                        buildJsonObject {
                            info.forEach { (k, v) -> put(k, v) }
                            put("time", buildJsonObject {
                                put("created", event.long("created") ?: System.currentTimeMillis())
                                put("archived", event.long("created") ?: System.currentTimeMillis())
                            })
                        }
                    })
                },
            )

            "session.deleted" -> emit(
                "session.deleted",
                buildJsonObject { put("info", buildJsonObject { put("id", sessionID) }) },
            )

            "session.execution.started" -> emit(
                "session.status",
                buildJsonObject {
                    put("sessionID", sessionID)
                    put("status", buildJsonObject { put("type", "busy") })
                },
            )

            "session.execution.succeeded", "session.execution.failed", "session.execution.interrupted" -> {
                emit("session.idle", buildJsonObject { put("sessionID", sessionID) })
                if (type == "session.execution.failed") {
                    emit(
                        "session.error",
                        buildJsonObject {
                            put("sessionID", sessionID)
                            put("error", errorOf(data.obj("error")))
                        },
                    )
                }
                // Reconcile with the durable log: a superseded attempt's partial text is not in it, so it goes away.
                emit(RELOAD, buildJsonObject { put("sessionID", sessionID) })
                streaming = null
            }

            "session.step.failed" -> emit(
                "session.error",
                buildJsonObject {
                    put("sessionID", sessionID)
                    put("error", errorOf(data.obj("error")))
                },
            )

            "session.step.started" -> {
                val id = data.str("assistantMessageID") ?: return out
                streaming = id
                messageUpdated(id)
            }

            "session.text.started" -> {
                val id = data.str("assistantMessageID") ?: return out
                streaming = id
                messageUpdated(id)
                textPart(id, "text", data.long("ordinal") ?: 0, "")
            }

            "session.text.delta" -> {
                val id = data.str("assistantMessageID") ?: return out
                streaming = id
                delta(id, "text", data.long("ordinal") ?: 0, data.str("delta").orEmpty())
            }

            "session.text.ended" -> {
                val id = data.str("assistantMessageID") ?: return out
                streaming = id
                textPart(id, "text", data.long("ordinal") ?: 0, data.str("text").orEmpty())
            }

            "session.reasoning.started" -> {
                val id = data.str("assistantMessageID") ?: return out
                streaming = id
                messageUpdated(id)
                textPart(id, "reasoning", data.long("ordinal") ?: 0, "")
            }

            "session.reasoning.delta" -> {
                val id = data.str("assistantMessageID") ?: return out
                delta(id, "reasoning", data.long("ordinal") ?: 0, data.str("delta").orEmpty())
            }

            "session.reasoning.ended" -> {
                val id = data.str("assistantMessageID") ?: return out
                textPart(id, "reasoning", data.long("ordinal") ?: 0, data.str("text").orEmpty())
            }

            "session.tool.input.started" -> {
                val id = data.str("assistantMessageID") ?: return out
                streaming = id
                messageUpdated(id)
                part(
                    buildJsonObject {
                        put("id", data.str("id") ?: "$id:tool")
                        put("messageID", id)
                        put("type", "tool")
                        put("tool", data.str("name") ?: "tool")
                        put("callID", data.str("id") ?: "")
                        put("state", buildJsonObject { put("status", "pending") })
                    },
                )
            }

            "session.tool.called", "session.tool.success", "session.tool.failed" -> {
                val id = data.str("assistantMessageID") ?: return out
                streaming = id
                val toolId = data.str("id") ?: return out
                val status = when (type) {
                    "session.tool.called" -> "running"
                    "session.tool.success" -> "completed"
                    else -> "error"
                }
                part(
                    buildJsonObject {
                        put("id", toolId)
                        put("messageID", id)
                        put("type", "tool")
                        put("tool", data.str("name") ?: data.str("tool") ?: "tool")
                        put("callID", toolId)
                        put("state", V2.toolState(data.obj("state") ?: stateFrom(data, status)))
                    },
                )
            }

            "session.retry.scheduled" -> emit(
                "session.status",
                buildJsonObject {
                    put("sessionID", sessionID)
                    put("status", buildJsonObject {
                        put("type", "retry")
                        put("message", data.obj("error")?.str("message") ?: data.str("message") ?: "Retrying")
                        put("next", (data.long("at") ?: 0).toString())
                    })
                },
            )

            "session.synthetic" -> emit(
                "session.synthetic",
                buildJsonObject {
                    put("sessionID", sessionID)
                    put("text", data.str("text").orEmpty())
                },
            )

            "permission.asked" -> {
                val req = V2.permission(data) ?: return out
                emit(
                    "permission.asked",
                    buildJsonObject {
                        put("id", req.id)
                        put("sessionID", req.sessionID)
                        put("permission", req.permission)
                        put("patterns", buildJsonArray { req.patterns.forEach { add(JsonPrimitive(it)) } })
                        put("metadata", req.metadata)
                    },
                )
            }

            "permission.replied" -> emit(
                "permission.replied",
                buildJsonObject {
                    put("sessionID", sessionID)
                    put("requestID", data.str("requestID") ?: return out)
                },
            )

            "form.created" -> {
                val form = data.obj("form") ?: return out
                val q = V2.question(form) ?: return out
                emit(
                    "question.asked",
                    buildJsonObject {
                        put("id", q.id)
                        put("sessionID", q.sessionID)
                        put("questions", buildJsonArray {
                            q.questions.forEach { item ->
                                add(buildJsonObject {
                                    put("question", item.question)
                                    put("header", item.header)
                                    put("multiple", item.multiple)
                                    put("custom", item.custom)
                                    put("options", buildJsonArray {
                                        item.options.forEach { option ->
                                            add(buildJsonObject {
                                                put("label", option.label)
                                                put("description", option.description)
                                            })
                                        }
                                    })
                                })
                            }
                        })
                    },
                )
            }

            "form.replied" -> emit(
                "question.replied",
                buildJsonObject { put("requestID", data.str("id") ?: return out) },
            )

            "form.cancelled" -> emit(
                "question.rejected",
                buildJsonObject { put("requestID", data.str("id") ?: return out) },
            )

            // A handoff during recovery: the answer changes model mid-conversation, so say where it changed and to what.
            "recovery.model_switched" -> {
                val id = streaming ?: return out
                val target = data.obj("target")
                markers += 1
                part(
                    buildJsonObject {
                        put("id", "$id:switch$markers")
                        put("messageID", id)
                        put("type", "model-switched")
                        put("modelID", target?.str("modelID") ?: target?.str("model") ?: "")
                        put("providerID", target?.str("providerID") ?: target?.str("provider") ?: "")
                        put("reason", data.str("message") ?: data.str("failureClass") ?: "")
                    },
                )
            }
        }
        return out
    }

    /** What the event saw of a session, in the shape the session list decodes: v2 keeps the directory in `location`. */
    private fun sessionInfo(event: JsonObject, data: JsonObject): JsonObject = buildJsonObject {
        data.forEach { (key, value) -> if (key != "location") put(key, value) }
        event.obj("location")?.str("directory")?.let { directory -> put("directory", directory) }
        data.obj("location")?.str("directory")?.let { directory -> put("directory", directory) }
        if (!containsKey("time")) put("time", buildJsonObject { put("created", event.long("created") ?: 0) })
    }

    private fun errorOf(error: JsonObject?): JsonObject {
        if (error == null) return buildJsonObject { put("name", "UnknownError") }
        val message = error.str("message") ?: error.str("type") ?: "The turn failed"
        return buildJsonObject {
            put("name", error.str("type") ?: "UnknownError")
            put("data", buildJsonObject { put("message", message) })
        }
    }

    private fun stateFrom(data: JsonObject, status: String): JsonObject = buildJsonObject {
        put("status", status)
        data.obj("input")?.let { put("input", it) }
        data.obj("metadata")?.let { put("metadata", it) }
        (data["content"] as? JsonArray)?.let { put("content", it) }
        data.obj("error")?.let { put("error", it) }
    }

    companion object {
        /** A hint to re-read the durable log for this session. */
        const val RELOAD = "session.reload"
    }
}
