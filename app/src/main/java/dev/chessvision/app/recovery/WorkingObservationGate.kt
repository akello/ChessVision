package dev.chessvision.app.recovery

/** Only settled, repeated live color maps update the revisable working beam.
 * This is a scheduling filter, not proof that the map is correct. */
class WorkingObservationGate(private val settleMs: Long = 600,
    private val refreshMs: Long = 5000, private val maxGapMs: Long = 30_000,
    private val maxColorChanges: Int = 4) {
    private var pending: String? = null
    private var since = 0L
    private var matches = 0
    private var lastFrame = 0L
    private var emitted: String? = null
    private var lastEmit = 0L
    private var previousAlternatives=emptySet<String>()

    fun reset() { pending = null; since = 0; matches = 0; lastFrame = 0; emitted = null; lastEmit = 0;previousAlternatives=emptySet() }

    fun offer(probabilities: FloatArray?, elapsedMs: Long): FloatArray? {
        val key = probabilities?.let(::colors)
        previousAlternatives=if(key==null) emptySet() else setOf(key)
        return if(offerKey(key,elapsedMs)) probabilities?.copyOf() else null
    }

    /** Several crops of one fresh frame are alternatives, never extra votes.
     * Settle on a color map repeated across frames even when the first crop
     * oscillates, then let the beam choose the best crop for each legal path. */
    fun offerAlternatives(probabilities:List<FloatArray>,elapsedMs:Long):List<FloatArray>? {
        val valid=probabilities.mapNotNull { p -> colors(p)?.let { it to p } }.distinctBy { it.first }
        if(valid.isEmpty()) { reset();return null }
        val continuous=elapsedMs>lastFrame && elapsedMs-lastFrame<=maxGapMs
        val chosen=valid.firstOrNull { continuous && it.first==pending }
            ?: valid.firstOrNull { continuous && it.first in previousAlternatives }
            ?: valid.first()
        previousAlternatives=valid.map { it.first }.toSet()
        return if(offerKey(chosen.first,elapsedMs)) valid.map { it.second.copyOf() } else null
    }

    private fun offerKey(key:String?,elapsedMs:Long):Boolean {
        if (key == null || elapsedMs <= 0) {
            pending = null; matches = 0; emitted = null; lastEmit = 0
            return false
        }
        if (pending == null || distance(pending!!,key) > maxColorChanges ||
            elapsedMs <= lastFrame || elapsedMs - lastFrame > maxGapMs) {
            pending = key
            since = elapsedMs
            matches = 1
        } else {
            matches++
        }
        lastFrame = elapsedMs
        if (matches < 2 || elapsedMs - since < settleMs ||
            (emitted?.let { distance(it,key) <= maxColorChanges } == true &&
                elapsedMs - lastEmit < refreshMs)) return false
        emitted = key
        lastEmit = elapsedMs
        return true
    }

    companion object {
        private fun distance(a: String,b: String): Int = a.indices.count { a[it] != b[it] }
        fun colors(p: FloatArray): String? {
            if (p.size != 832 || p.any { !it.isFinite() || it < 0 }) return null
            return buildString(64) {
                for (square in 0 until 64) {
                    val base = square * 13
                    val values = doubleArrayOf(p[base].toDouble(),
                        (1..6).sumOf { p[base + it].toDouble() },
                        (7..12).sumOf { p[base + it].toDouble() })
                    val total = values.sum()
                    val best = values.indices.maxBy { values[it] }
                    if (total <= 0 || values[best] / total <= .5) return null
                    append(".Wb"[best])
                }
            }
        }
    }
}
