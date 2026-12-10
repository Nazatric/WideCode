package app.ocmobile.data

import android.content.Context
import android.net.Uri
import app.ocmobile.Graph
import app.ocmobile.api.EventHub
import app.ocmobile.api.OcJson
import app.ocmobile.api.OpenCodeApi
import app.ocmobile.api.PermissionReq
import app.ocmobile.api.QuestionReq
import app.ocmobile.api.Session
import app.ocmobile.api.obj
import app.ocmobile.api.parsePermission
import app.ocmobile.api.parseQuestion
import app.ocmobile.api.str
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Session list, statuses, permission requests and open chats: everything that comes over SSE. */
class ChatHub(private val api: OpenCodeApi, private val events: EventHub, private val prefs: Prefs) {
    private val all = MutableStateFlow<Map<String, Session>>(emptyMap())
    val sessions = MutableStateFlow<List<Session>>(emptyList())
    val statuses = MutableStateFlow<Map<String, String>>(emptyMap())
    /** Text to put in the input when the chat opens (for example "/skill "). */
    val drafts = mutableMapOf<String, String>()
    fun draft(id: String, text: String) { drafts[id] = text }
    val permissions = MutableStateFlow<List<PermissionReq>>(emptyList())
    val questions = MutableStateFlow<List<QuestionReq>>(emptyList())
    val loaded = MutableStateFlow(false)
    /** Why sessions are retrying: free-tier limit, provider error and so on. */
    val retries = MutableStateFlow<Map<String, RetryInfo>>(emptyMap())

    /** A sent message the agent never started on: no work, no reply. What was typed comes back for "Send again". */
    class Stall(val text: String, val atts: List<Attachment>, val error: String?)
    val stalled = MutableStateFlow<Map<String, Stall>>(emptyMap())
    private val lastError = HashMap<String, String>()
    private val cutForSend = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** OpenCode's word for a turn that was cut off, not failed. */
    private fun isInterrupt(msg: String) = msg.contains("interrupted", ignoreCase = true) || msg.contains("aborted", ignoreCase = true)

    /** A server error as one line a person can read: no stack trace, and the cut-off case in plain words. */
    private fun readable(msg: String): String =
        if (msg.contains("All fibers interrupted")) "The server cut the reply off. Send the message again."
        else msg.removePrefix("Error: ").lineSequence().first().trim().take(240)
    val toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /**
     * A failure that belongs to one chat, keyed by session.
     *
     * A send error used to be a global toast, which the toast host re-emitted for as long as the server kept repeating
     * the event: on a real phone `Missing key at ["model"]["id"]` sat over the top of the screen for forty seconds and
     * followed the user through Settings, Providers and the drawer. A failure to send *this* message belongs above
     * *this* composer, and nowhere else.
     */
    val sendError = MutableStateFlow<Map<String, String>>(emptyMap())
    fun failSend(sessionId: String, message: String) { sendError.update { it + (sessionId to message) } }
    fun clearSendError(sessionId: String) { sendError.update { it - sessionId } }

    private val chats = HashMap<String, Chat>()

    /** Tasks cut off when the server stopped: the chat offers to continue or cancel. */
    val interrupted = MutableStateFlow(prefs.interruptedIds.split(',').filter { it.isNotBlank() }.toSet())

    private fun saveBusy() { prefs.busyIds = statuses.value.filterValues { it != "idle" }.keys.joinToString(",") }

    fun dismissInterrupted(id: String) {
        interrupted.update { it - id }
        prefs.interruptedIds = interrupted.value.joinToString(",")
    }

    suspend fun resumeInterrupted(ctx: android.content.Context, id: String) {
        dismissInterrupted(id)
        send(ctx, id, "The server was stopped in the middle of your last task. Check what is already done and continue from where you stopped.", emptyList())
    }

    /** Was busy before the stop and is idle now: if the last reply is unfinished or cut off, it was interrupted. */
    private suspend fun findInterrupted(nowBusy: Set<String>) {
        val was = prefs.busyIds.split(',').filter { it.isNotBlank() }.toSet()
        val found = was.filter { it !in nowBusy && it in all.value && !isIncognito(it) }.filter { id ->
            val last = runCatching { api.messages(id, session(id)?.directory, 4) }.getOrNull()?.lastOrNull { !it.info.isUser }?.info
            last == null || last.time.completed == null || last.error != null
        }
        if (found.isNotEmpty()) {
            interrupted.update { it + found }
            prefs.interruptedIds = interrupted.value.joinToString(",")
            // long tasks (#19): picked up again by themselves when the server is back, if you allowed it
            if (prefs.autoResume) found.forEach { id -> runCatching { resumeInterrupted(Graph.app, id) } }
        }
    }

    fun start() {
        // Incognito sessions don't survive a restart: leftovers are deleted on start. Only the ones from before:
        // read after the pause, the list took an anonymous chat started in those seconds too ("Session not found")
        val leftovers = incognitoSet()
        Graph.scope.launch {
            delay(4000)
            leftovers.forEach { id -> runCatching { dropIncognito(id) } }
        }
        // Device switch (Remote control): everything tied to the previous server is reset.
        Graph.scope.launch {
            Graph.devices.activeId.drop(1).collect {
                chats.clear(); all.value = emptyMap(); sessions.value = emptyList(); statuses.value = emptyMap()
                permissions.value = emptyList(); questions.value = emptyList(); retries.value = emptyMap(); loaded.value = false
            }
        }
        Graph.scope.launch { events.events.collect(::handle) }
        Graph.scope.launch {
            events.generation.collect { g ->
                if (g > 0) {
                    refreshSessions()
                    chats.values.forEach { c -> launch { c.load() } }
                }
            }
        }
    }

    fun session(id: String): Session? = all.value[id]

    /** All known sessions, including child ones (team helpers). */
    val allSessions: kotlinx.coroutines.flow.StateFlow<Map<String, Session>> get() = all

    /** Child sessions of [id]: helpers the main agent started with the task tool. */
    fun children(id: String): List<Session> = all.value.values.filter { it.parentID == id }.sortedBy { it.time.created }

    fun chat(id: String): Chat = chats.getOrPut(id) {
        Chat(id, api).also { it.directory = session(id)?.directory }
    }

    fun forget(id: String) { chats.remove(id) }

    suspend fun refreshSessions() {
        try {
            // OpenCode answers per project: without a folder it leaves out the sessions of git repositories
            // (each repo is a project of its own), so every project is also asked by its folder
            val repos = runCatching { api.projects() }.getOrNull().orEmpty()
                .mapNotNull { (it as? JsonObject)?.str("worktree") }.filter { it != "/" }.distinct().take(24)
            val list = (api.listSessions(limit = 500) + repos.flatMap { d -> runCatching { api.listSessions(directory = d, limit = 500) }.getOrDefault(emptyList()) })
                .distinctBy { it.id }
            all.value = list.associateBy { it.id }
            publish()
            loaded.value = true
            // fetch what's waiting for an answer in every project that has sessions
            val dirs = list.map { it.directory }.distinct().take(12)
            val perms = ArrayList<PermissionReq>()
            val qs = ArrayList<QuestionReq>()
            val st = HashMap<String, String>()
            for (d in dirs) {
                runCatching { perms += api.permissions(d) }
                runCatching { qs += api.questions(d) }
                runCatching { api.statuses(d).forEach { (k, v) -> v.str("type")?.takeIf { it != "idle" }?.let { t -> st[k] = t } } }
            }
            val (auto, manual) = perms.partition { autoAllows(it.permission) }
            permissions.value = manual
            auto.forEach { r -> Graph.scope.launch { runCatching { api.replyPermission(r.id, session(r.sessionID)?.directory, "once") } } }
            questions.value = qs
            findInterrupted(st.keys)
            statuses.value = st
            saveBusy()
        } catch (_: Exception) { }
    }

    fun incognitoSet(): Set<String> = prefs.incognitoIds.split(',').filter { it.isNotBlank() }.toSet()
    fun markIncognito(id: String) { prefs.incognitoIds = (incognitoSet() + id).joinToString(",") }
    fun isIncognito(id: String) = id in incognitoSet()

    /** How many chat screens show each session: a screen can be shown twice for a moment (a swipe back, a transition). */
    val viewers = HashMap<String, Int>()

    /** The last screen of an incognito chat closed: delete it, unless a screen shows it again by then. */
    fun leaveIncognito(id: String) {
        Graph.scope.launch {
            delay(1500)
            if ((viewers[id] ?: 0) == 0 && isIncognito(id)) dropIncognito(id)
        }
    }

    /** Deletes an incognito session and forgets it. */
    suspend fun dropIncognito(id: String) {
        val dir = session(id)?.directory
        runCatching { api.deleteSession(id, dir) }
        prefs.incognitoIds = (incognitoSet() - id).joinToString(",")
        chats.remove(id)
        all.update { it - id }
        publish()
    }

    /** Something that can be taken back for a few seconds: the bar at the bottom shows [text] and "Undo". */
    class Undo(val text: String, val undo: () -> Unit, val id: Long = System.nanoTime())
    val undo = MutableStateFlow<Undo?>(null)
    private val leaving = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * Deletes chats the way a phone app should: they disappear at once, and for four seconds "Undo" brings
     * them back. Only after that are they removed on the server, so nothing is lost by a slip of the finger.
     */
    fun deleteWithUndo(ids: List<String>) {
        if (ids.isEmpty()) return
        val dirs = ids.associateWith { session(it)?.directory }
        leaving += ids; publish()
        var undone = false
        val u = Undo(if (ids.size == 1) "Chat deleted" else "${ids.size} chats deleted", { undone = true; leaving -= ids.toSet(); publish() })
        undo.value = u
        Graph.scope.launch {
            delay(4200)
            if (undo.value === u) undo.value = null
            if (undone) return@launch
            ids.forEach { id -> runCatching { api.deleteSession(id, dirs[id]) }; forget(id) }
            leaving -= ids.toSet()
            refreshSessions()
        }
    }

    private fun publish() {
        val hidden = incognitoSet() + leaving
        sessions.value = all.value.values
            .filter { it.parentID == null && it.time.archived == null && it.id !in hidden }
            .sortedByDescending { it.time.updated }
    }

    private fun upsert(s: Session) {
        all.update { it + (s.id to s) }
        chats[s.id]?.directory = s.directory
        publish()
    }

    private fun handle(e: EventHub.Event) {
        val p = e.props
        when (e.type) {
            "session.created", "session.updated" -> p.obj("info")?.let {
                runCatching { OcJson.decodeFromJsonElement(Session.serializer(), it) }.getOrNull()?.let(::upsert)
            }
            "session.deleted" -> p.obj("info")?.str("id")?.let { id -> all.update { it - id }; publish() }
            "session.status" -> {
                val id = p.str("sessionID") ?: return
                val t = p.obj("status")?.str("type") ?: return
                val was = statuses.value[id]
                statuses.update { if (t == "idle") it - id else it + (id to t) }
                saveBusy()
                if (t != "idle" && id in interrupted.value) dismissInterrupted(id)
                if (t == "idle" && was != null) finished(id)
                val st = p.obj("status")
                if (t == "retry" && st != null) {
                    val a = st.obj("action")
                    retries.update { it + (id to RetryInfo(st.str("message") ?: "Retrying…", a?.str("label"), a?.str("link"), a?.str("title"), st.str("next")?.toLongOrNull())) }
                    if (st.str("message")?.contains("Free usage", ignoreCase = true) == true) fallToFree(id, prefs.providerId, "Zen")
                    // a 429 from Copilot is retried by OpenCode rather than failed
                    if (st.str("message")?.contains(ToolCallFix.COPILOT_CAPPED) == true && prefs.providerId == FreeModels.COPILOT_ID)
                        fallToFree(id, FreeModels.COPILOT_ID, "Copilot")
                } else retries.update { it - id }
            }
            "session.idle" -> p.str("sessionID")?.let { id -> val was = statuses.value[id]; statuses.update { it - id }; saveBusy(); if (was != null) finished(id) }
            "permission.asked" -> {
                val r = parsePermission(p)
                // the mode already allows this: answer ourselves, don't bother the user (old sessions, agent rules)
                if (autoAllows(r.permission)) {
                    val dir = e.directory ?: session(r.sessionID)?.directory
                    Graph.scope.launch { runCatching { api.replyPermission(r.id, dir, "once") }.onFailure { permissions.update { l -> l.filterNot { it.id == r.id } + r } } }
                } else permissions.update { l -> l.filterNot { it.id == r.id } + r }
            }
            "permission.replied" -> p.str("requestID")?.let { rid -> permissions.update { l -> l.filterNot { it.id == rid } } }
            "question.asked" -> {
                val q = parseQuestion(p)
                questions.update { l -> l.filterNot { it.id == q.id } + q }
            }
            "question.replied", "question.rejected" -> p.str("requestID")?.let { rid -> questions.update { l -> l.filterNot { it.id == rid } } }
            "session.error" -> {
                if (p.obj("error")?.str("name") == "MessageAbortedError" || p.str("sessionID")?.let(::stoppedByHand) == true) return
                val msg = p.obj("error")?.obj("data")?.str("message") ?: p.obj("error")?.str("name")
                if (msg != null) p.str("sessionID")?.let { lastError[it] = msg; failSend(it, readable(msg)) }
                // the app itself cut the old turn to send a new message: the interruption is ours, not a failure
                // (if it took the new message with it, the "reply didn't start" card says so)
                if (p.str("sessionID")?.let { cutForSend[it]?.let { t -> System.currentTimeMillis() - t < 10_000 } } == true && msg?.let(::isInterrupt) != false) return
                // Copilot's month is used up: carry on with the model that needs no account
                val sid = p.str("sessionID")
                if (sid != null && msg?.contains(ToolCallFix.COPILOT_CAPPED) == true && prefs.providerId == FreeModels.COPILOT_ID)
                    fallToFree(sid, FreeModels.COPILOT_ID, "Copilot")
                if (foreground) {
                    Sounds.play(Sounds.S.Error)
                    // a double knock for a failed reply, unlike the single tick of a finished one
                    if (prefs.haptics) runCatching {
                        Graph.app.getSystemService(android.os.Vibrator::class.java)?.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_DOUBLE_CLICK))
                    }
                }
                app.ocmobile.ui.components.MascotSignals.outcome = app.ocmobile.ui.components.Outcome(ok = false, sessionId = p.str("sessionID"))
            }
            else -> {
                val sid = p.str("sessionID") ?: p.obj("info")?.str("sessionID") ?: p.obj("part")?.str("sessionID")
                if (sid != null) chats[sid]?.onEvent(e.type, p)
            }
        }
    }

    // ---------- sending ----------

    /** What the current mode allows without asking. */
    fun autoAllows(permission: String, mode: String = prefs.permissionMode) = when (mode) {
        "auto" -> true
        "edits" -> permission in setOf("edit", "write", "patch", "multiedit", "read", "list", "glob", "grep", "todowrite", "todoread")
        // the plan over the input changes nothing on the phone: never worth a question
        else -> permission == "todowrite" || permission == "todoread"
    }

    /** Permission rules for a session by the selected mode. "Auto" is an explicit "allow all": without it OpenCode asks about bash. */
    fun permissionRules(mode: String = prefs.permissionMode, sessionId: String? = null): JsonArray? {
        val base = when (mode) {
            "ask" -> listOf(rule("*", "ask"))
            "edits" -> listOf(rule("*", "allow"), rule("bash", "ask"), rule("webfetch", "ask"))
            else -> listOf(rule("*", "allow"))
        }
        // memory lives outside the project: the agent reaches it without asking (rules at the end win)
        // memory turned off for this chat: the agent can't open or change it here at all
        val access = if (prefs.memoryOn(sessionId)) "allow" else if (prefs.memoryEnabled) "deny" else null
        val mem = if (access != null) listOf("external_directory", "read", "edit").flatMap { perm ->
            listOf("$MEMORY_DIR/*", "$MEMORY_DIR/**").map { rule(perm, access, it) }
        } else emptyList()
        // a helper model is the user's call in every mode, except the ones they always allow
        val team = if (Team.on) listOf(rule("task", "ask")) + Team.always.mapNotNull { ref ->
            Team.helperFor(ref)?.let { rule("task", "allow", it) }
        } else emptyList()
        // the agent's plan (the Progress card) is never asked about, whatever the mode
        val plan = listOf(rule("todowrite", "allow"), rule("todoread", "allow"))
        val all = base + plan + mem + team
        return if (all.isEmpty()) null else buildJsonArray { all.forEach { add(it) } }
    }

    fun isChat(s: Session) = s.directory.trimEnd('/') == CHAT_DIR
    /** Regular chats go to the menu and "Recents"; project ones to the Code tab. A remote device has no such split. */
    fun chatsOnly(l: List<Session>) = if (Graph.devices.isRemote) l else l.filter { isChat(it) }
    /**
     * Sessions for "Remote devices": on a computer, all of them; on this phone, projects and the chats
     * that are really about code (the same <> icon in the drawer, see ChatKind). Team helpers
     * and anonymous chats are left out.
     */
    fun codeOnly(l: List<Session>) = if (Graph.devices.isRemote) l
        else l.filter { s -> s.parentID.isNullOrBlank() && !isIncognito(s.id) && (!isChat(s) || ChatKind.of(s) == ChatKind.Code) }

    private fun rule(permission: String, action: String, pattern: String = "*") = buildJsonObject {
        put("permission", permission); put("pattern", pattern); put("action", action)
    }

    /** Sessions whose rules are already set for the current mode (when the mode changes, we set them again). */
    private val ruled = HashMap<String, String>()

    /** Memory on or off for one chat; its rules are set again before the next message. */
    /** Session rules are sent again with the next message (after the team or its OKs changed). */
    fun forgetRules() = ruled.clear()

    fun setChatMemory(sessionId: String, on: Boolean) { prefs.setChatMemory(sessionId, on); ruled.remove(sessionId) }

    /** [internal]: a message the app sends itself during a Mega search (a hint from a card, "write the report"). */
    suspend fun send(ctx: Context, sessionId: String, text: String, atts: List<Attachment>, keepParts: List<JsonObject> = emptyList(), internal: Boolean = false) {
        // a new message makes an undo final (OpenCode drops the reverted messages then)
        Rewind.undone.remove(sessionId)
        val typed = text
        stalled.update { it - sessionId }
        lastError.remove(sessionId)
        clearSendError(sessionId)
        // a Mega search: the risk notice on the first one, its instructions and web rules on every message
        val mega = MegaSearch.prepare(sessionId, text, internal)
        Sounds.play(Sounds.S.Send)
        // the bubble first, in the same frame the input empties: the rules below may wait on the network
        val localId = if (keepParts.isEmpty()) chat(sessionId).addLocalUser(mega?.text ?: text, atts) else null
        val dir = session(sessionId)?.directory
        // a limit or an overloaded provider keeps OpenCode retrying the old model for hours, and a new message
        // would wait behind it: stop the retries so the message goes out now, with the model picked for it
        if (statuses.value[sessionId] == "retry") {
            cutForSend[sessionId] = System.currentTimeMillis()
            runCatching { api.abort(sessionId, dir) }
            retries.update { it - sessionId }
            // the new message must not go in before the old turn is really gone, or the abort takes it too
            kotlinx.coroutines.withTimeoutOrNull(8000) { statuses.first { it[sessionId] == null } }
        }
        val ruleKey = prefs.permissionMode + "/" + prefs.memoryOn(sessionId) + "/" + prefs.memoryEnabled + "/" + Team.mode + Team.always.sorted() + Team.pool + prefs.teamMembers.hashCode() +
            (if (mega != null) "/mega/" + MegaSearch.ruleKey(sessionId) else "")
        if (ruled[sessionId] != ruleKey) runCatching {
            val rules = (permissionRules(sessionId = sessionId) ?: JsonArray(emptyList())) + mega?.rules.orEmpty()
            api.setSessionPermission(sessionId, dir, JsonArray(rules))
            ruled[sessionId] = ruleKey
        }
        val text = expandSlash(mega?.text ?: text)
        // fresh memory goes into the instructions before the request (the agent may have changed it in the last reply)
        if (prefs.memoryEnabled && !Graph.devices.isRemote) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Memory.sync() }
        try {
            val attParts = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { atts.map { Attachments.toPart(ctx, it) } }
            val parts = buildJsonArray {
                if (text.isNotBlank() || (keepParts.isEmpty() && attParts.isEmpty())) add(buildJsonObject { put("type", "text"); put("text", text) })
                keepParts.forEach { add(it) }
                // the date and time, as a hidden part of the message (in the system text it would break the prompt cache every minute)
                add(Attachments.synthetic(nowLine()))
                // several files: number them in the order the user arranged, so "photo 2" means the second one
                if (attParts.size > 1) {
                    add(Attachments.synthetic("The user attached ${atts.size} files, numbered in the order they put them: " +
                        atts.mapIndexed { i, a -> "${i + 1} = ${a.name}" }.joinToString(", ") + ". When they say \"the first photo\", \"image 2\" and so on, they mean this numbering."))
                    attParts.forEachIndexed { i, p -> add(Attachments.synthetic("Attachment ${i + 1}: ${atts[i].name}")); add(p) }
                } else attParts.forEach { add(it) }
            }
            // agent team: helpers in the config and a note to the main agent on how to use them
            val team = run { Team.sync(); Team.instruction() }
            // in the WideCode look the agent is the WideCode cloud (Persona), unless turned off
            // anonymous chat: tell the agent not to remember anything from it
            val anon = if (isIncognito(sessionId)) "This is an anonymous chat. Do not save anything from it to memory, notes or files outside the task." else null
            val memory = if (prefs.memoryOn(sessionId) && !Graph.devices.isRemote) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Memory.systemBlock() } else null
            api.promptAsync(
                sessionId, dir, parts, mega?.provider ?: prefs.providerId, mega?.model ?: prefs.modelId, prefs.agent, if (mega?.model != null) "" else prefs.variant,
                listOfNotNull(Persona.instruction(), team, anon, memory, mega?.system, PLAN_INSTRUCTION, Plot.INSTRUCTION, app.ocmobile.ui.components.Charts.INSTRUCTION).joinToString("\n\n").ifBlank { null },
            )
            if (!internal) {
                val replies = chat(sessionId).messages.count { !it.info.isUser }
                Graph.scope.launch { watchStart(sessionId, dir, replies, typed, atts) }
            }
        } catch (e: Exception) {
            localId?.let { chat(sessionId).dropLocal(it) }
            throw e
        }
    }

    /**
     * The server takes the message at once and works on it after, so a reply that never starts (a lost event,
     * a model that fails before it answers) used to leave an empty black chat. Twice it asks the server itself,
     * and if there is still nothing, the chat says so and offers to send the message again.
     */
    private suspend fun watchStart(id: String, dir: String?, repliesBefore: Int, typed: String, atts: List<Attachment>) {
        fun started() = statuses.value.containsKey(id) || chat(id).messages.count { !it.info.isUser } > repliesBefore
        for (wait in listOf(8_000L, 17_000L)) {
            // an error before any reply ends the wait at once: the card instead of a blank chat and a toast
            kotlinx.coroutines.withTimeoutOrNull(wait) { while (!(lastError.containsKey(id) && !statuses.value.containsKey(id))) kotlinx.coroutines.delay(500) }
            if (stoppedByHand(id)) return
            if (lastError.containsKey(id) && chat(id).messages.count { !it.info.isUser } <= repliesBefore) break
            if (started()) return
            runCatching { api.statuses(dir)[id]?.str("type")?.takeIf { it != "idle" }?.let { t -> statuses.update { it + (id to t) } } }
            runCatching { chat(id).load() }
            if (started()) return
        }
        stalled.update { it + (id to Stall(typed, atts, lastError[id])) }
    }

    /**
     * "/name args": for a skill, ask the agent to load it (the skill tool); for a command, use its template.
     * An unknown "/…" is sent as is.
     */
    fun expandSlash(text: String): String {
        // skills in the middle of the text: ask the agent to load each one, the text stays as is
        if (!text.startsWith("/")) {
            val cmds = Graph.catalog.commands.value
            val skills = app.ocmobile.ui.components.SLASH_TOKEN.findAll(text).map { it.groupValues[2] }
                .filter { n -> cmds.any { it.name == n && it.source == "skill" } }.distinct().toList()
            return if (skills.isEmpty()) text else skills.joinToString("\n") { "Use the \"$it\" skill." } + "\n\n" + text
        }
        val name = text.drop(1).substringBefore(' ').substringBefore('\n')
        val args = text.drop(1 + name.length).trim()
        val c = Graph.catalog.commands.value.firstOrNull { it.name == name } ?: return text
        return if (c.source == "skill") "Use the \"$name\" skill." + (if (args.isNotBlank()) "\n\n$args" else "")
        else c.template?.replace("\$ARGUMENTS", args)?.takeIf { it.isNotBlank() } ?: text
    }

    /**
     * Editing a message (and "retry"): revert the session to that message, together with the agent's
     * file changes, and send the new text; the original's attachments are kept.
     */
    /** Undoes the agent's work from [m] on: those messages go and the files it changed come back as they were. */
    suspend fun undoFrom(sessionId: String, m: ChatMessage) {
        val dir = session(sessionId)?.directory
        runCatching { api.abort(sessionId, dir) }
        api.revert(sessionId, dir, m.id)
        chats[sessionId]?.truncateFrom(m.id)
        Rewind.undone[sessionId] = true
    }

    /** Brings back what undoFrom took away; possible until the next message is sent. */
    suspend fun restoreUndone(sessionId: String) {
        api.unrevert(sessionId, session(sessionId)?.directory)
        Rewind.undone.remove(sessionId)
        chats[sessionId]?.load()
    }

    suspend fun edit(ctx: Context, sessionId: String, m: ChatMessage, text: String, atts: List<Attachment>) {
        val dir = session(sessionId)?.directory
        runCatching { api.abort(sessionId, dir) }
        api.revert(sessionId, dir, m.id)
        chats[sessionId]?.truncateFrom(m.id)
        val keep = m.parts.filter { it.type == "file" }.map { p ->
            buildJsonObject {
                put("type", "file")
                p.raw.str("mime")?.let { put("mime", it) }
                p.raw.str("filename")?.let { put("filename", it) }
                p.raw.str("url")?.let { put("url", it) }
            }
        } + m.parts.filter { it.type == "text" && Attachments.parseAttached(it.text) != null }.map { p ->
            buildJsonObject { put("type", "text"); put("text", p.text); put("synthetic", true) }
        }
        send(ctx, sessionId, text, atts, keep)
    }

    /** A chat finished while the app was open on another screen: Root shows a banner for it. */
    val replied = MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** The app is on screen: set by MainActivity. */
    @Volatile var foreground = false
    /** The chat open on the screen right now, if any. */
    @Volatile var viewing: String? = null
    /** Chats whose task finished while you weren't looking at them: a bright dot until you open them. */
    val doneUnseen = MutableStateFlow<Set<String>>(emptySet())
    fun seen(id: String) { if (id in doneUnseen.value) doneUnseen.update { it - id } }
    /** Open a chat from a notification tap. */
    val openRequest = MutableStateFlow<String?>(null)

    /** The agent finished: a light vibration in the app, a notification with the start of the reply in the background. */
    /** Chats the user stopped by hand, and when: the stop is neither a failure nor a finished task. */
    private val stoppedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun stoppedByHand(id: String) = stoppedAt[id]?.let { System.currentTimeMillis() - it < 8000 } == true

    /** The stop button: quietly, with no error sound, no double knock, no sad or happy cloud. */
    suspend fun stop(id: String) {
        stoppedAt[id] = System.currentTimeMillis()
        api.abort(id, session(id)?.directory)
    }

    private fun finished(id: String) {
        if (stoppedByHand(id)) { stoppedAt.remove(id); return }
        // a failed reply also ends with "idle": don't let it turn the sad reaction into a happy one
        val was = app.ocmobile.ui.components.MascotSignals.outcome
        if (!(was != null && !was.ok && was.sessionId == id && System.currentTimeMillis() - was.at < 3000))
            app.ocmobile.ui.components.MascotSignals.outcome = app.ocmobile.ui.components.Outcome(ok = true, sessionId = id)
        if (isIncognito(id)) return
        if (!(foreground && viewing == id)) doneUnseen.update { it + id }
        // a Mega search pauses between steps (a hint, the report): only its end is worth a notification
        if (MegaSearch.isMega(id) && (MegaSearch.quiet(id) || !prefs.megaNotify)) return
        Limits.checkSpending()
        val ctx = Graph.app
        if (foreground) {
            // on another screen of the app: a banner from the top, a tap opens the chat
            if (viewing != id) replied.tryEmit(id)
            Sounds.play(Sounds.S.Done)
            if (prefs.haptics) runCatching {
                val v = ctx.getSystemService(android.os.Vibrator::class.java)
                v?.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_TICK))
            }
            return
        }
        Graph.scope.launch {
            delay(400)
            val msg = chats[id]?.messages?.lastOrNull { !it.info.isUser }
            val text = msg?.parts?.filter { it.type == "text" }?.joinToString(" ") { it.text }?.replace(Regex("[`*#>_]"), "")?.trim()
                ?.takeIf { it.isNotBlank() } ?: msg?.info?.errorMessage ?: I18n.t("The task is done")
            val title = session(id)?.displayTitle?.ifBlank { null } ?: "OpenCode"
            runCatching {
                val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
                // high importance: the reply drops down from the top of the screen, not only into the shade
                if (nm.getNotificationChannel("replies-top") == null) nm.createNotificationChannel(android.app.NotificationChannel("replies-top", I18n.t("Replies"), android.app.NotificationManager.IMPORTANCE_HIGH))
                runCatching { nm.deleteNotificationChannel("replies") }
                val open = android.app.PendingIntent.getActivity(
                    ctx, id.hashCode(), android.content.Intent(ctx, app.ocmobile.MainActivity::class.java).putExtra("session", id).addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                )
                nm.notify(id.hashCode(), android.app.Notification.Builder(ctx, "replies-top")
                    .setSmallIcon(app.ocmobile.R.drawable.ic_stat).setContentTitle(title).setContentText(text.take(160))
                    .setStyle(android.app.Notification.BigTextStyle().bigText(text.take(600)))
                    .setContentIntent(open).setAutoCancel(true).build())
            }
        }
    }

    private var switching = false

    /**
     * Zen or Copilot answered with a limit: go on with a free model of another provider (Copilot when signed in)
     * and resend the last message. With none, the retry card stays and offers the free options.
     */
    private fun fallToFree(id: String, capped: String, name: String) {
        if (switching) return
        // Manual switch: the retry card in the chat already offers the free models, so the one thing that must happen
        // off-screen is the notification that says the model stopped and where to go.
        if (!prefs.autoSwitch) {
            switching = true
            Graph.scope.launch {
                app.ocmobile.data.LimitNotice.show(Graph.app, id, name)
                switching = false
            }
            return
        }
        switching = true
        Graph.scope.launch {
            try {
                val last = chats[id]?.messages?.lastOrNull { it.info.isUser } ?: return@launch
                val text = last.parts.filter { it.type == "text" && it.raw.str("synthetic") != "true" }.joinToString("\n") { it.text }
                if (text.isBlank()) return@launch
                val lane = app.ocmobile.data.Limits.currentLane()
                val next = app.ocmobile.data.Limits.nextFree(avoid = capped)
                val tookOver = when {
                    next != null -> {
                        prefs.providerId = next.first; prefs.modelId = next.second; prefs.variant = ""
                        // Says which profile took over, and that the login and this session are untouched.
                        val to = app.ocmobile.data.Limits.currentLane()
                        toasts.tryEmit(app.ocmobile.data.Fallback.handoff(lane, to, next.third))
                        next.third
                    }
                    capped != FreeModels.COPILOT_ID && FreeModels.copilotAvailable() && FreeModels.enableCopilot() -> { toasts.tryEmit("$name's free limit is used up — switched to GitHub Copilot"); "GitHub Copilot" }
                    else -> null
                }
                // The notification is a statement about what happened, whichever way it went: a chat that silently
                // changed model is worse than one that stopped.
                app.ocmobile.data.LimitNotice.show(Graph.app, id, name, tookOver)
                if (tookOver == null) return@launch
                edit(Graph.app, id, last, text, emptyList())
            } catch (e: Exception) {
                toasts.tryEmit(e.message ?: "Could not switch the model")
            } finally { switching = false }
        }
    }

    suspend fun createSession(directory: String): Session {
        val s = api.createSession(directory, permission = permissionRules())
        upsert(s)
        return s
    }

    /**
     * Deletes a session that never received a message.
     *
     * A send that fails before the prompt is accepted used to leave the session behind, so ten failed sends left ten
     * empty "New chat" rows in the drawer — the visible half of the `Missing key` failure, and the half that looked
     * like the app was inventing chats. A session with history is never touched: a message that fails on an old chat is
     * not a reason to delete the chat.
     */
    suspend fun discardIfEmpty(sessionId: String) {
        val directory = all.value[sessionId]?.directory
        val chat = chats[sessionId]
        // The optimistic bubble is dropped by `send` before it rethrows, so "empty" here means nothing was accepted.
        if (chat != null && chat.messages.isNotEmpty()) return
        runCatching { api.deleteSession(sessionId, directory) }
        all.update { it - sessionId }
        chats.remove(sessionId)
        publish()
    }
}

data class RetryInfo(val message: String, val label: String?, val link: String?, val title: String?, val nextAt: Long? = null)

data class Attachment(val uri: Uri, val mime: String, val name: String) {
    val isImage get() = mime.startsWith("image/")
}

/** The user sees the todo list as a "Progress" card over their input, so the agent keeps one for real work. */
internal const val PLAN_INSTRUCTION = "For a task with three or more steps, keep a plan with the todowrite tool: write the steps " +
    "(short, in the user's language), then start on the first one right away in the same reply and work through all of them " +
    "without stopping to ask for permission, unless you truly need something from the user. Keep exactly one step in_progress " +
    "and mark each completed with todowrite as soon as it is done, before moving to the next. Don't talk about the list or " +
    "where it is shown. Skip the plan for questions, chat and one-step work."

/** "Now: Sunday, 15 November 2026, 15:42 (Europe/Warsaw)", for the agent. */
internal fun nowLine(): String {
    val z = java.time.ZonedDateTime.now()
    return "Now: " + z.format(java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, HH:mm", java.util.Locale.ENGLISH)) + " (" + z.zone.id + ")"
}

