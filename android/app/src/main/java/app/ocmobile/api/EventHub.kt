package app.ocmobile.api

import app.ocmobile.Graph
import app.ocmobile.runtime.RuntimeController
import app.ocmobile.runtime.RuntimeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.ocmobile.widecode.recovery.RecoveryEvent
import app.ocmobile.widecode.recovery.RecoveryJson
import kotlinx.serialization.json.JsonObject

/**
 * One SSE connection to the engine's `/api/event`, which carries the events of every session.
 *
 * The frames are v2 (`{id, type, created, location, data}`); [V2Events] turns them into the events the rest of the app
 * speaks, so a reconnect replays the reducer's own state reset rather than leaving half a message behind.
 */
class EventHub(private val api: OpenCodeApi, private val runtime: RuntimeController) {
    data class Event(val directory: String?, val type: String, val props: JsonObject)

    val events = MutableSharedFlow<Event>(extraBufferCapacity = 1024)
    val connected = MutableStateFlow(false)
    /** Grows on every (re)connect: subscribers must reload their state. */
    val generation = MutableStateFlow(0)

    private val reducer = V2Events()

    fun start(scope: CoroutineScope) {
        scope.launch {
            // Connect to the local server when it runs, or to the selected remote device.
            combine(runtime.state, Graph.devices.activeId) { s, d -> if (d.isNotEmpty()) "remote:$d" else if (s is RuntimeState.Running) "local" else "" }
                .distinctUntilChanged()
                .collectLatest { target ->
                    if (target.isNotEmpty()) connectLoop() else connected.value = false
                }
        }
    }

    private suspend fun connectLoop() {
        var backoff = 500L
        while (currentCoroutineContext().isActive) {
            try {
                withContext(Dispatchers.IO) { stream { backoff = 500L } }
            } catch (_: Exception) { }
            connected.value = false
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(8000)
        }
    }

    private suspend fun stream(onOpen: () -> Unit) {
        val call = api.streamHttp.newCall(api.request("/api/event").header("Accept", "text/event-stream").build())
        val handle = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) return
                onOpen()
                connected.value = true
                generation.value++
                reducer.reset()
                val src = r.body.source()
                val data = StringBuilder()
                while (true) {
                    val line = src.readUtf8Line() ?: break
                    if (line.isEmpty()) {
                        if (data.isNotEmpty()) { dispatch(data.toString()); data.setLength(0) }
                    } else if (line.startsWith("data:")) {
                        data.append(line.removePrefix("data:").removePrefix(" "))
                    }
                }
            }
        } finally { handle.dispose() }
    }

    private fun dispatch(json: String) {
        val o = runCatching { OcJson.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return
        val type = o.str("type") ?: return
        val data = o.obj("data") ?: JsonObject(emptyMap())
        val directory = o.obj("location")?.str("directory")
        // A recovery event's fields are the payload itself; folding it into the shared state first keeps a banner or a
        // notification correct even when no chat screen is open.
        if (RecoveryEvent.isRecovery(type) && Graph.isPrefsReady()) {
            runCatching { RecoveryJson.decodeFromJsonElement(RecoveryEvent.serializer(), data) }
                .getOrNull()
                ?.let { Graph.recovery.onEvent(it) }
        }
        // Recovery events are also passed through untranslated: the banner reads them, and the reducer only adds the
        // inline marker when a turn is actually streaming.
        if (RecoveryEvent.isRecovery(type)) {
            events.tryEmit(Event(directory, type, data))
        }
        reducer.translate(o).forEach { out -> events.tryEmit(Event(directory, out.type, out.props)) }
    }
}
