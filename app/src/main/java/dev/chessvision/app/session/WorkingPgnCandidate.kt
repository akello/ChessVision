package dev.chessvision.app.session

/** A legal hypothesis kept separate from the confirmed game history. */
data class WorkingPgnCandidate(
    val sans: List<String>,
    val source: String,
    val checkpointPlies: Int,
    val alternatives: Int,
    val analyzedThroughMs: Long,
)
