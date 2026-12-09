package app.ocmobile.data

import app.ocmobile.Graph

/**
 * Running out of a limit, said plainly: an error that is really "the free allowance is used up"
 * becomes a card with a way out (another free model, and the last message sent again), and when the
 * counted spending nears a limit the app says so once per window. The computer has the same.
 */
object Limits {
    private val re = Regex(
        "rate.?limit|quota|too many requests|\\b429\\b|insufficient|credit|free (tier|usage|plan)|usage limit|limit (reached|exceeded)|exceeded.*limit|daily limit|payload.too.large|prompt too long",
        RegexOption.IGNORE_CASE,
    )

    /** Whether an error is about a used-up allowance rather than something broken. */
    fun isLimit(name: String?, message: String): Boolean = re.containsMatchIn(message) || name?.contains("RateLimit", true) == true

    /**
     * Another free model to go on with, never the current one; [avoid] skips a provider whose allowance is gone.
     *
     * The order is [Fallback]': a model of the same lane first (a subscription's other models often have their own
     * allowance), then the guest lanes — the gateway's free tier, OpenRouter's free models, Gemini's free tier — and
     * never back to a paid model of the account that just ran out.
     */
    fun nextFree(avoid: String? = null): Triple<String, String, String>? {
        val p = Graph.prefs
        val models = Graph.catalog.providers.value.filter { it.id != FreeModels.POLLINATIONS_ID }
            .flatMap { pr -> pr.models.values.map { Triple(pr.id, it.id, it.name.ifBlank { it.id }) } }
        val lane = { pid: String, mid: String ->
            val cost = Team.cost("$pid/$mid")
            Fallback.lane(pid, mid, free = cost == "free", subscription = cost.startsWith("subscription"))
        }
        val all = Fallback.routes(models, lane)
        val current = all.firstOrNull { it.provider == p.providerId && it.model == p.modelId }
        val picked = Fallback.next(all.filter { it.lane != Fallback.Lane.Account }, current, avoid?.let { setOf(it) } ?: emptySet())
        return picked?.let { Triple(it.provider, it.model, it.label) }
    }

    /** The lane the selected model belongs to. */
    fun currentLane(): Fallback.Lane {
        val p = Graph.prefs
        val cost = Team.cost("${p.providerId}/${p.modelId}")
        return Fallback.lane(p.providerId, p.modelId, free = cost == "free", subscription = cost.startsWith("subscription"))
    }

    /** After a reply: if a counted window is 85% spent, say it once for that window. */
    fun checkSpending() {
        val s = Graph.usage.snapshot.value
        val w = listOf(s.fiveHour to "5-hour", s.week to "weekly", s.month to "monthly").firstOrNull { it.first.limit > 0 && it.first.percent >= 85 } ?: return
        val key = w.second + "@" + (w.first.resetAt ?: 0)
        if (Graph.prefs.limitWarned == key) return
        Graph.prefs.limitWarned = key
        Graph.chats.toasts.tryEmit("${w.first.percent.toInt()}% of the ${w.second} limit is used. Free models keep working when it runs out.")
    }
}
