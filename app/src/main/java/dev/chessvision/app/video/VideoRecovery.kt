package dev.chessvision.app.video

import android.content.Context
import android.media.MediaMetadataRetriever
import dev.chessvision.app.data.*
import dev.chessvision.app.session.*
import java.io.File

/** Worker-owned post-game path. Never emits live observations or camera handoffs. */
class VideoRecovery(private val context:Context,private val db:GameDatabase,
    private val timer:AnalysisTimer?=null) {
    enum class Model { NANO, LITE }
    companion object {
        private val legacyLiteFailures=setOf("LITE_WINDOW_LIMIT","LITE_AMBIGUOUS","LITE_NO_PATH","LITE_BUDGET_EXHAUSTED","LITE_WAITING_FOR_EVIDENCE")
        /** One automatic Lite pass for an unchanged video and history basis. */
        fun nextModel(priorState:String?):Model? = when {
            priorState==null || priorState in setOf("CANCELLED","INTERRUPTED","RUNNING","LITE_INTERRUPTED") -> Model.LITE
            priorState in legacyLiteFailures -> Model.LITE // one cached replay with the new temporal policy
            priorState=="READY" || priorState=="APPLIED" || priorState.startsWith("LITE_") -> null
            else -> Model.LITE
        }
    }
    data class Result(val passId:String,val state:String,val plies:Int)
    fun analyze(game:SavedGame,cancelled:()->Boolean,model:Model=Model.NANO,progress:(Long,Int)->Unit={_,_->}):Result {
        val clip=game.videos.single();require(clip.fileName==File(clip.fileName).name && clip.status==VideoStatus.READY)
        val file=File(context.filesDir,"recordings/${clip.fileName}")
        val store=VideoAnalysisStore(db)
        val pass=(if(model==Model.LITE) store.resumeLite(game,file) else null) ?: store.start(game,file)
        val history=VideoHistory(game.startFen,minStableMs=if(model==Model.LITE) VideoHistory.POSTGAME_STABLE_MS else 600) {
            sans,proof -> store.proof(pass.id,sans,proof)
        }
        var lastPts=pass.lastPtsUs
        var sequence=pass.frameCount
        try {
            if(pass.frameCount>0) {
                val proof=db.videoAnalysis().proofs(pass.id).lastOrNull()
                val cached=mutableListOf<dev.chessvision.app.recovery.RecoveryFrame>()
                var since=proof?.fromSequence ?: 1L
                while(since<=pass.frameCount) {
                    check(!cancelled()) { "VIDEO_CANCELLED" }
                    val page=db.videoAnalysis().frames(pass.id,since)
                    check(page.isNotEmpty()) { "VIDEO_CACHE_GAP" }
                    for(row in page) {
                        check(row.sequence==since++) { "VIDEO_CACHE_GAP" }
                        cached+=dev.chessvision.app.recovery.RecoveryFrame(row.sequence,row.ptsUs/1000,row.ptsUs*1000,
                            emptyList(),pass.id,encodedInputs=VideoAnalysisStore.unpack(row.evidence))
                    }
                }
                history.restore(proof?.let { GameHistory.sans(it.anchorMoves) } ?: emptyList(),
                    proof?.let { GameHistory.sans(it.moves) } ?: emptyList(),proof?.sequence ?: -1,cached)
                progress(lastPts/1000,history.sans.size)
            }
            fun accept(frame:dev.chessvision.app.recovery.RecoveryFrame) {
                val pts=frame.imageTimestampNs/1000
                if(pts<=lastPts) return // One overlapping seek sample; its original measurement is retained.
                val next=frame.copy(sequence=++sequence)
                store.append(pass.id,next);history.accept(next);lastPts=pts
                progress(lastPts/1000,history.sans.size)
            }
            val reusable=db.videoAnalysis().allForGame(game.id).firstOrNull { old -> model==Model.LITE && old.id!=pass.id &&
                old.state in legacyLiteFailures && old.frameCount>0 && old.sha256==pass.sha256 &&
                old.fileName==pass.fileName && old.startFen==pass.startFen && old.basisMoves==pass.basisMoves &&
                old.basisCandidate==pass.basisCandidate && old.basisResult==pass.basisResult &&
                old.basisFinished==pass.basisFinished && old.revisions==pass.revisions && old.journalBoundary==pass.journalBoundary
            }?.takeIf { old ->
                val duration=MediaMetadataRetriever().use { reader -> reader.setDataSource(file.absolutePath)
                    requireNotNull(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()*1000 }
                old.lastPtsUs in (duration-2_000_000).coerceAtLeast(0)..duration
            }
            val end=if(reusable!=null) {
                timer?.begin(AnalysisProgress.Stage.CACHE,reusable.frameCount)
                android.util.Log.i("ChessVision","VIDEO_CACHE_REPLAY source=${reusable.id} frames=${reusable.frameCount}")
                var since=1L
                while(since<=reusable.frameCount) {
                    check(!cancelled()) { "VIDEO_CANCELLED" }
                    val page=db.videoAnalysis().frames(reusable.id,since)
                    check(page.isNotEmpty()) { "VIDEO_CACHE_GAP" }
                    for(row in page) {
                        check(row.sequence==since++) { "VIDEO_CACHE_GAP" }
                        val inputs=dev.chessvision.app.journal.EvidenceCodec.decode(VideoAnalysisStore.unpack(row.evidence))
                        require(inputs.all { it.source in setOf("video-lite","archive-lite") })
                        accept(dev.chessvision.app.recovery.RecoveryFrame(row.sequence,row.ptsUs/1000,row.ptsUs*1000,inputs,pass.id))
                        timer?.advance(row.ptsUs/1000)
                    }
                }
                VideoFrames.End(lastPts,true)
            } else when(model) {
                Model.NANO -> VideoObservations(context).read(file,pass.id,{GameHistory.replay(game.startFen,history.sans.joinToString(" ")).fen},cancelled=cancelled,consume=::accept)
                Model.LITE -> HistoricalLiteSource(context,timer=timer).read(game.id,clip.fileName,file,pass.id,cancelled,
                    fromUs=lastPts.coerceAtLeast(0),consume=::accept)
            }
            timer?.saving()
            history.finish()
            val complete=end.complete && end.ptsUs==lastPts && history.provedThrough==db.videoAnalysis().get(pass.id)!!.frameCount
            val audit=if(complete) OriginalVideoAudit.audit(game.startFen,history.sans,store.original(game.id)) else null
            // A complete, unique video history already includes every video
            // checkpoint. Raw camera crops are correlated interpretations of
            // the same scene; their disagreement is provenance, not a veto.
            val baseState=if(complete) "READY" else history.status
            val state=if(model==Model.LITE && baseState!="READY") "LITE_V2_$baseState" else baseState
            store.finish(pass.id,state,complete,if(audit?.accepted==false) audit.reason else null)
            return Result(pass.id,state,history.sans.size)
        } catch(error:Exception) {
            store.finish(pass.id,if(cancelled()) "CANCELLED" else if(model==Model.LITE) "LITE_ERROR" else "ERROR",false,error.message)
            throw error
        }
    }
}
