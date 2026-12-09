package app.ocmobile.data

import app.ocmobile.Graph
import app.ocmobile.api.obj
import app.ocmobile.api.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The values a connector needs to start — a GitHub token, an API key, a bearer header — kept out of `opencode.jsonc`.
 *
 * They live in the Android Keystore-backed `SecretStore` under `mcp.<server>.<NAME>`, and reach the engine only through
 * the runtime MCP call (`PUT /api/experimental/mcp/:server`), which keeps its config in the process's memory rather
 * than in the file. The entry on disk keeps its command or URL without the values, so a copy of the phone's config, a
 * backup, or a bug report that carries it cannot carry a token with it.
 *
 * What this does *not* do: the values are in the engine's memory while the connector is connected — they have to be,
 * the server process starts with them in its environment. Disconnecting drops them; switching the connector back on
 * re-reads them from the store.
 */
object ConnectorSecrets {
    /** The list of names is itself stored encrypted, so even which services are configured does not sit in the clear. */
    private fun indexKey(server: String) = "mcp.$server.__names"

    private fun valueKey(server: String, name: String) = "mcp.$server.$name"

    /** The names stored for [server]. */
    fun names(server: String): List<String> = Graph.secrets.get(indexKey(server))
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.sorted()
        .orEmpty()

    /** Every value stored for [server], decrypted. A key the Keystore refuses to open is simply absent. */
    fun values(server: String): Map<String, String> = names(server)
        .mapNotNull { name -> Graph.secrets.get(valueKey(server, name))?.let { name to it } }
        .toMap()

    /** Replaces what is stored for [server]; an empty map forgets the server entirely. */
    fun put(server: String, values: Map<String, String>) {
        forget(server)
        val kept = values.filterValues { it.isNotBlank() }.keys.toList()
        for (name in kept) Graph.secrets.put(valueKey(server, name), values.getValue(name))
        if (kept.isEmpty()) Graph.secrets.delete(indexKey(server))
        else Graph.secrets.put(indexKey(server), kept.joinToString(","))
    }

    fun forget(server: String) {
        for (name in names(server)) Graph.secrets.delete(valueKey(server, name))
        Graph.secrets.delete(indexKey(server))
    }

    /**
     * The config to hand the engine: the entry as it is, plus the stored values in the field that belongs to its type.
     *
     * A local server takes `environment`. A remote one takes `headers` — and a value stored under a bare upper-case
     * name (`GITHUB_TOKEN`) is a bearer token with no header name of its own, which is what a token is nine times out
     * of ten; a value stored under a header name (`X-Api-Key`) is used exactly as written.
     */
    fun inject(server: String, config: JsonObject): JsonObject {
        val values = values(server)
        if (values.isEmpty()) return config
        val remote = config.str("type") == "remote"
        val field = if (remote) "headers" else "environment"
        val existing = config.obj(field) ?: JsonObject(emptyMap())
        val merged = buildJsonObject {
            existing.forEach { (name, value) -> put(name, value) }
            for ((name, value) in values) {
                if (remote && isHeaderName(name)) put(name, value)
                else if (remote) put("Authorization", if (value.startsWith("Bearer ", ignoreCase = true)) value else "Bearer $value")
                else put(name, value)
            }
        }
        return buildJsonObject {
            config.forEach { (name, value) -> if (name != field) put(name, value) }
            put(field, merged)
        }
    }

    /** `X-Api-Key`, `x-api-key`, `Authorization`: a name with a dash. `GITHUB_TOKEN` is not one. */
    private fun isHeaderName(name: String) = name.contains('-')

    /** Connects [server] with its secrets in place. False when the engine has no such entry to start. */
    suspend fun connect(server: String): Boolean {
        val entry = entry(server) ?: return false
        Graph.api.mcpAdd(server, inject(server, entry))
        return true
    }

    /** The MCP entry for [server] as the engine's config has it, without anything this store adds. */
    suspend fun entry(server: String): JsonObject? =
        runCatching { Graph.api.config() }.getOrNull()?.obj("mcp")?.obj(server)

    /**
     * `KEY=VALUE` lines, and `Name: value` ones, as a person writes them. Blank lines and `#` comments are dropped; a
     * line without a separator is not guessed at — it comes back in the second half so the dialog can name it.
     */
    fun parse(text: String): Pair<Map<String, String>, List<String>> {
        val good = LinkedHashMap<String, String>()
        val bad = mutableListOf<String>()
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val at = line.indexOfFirst { it == '=' || it == ':' }
            if (at <= 0) {
                bad += line
                continue
            }
            val name = line.substring(0, at).trim()
            val value = line.substring(at + 1).trim().removeSurrounding("\"").removeSurrounding("'")
            if (name.isEmpty() || value.isEmpty()) bad += line else good[name] = value
        }
        return good to bad
    }

    /** What a row can say about a connector that has secrets: how many, never which or what. */
    fun summary(server: String): String? =
        names(server).size.takeIf { it > 0 }?.let { "$it saved secret${if (it == 1) "" else "s"}" }
}
