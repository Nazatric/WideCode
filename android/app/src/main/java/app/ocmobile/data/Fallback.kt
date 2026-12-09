package app.ocmobile.data

/**
 * Two profiles in one app, side by side, without logging out.
 *
 * The account profile is what the key that is signed in pays for — a subscription (OpenCode Go, GitHub Copilot) or a
 * metered provider. The guest profile is everything that answers without any login at all: the gateway's free tier,
 * OpenRouter's `-free` models and Gemini's free tier. The first is the one the user chose; the rest are what a turn
 * continues on when the account's allowance is gone.
 *
 * Nothing here touches credentials. A handoff changes which model serves the next step; the signed-in key stays in the
 * vault, the session keeps its history, and the very next turn can go back to the account — which is what "without
 * logout" and "memory intact" mean in practice: [handoff] only returns the sentence the chat shows, and
 * [Lane.Account] is never selected *because* a guest lane failed.
 *
 * (Named `Fallback` rather than `Profiles`: saved setups already own that name in `AgentSettings`.)
 */
object Fallback {
    /** Which allowance a model spends. */
    enum class Lane(val label: String) {
        /** The signed-in key: a subscription or a metered provider. */
        Account("logged-in"),
        /** The gateway's free tier — no login, the `public` key the engine uses when nothing is connected. */
        Guest("guest"),
        /** OpenRouter's free models (`:free` / `-free`), free of charge, one key of their own. */
        OpenRouterFree("OpenRouter free"),
        /** Gemini Flash on Google's free tier. */
        GeminiFree("Gemini free"),
    }

    /** One model that can serve a step, with the lane it belongs to. */
    data class Route(val provider: String, val model: String, val label: String, val lane: Lane)

    private val geminiFreeModels = setOf("gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.0-flash", "gemini-2.0-flash-lite")

    /**
     * The lane a model belongs to. [free] is the catalog's own verdict (both price fields zero), [subscription] is a
     * subscription provider, and the rest is metered — which is the account's.
     */
    fun lane(providerId: String, modelId: String, free: Boolean, subscription: Boolean): Lane {
        val p = providerId.lowercase()
        val m = modelId.lowercase()
        return when {
            subscription -> Lane.Account
            p == "openrouter" && (m.endsWith(":free") || m.endsWith("-free")) -> Lane.OpenRouterFree
            (p == "google" || p == "google-vertex" || p == "google-gemini") && m in geminiFreeModels -> Lane.GeminiFree
            // The gateway's own free models are the guest lane; its paid ones need the account.
            p == "opencode" && free -> Lane.Guest
            free -> Lane.Guest
            else -> Lane.Account
        }
    }

    /** Every route worth trying, in the order they are tried. */
    fun routes(
        models: List<Triple<String, String, String>>,
        laneOf: (provider: String, model: String) -> Lane,
    ): List<Route> = models.map { (provider, model, label) -> Route(provider, model, label, laneOf(provider, model)) }

    /**
     * What to try after [current] could not serve a step, and the lane it belongs to.
     *
     * A model of the same lane first — a subscription's other models often have their own allowance — then the guest
     * lanes in the order that needs least from the user: the gateway's free tier (nothing at all), OpenRouter's free
     * models, Gemini's. The account lane is last: it is the one that just ran out.
     */
    fun next(all: List<Route>, current: Route?, avoidProviders: Set<String> = emptySet()): Route? {
        val usable = all.filter { it.provider !in avoidProviders && it != current }
        val order = listOf(current?.lane ?: Lane.Account, Lane.Guest, Lane.OpenRouterFree, Lane.GeminiFree, Lane.Account)
        for (lane in order) {
            // The caller's order (the catalog's own ranking) decides within a lane.
            usable.firstOrNull { it.lane == lane }?.let { return it }
        }
        return usable.firstOrNull()
    }

    /** The sentence the chat shows where a step moved from the account to a guest lane. */
    fun handoff(from: Lane, to: Lane, model: String): String = when {
        from == to -> "Continuing on $model."
        from == Lane.Account -> "The account's allowance ran out, so this turn continues on $model (${to.label}). " +
            "Your login is untouched and this conversation keeps its history."
        to == Lane.Account -> "Continuing on $model (${to.label}) — the signed-in profile again."
        else -> "Continuing on $model (${to.label})."
    }

    /** The same sentence for a platform notification, which has less room. */
    fun shortHandoff(to: Lane, model: String): String = when (to) {
        Lane.Account -> "Continuing on $model."
        Lane.Guest -> "$model (guest, no login) took over."
        Lane.OpenRouterFree -> "$model (OpenRouter free) took over."
        Lane.GeminiFree -> "$model (Gemini free) took over."
    }

    /** Whether the paragraph in Settings should offer the guest lanes at all: they exist unless every one is gone. */
    fun hasGuestLane(all: List<Route>): Boolean = all.any { it.lane != Lane.Account }
}
