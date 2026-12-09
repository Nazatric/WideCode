package app.ocmobile.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * The public skills index, by keyword.
 *
 * `skills.sh` publishes `GET /api/search?q=…` without authentication and answers with the only three things a person
 * needs to decide: the skill's name, where it comes from (`owner/repo`), and how many times it has been installed. The
 * `/api/v1/...` endpoints that would also give descriptions and file trees want a Vercel OIDC token, which a phone app
 * cannot have, so this uses the public one and says what it does not know.
 *
 * Installing is not different from any other skill: the result's `owner/repo` is the source, and the request goes
 * through the same Allow card as everything else. Nothing here runs an installer.
 */
object SkillSearch {
    /** One skill from the index. */
    data class Found(val id: String, val name: String, val source: String, val installs: Long)

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Skills matching [query]. The index wants at least two characters and answers an empty list below that rather
     * than an error, so this does too — a search field that shouts at one letter is worse than one that waits.
     */
    suspend fun find(query: String, limit: Int = 20): List<Found> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.length < 2) return@withContext emptyList()
        val url = "https://skills.sh/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", q)
            .addQueryParameter("limit", limit.coerceIn(1, 200).toString())
            .build()
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("skills.sh said ${response.code}")
            parse(response.body?.string().orEmpty())
        }
    }

    /** The response as written, split out so it can be tested without a network. */
    fun parse(body: String): List<Found> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val rows = (root["skills"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { it as? JsonObject }
            ?: root["results"]?.jsonArray?.mapNotNull { it as? JsonObject }
            ?: return emptyList()
        return rows.mapNotNull { row ->
            val source = row["source"]?.jsonPrimitive?.content?.takeIf { it.contains('/') } ?: return@mapNotNull null
            val id = row["id"]?.jsonPrimitive?.content ?: "$source/${row["skillId"]?.jsonPrimitive?.content ?: ""}"
            val name = row["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: row["skillId"]?.jsonPrimitive?.content
                ?: id.substringAfterLast('/')
            val installs = runCatching { row["installs"]?.jsonPrimitive?.long }.getOrNull()
                ?: runCatching { row["installs"]?.jsonPrimitive?.int?.toLong() }.getOrNull()
                ?: 0L
            Found(id, name, source, installs)
        }
    }

    /** "31.7K installs": the only ranking signal the public index gives. */
    fun installs(count: Long): String = when {
        count >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM installs", count / 1_000_000.0)
        count >= 1_000 -> String.format(java.util.Locale.US, "%.1fK installs", count / 1_000.0)
        count == 1L -> "1 install"
        count <= 0L -> "no installs counted"
        else -> "$count installs"
    }
}
