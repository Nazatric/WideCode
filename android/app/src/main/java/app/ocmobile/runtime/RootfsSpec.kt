package app.ocmobile.runtime

/**
 * Whether the Ubuntu image on this phone was built from the base this app ships.
 *
 * The rootfs is extracted once — a 40 MB tarball of a whole operating system — and then kept forever, because it also
 * holds everything the person put inside it: projects under `/root`, the dev tools, the skills. A later app release
 * can ship a newer Ubuntu base, and until now nothing noticed: the old image simply stayed, and a bug that was fixed
 * upstream stayed with it.
 *
 * So the base the image was made from is written into it (`/.oc-rootfs`), and this compares that with the digest the
 * app wants. It only ever *reports*: refreshing means deleting Ubuntu and the software inside it, so that is a
 * decision for the person, not a background job.
 */
object RootfsSpec {
    enum class State {
        /** No Ubuntu here: the ordinary first install, nothing to compare. */
        Missing,

        /** Ubuntu from before the base was recorded. Which base it is cannot be known, so it is adopted as current. */
        Unknown,

        /** Made from the base this build ships. */
        Current,

        /** Made from an older base. Worth saying so; not worth doing anything about on its own. */
        Stale,
    }

    /** The file inside the image that records the base, relative to the rootfs. */
    const val STAMP = ".oc-rootfs"

    /**
     * @param ready whether the image is unpacked and configured at all
     * @param stamp what the image says it was built from, or null when it does not say
     * @param wanted the digest of the base this build ships
     */
    fun state(ready: Boolean, stamp: String?, wanted: String): State = when {
        !ready -> State.Missing
        stamp.isNullOrBlank() -> State.Unknown
        stamp.trim().equals(wanted.trim(), ignoreCase = true) -> State.Current
        else -> State.Stale
    }

    /** The single question Settings asks: is there a newer base than the one this Ubuntu was made from? */
    fun isStale(state: State) = state == State.Stale

    /** Whether the image should be settled — stamped as current — without asking, because there is nothing to ask about. */
    fun adopt(state: State) = state == State.Unknown
}
