package dev.chessvision.app.recovery

/** Scheduling only: every attempt still reads its complete window and proves its own history.
 * A delayed review must not permanently replace the latest raw endpoint. Alternation also
 * keeps Lite available when Nano cannot resolve a persistent color error.
 */
class LiveRecoverySources {
    private data class Key(val run: String, val issue: String, val epoch: Long)
    private var key: Key? = null
    private var reviewedNext = false

    fun next(run: String, issue: String, epoch: Long, reviewEndpoint: Long?): Long? {
        val current = Key(run, issue, epoch)
        if (key != current || reviewEndpoint == null) {
            key = current
            reviewedNext = false
        }
        if (reviewEndpoint == null) return null
        val selected = if (reviewedNext) reviewEndpoint else null
        reviewedNext = !reviewedNext
        return selected
    }
}
