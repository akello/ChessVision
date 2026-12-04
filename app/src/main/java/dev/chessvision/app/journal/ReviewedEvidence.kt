package dev.chessvision.app.journal

/** Completion time is deliberately separate from capture time. */
data class ReviewedFrame(val sequence: Long, val elapsedMs: Long, val imageTimestampNs: Long, val inputs: List<MeasuredInput>)
data class ReviewedBatch(val id: String, val historyEpoch: Long, val startedElapsedMs: Long,
    val completedElapsedMs: Long, val frames: List<ReviewedFrame>) {
    companion object { const val MODEL_HASH="b5469a816bbc0c0574c4c02da6aff95286b1e3c90cb233e4e3d8750e1eed6e51" }
}
