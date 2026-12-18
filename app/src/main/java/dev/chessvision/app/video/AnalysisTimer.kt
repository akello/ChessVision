package dev.chessvision.app.video

/** A recording timestamp is not a clock: cached intervals are skipped and replays rewind. */
data class AnalysisProgress(val stage: Stage, val positionMs: Long, val remainingMs: Long?,
    val missingSinceMs:Long?=null,val conflictSinceMs:Long?=null,
    val plies:Int?=null,val lastMove:String?=null) {
    enum class Stage { JOURNAL, SELECT, JPEG, VIDEO, CACHE, FINAL, SAVE }
}

/** Owned by one recovery worker for one attempt. Never used to decide which frames to read. */
class AnalysisTimer(private val clock: () -> Long, private val emit: (AnalysisProgress) -> Unit) {
    private var stage = AnalysisProgress.Stage.JOURNAL
    private var started = 0L
    private var reported = 0L
    private var total = 0L
    private var done = 0L
    private var position = 0L
    private var journalCount = 0L
    private var journalMs = 0L
    private var measured = 0L
    private var futureFrames = 0L
    private var frameMs = 0.0
    private var previousFrame: Long? = null
    private var missingSince:Long?=null
    private var conflictSince:Long?=null

    fun begin(phase: AnalysisProgress.Stage, count: Long, fromMs: Long = 0L) {
        stage = phase
        started = clock()
        reported = started
        position = fromMs
        total = count
        done = 0
        previousFrame = null
        missingSince=null
        conflictSince=null
        emit(AnalysisProgress(stage, position, null))
    }

    fun media(phase: AnalysisProgress.Stage, count: Long, later: Long, fromMs: Long) {
        futureFrames = later
        begin(phase, count, fromMs)
    }

    fun advance(ptsMs: Long, boardFound:Boolean?=null, conflict:Boolean=false,
        moves:(()->List<String>)?=null) {
        missingSince=if(boardFound==false) missingSince ?: ptsMs else null
        conflictSince=if(boardFound==true && conflict) conflictSince ?: ptsMs else null
        val now = clock()
        position = ptsMs
        done++
        val elapsed = now - started
        val left = (total - done).coerceAtLeast(0)
        if (stage == AnalysisProgress.Stage.JOURNAL) {
            journalMs = elapsed
            journalCount = done
        }
        val remaining = if (stage == AnalysisProgress.Stage.JPEG || stage == AnalysisProgress.Stage.VIDEO) {
            // Ignore selection, seek and model startup. Smooth thermal throttling and variable fits.
            previousFrame?.let { previous ->
                val sample = (now - previous).toDouble()
                if (sample > 0) frameMs = if (frameMs == 0.0) sample else frameMs * 0.9 + sample * 0.1
            }
            previousFrame = now
            measured++
            val pending = left + futureFrames
            // The final merge may replace journal entries. Its size is approximate until ordered().
            val replay = if (journalCount > 0) journalMs.toDouble() * (journalCount + measured + pending) / journalCount else 0.0
            if (measured >= 4 && frameMs > 0) (frameMs * pending + replay).toLong() else null
        } else if (done >= 2 && elapsed >= 1000) {
            (elapsed.toDouble() * left / done).toLong()
        } else null
        if (now - reported >= 1_000 || done == total) {
            reported = now
            val sans=moves?.invoke()
            emit(AnalysisProgress(stage, position, remaining?.takeIf { it > 0 },
                missingSince?.takeIf { ptsMs-it>=30_000 },conflictSince?.takeIf { ptsMs-it>=30_000 },
                sans?.size,sans?.lastOrNull()))
        }
    }

    fun saving() = begin(AnalysisProgress.Stage.SAVE, 0, position)
}
