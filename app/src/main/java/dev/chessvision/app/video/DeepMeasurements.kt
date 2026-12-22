package dev.chessvision.app.video

import dev.chessvision.app.data.*
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.journal.ReviewedBatch
import dev.chessvision.app.recovery.TranscriptCheck
import dev.chessvision.app.recovery.VideoLineSearch
import dev.chessvision.app.recovery.WorkingHistoryReplay
import dev.chessvision.app.recovery.WorkingPathRepair
import dev.chessvision.app.session.GameHistory
import java.io.IOException

/** A single completed series, never a union of partial runs. Old Room rows
 * have no model field. The unversioned video-lite format belongs exclusively
 * to the pinned V6 weights; a different model must use a new source name. */
internal object DeepMeasurements {
    private const val LITE_V6="b5469a816bbc0c0574c4c02da6aff95286b1e3c90cb233e4e3d8750e1eed6e51"
    private const val MAX_GAP_US=2_250_000L // 2 s sampling plus decoder cadence

    fun eligible(old:VideoAnalysisRow,pass:VideoAnalysisRow,last:HistoryRevisionRow?) =
        old.state.endsWith(":DEEP") && ReplayOutcome.parse(old.state)!=null &&
            old.error==null && old.frameCount in 3..100_000 && old.byteCount>0 &&
            compatibleMeasurements(old,pass,last)

    /** A second source can expose a short move between video samples.
     * Audit the sources separately so a dense series cannot hide it. */
    fun matches(choice:VideoLineSearch.Choice,startFen:String,confirmed:List<String>,
        full:List<WorkingHistoryReplay.Frame>,journal:List<WorkingHistoryReplay.Frame>,
        other:List<WorkingHistoryReplay.Frame>,checkActive:()->Unit):Boolean {
        if(choice.fen!=startFen || choice.sans.size<=confirmed.size ||
            choice.sans.take(confirmed.size)!=confirmed || full.isEmpty()) return false
        val endFen=GameHistory.replay(startFen,choice.sans.joinToString(" ")).fen
        val reads=full.last().inputs.mapNotNull { it.probabilities }
        if(reads.isEmpty() || WorkingPathRepair.cost(endFen,reads)>1.25) return false
        return listOf(full,journal,other.sortedBy { it.elapsedMs }).all {
            TranscriptCheck.firstConflict(startFen,choice.sans,it,checkActive)==null
        }
    }

    fun read(old:VideoAnalysisRow,durationMs:Long,modelHash:String,
        page:(Long)->List<VideoFrameRow>,tick:(Long)->Unit):List<WorkingHistoryReplay.Frame>? {
        if(modelHash!=LITE_V6 || ReviewedBatch.MODEL_HASH!=LITE_V6 || durationMs<=0 ||
            durationMs*1000-old.lastPtsUs !in -999L..MAX_GAP_US) return null
        val frames=mutableListOf<WorkingHistoryReplay.Frame>()
        var lastUs=-1L
        var bytes=0L
        while(frames.size<old.frameCount) {
            val rows=page(frames.size+1L)
            if(rows.isEmpty()) return null
            for(row in rows) {
                if(row.analysisId!=old.id || row.sequence!=frames.size+1L || row.sequence>old.frameCount ||
                    row.ptsUs<0 || row.ptsUs>old.lastPtsUs) return null
                if(lastUs<0) {
                    if(row.ptsUs>250_000) return null
                } else if(row.ptsUs/1000<=lastUs/1000 || row.ptsUs-lastUs>MAX_GAP_US) return null
                val inputs=try {
                    EvidenceCodec.decode(VideoAnalysisStore.unpack(row.evidence))
                } catch(_:IOException) { return null }
                  catch(_:IllegalArgumentException) { return null }
                if(inputs.size!=2 || inputs.map { it.pieceInput }.toSet()!=setOf("lite-full","lite-crop") ||
                    inputs.any { it.source!="video-lite" || !WorkingHistoryReplay.valid(it) } ||
                    !inputs.first().geometry.contentEquals(inputs.last().geometry)) return null
                bytes+=row.evidence.size
                lastUs=row.ptsUs
                frames+=WorkingHistoryReplay.Frame(lastUs/1000,inputs)
                tick(lastUs/1000)
            }
        }
        return frames.takeIf { bytes==old.byteCount && lastUs==old.lastPtsUs }
    }
}
