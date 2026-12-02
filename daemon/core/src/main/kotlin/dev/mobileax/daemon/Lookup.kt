package dev.mobileax.daemon

/**
 * A node lookup that gets a short second chance. The host finds a node in
 * its dump and sends its id; the daemon's By lookup has, rarely, missed that
 * same node at that moment and found it a moment later (a node briefly not
 * reported visible, presumably). One miss is not an answer.
 */
internal object Lookup {
    /** Longest single wait between looks: a missed node needs no event to come back. */
    const val STEP_MS = 150L

    /** How long a node action looks before NOT_FOUND. */
    const val BUDGET_MS = 1000L

    /**
     * [look] now; if it finds nothing, again after each [wake] until
     * [budgetMs] has passed on [now]. [wake] waits at most the ms it is
     * given and may return sooner (a screen change).
     */
    fun <T : Any> retry(budgetMs: Long, now: () -> Long, wake: (Long) -> Unit, look: () -> T?): T? {
        look()?.let { return it }
        val deadline = now() + budgetMs
        while (true) {
            val left = deadline - now()
            if (left <= 0) return null
            wake(minOf(left, STEP_MS))
            look()?.let { return it }
        }
    }
}
