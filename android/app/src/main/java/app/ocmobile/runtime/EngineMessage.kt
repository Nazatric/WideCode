package app.ocmobile.runtime

/**
 * What to tell someone when the engine cannot be fetched.
 *
 * The engine is not in the APK: it is built by CI, attached to a GitHub release, and downloaded on first setup, so a
 * repository with no published release has no engine for anyone — which is exactly how the first real install failed,
 * after 40 MB of Ubuntu, with the message "Could not read the engine checksum (404)". That number describes the HTTP
 * response and nothing a person can act on.
 *
 * So a failed lookup is turned into a sentence that says what is wrong with the *build*, and the technical detail stays
 * in the log where it is useful.
 */
object EngineMessage {
    const val NAME = "widecode-engine-linux-arm64"

    /**
     * @param code the HTTP status the checksum lookup came back with
     * @return what to show, or null when the status says nothing worth rewording (the caller has its own message)
     */
    fun forStatus(code: Int): String? = when (code) {
        // `releases/latest/download/...` answers 404 both when there is no release at all and when the newest one has
        // no asset by that name, and the difference does not change what a person has to do: wait for a build, or
        // point setup at a file.
        404 -> "Nothing has been published to install yet: this app's release needs $NAME. Setup can retry later, or install an engine from a file."
        401, 403, 429 -> "GitHub refused the request ($code), which usually means too many in a short time. Try again in a few minutes."
        in 500..599 -> "GitHub did not answer ($code). Try again in a few minutes."
        else -> null
    }
}
