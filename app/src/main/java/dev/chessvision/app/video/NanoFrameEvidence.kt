package dev.chessvision.app.video

import android.graphics.Bitmap
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.recovery.HistoryRecovery
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.vision.AlternativePieceInput
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.ChessQObservation
import dev.chessvision.app.vision.NanoChessQEngine

/** Shared historical Nano policy for finalized MP4 and the live image archive.
 * State carries only an input name; every tensor and geometry belongs to this bitmap. */
class NanoFrameEvidence(private val engine: NanoChessQEngine, private val source: String) {
    private var alternate=0
    private var preferred: AlternativePieceInput?=null

    fun read(bitmap:Bitmap,rotation:Int,sequence:Long,elapsedMs:Long,timestampNs:Long,runId:String):RecoveryFrame {
        val measured=mutableListOf<MeasuredInput>()
        fun record(o:ChessQObservation) {
            val fit=o.effectiveFit;val rect=o.readRect
            measured+=MeasuredInput(source,o.pieceInput,o.geometrySource,
                fit?.sigma ?: Double.NaN,fit?.inliers ?: 0,o.frameWidth,o.frameHeight,o.localizationRotation,
                (listOf(rect.x,rect.y,rect.width,rect.height)+(fit?.corners?.flatMap { listOf(it.x,it.y) } ?: emptyList())).toDoubleArray(),
                o.classes.takeIf { p -> p.size==832 && p.all { it.isFinite() } }?.copyOf())
        }
        val primary=engine.classify(bitmap,rotation);record(primary)
        if(BoardGeometry.goodFit(primary.effectiveFit) && primary.classes.all { it.isFinite() }) {
            val alternatives=AlternativePieceInput.entries
            val choices=buildList {
                preferred?.let(::add)
                if(AlternativePieceInput.CROP_90 !in this) add(AlternativePieceInput.CROP_90)
                for(offset in alternatives.indices) {
                    val input=alternatives[(alternate+offset)%alternatives.size]
                    if(input !in this) add(input)
                }
            }.take(4)
            for(input in choices) {
                alternate=(alternatives.indexOf(input)+1)%alternatives.size
                val candidate=engine.classifyAlternative(bitmap,rotation,primary,input) ?: continue
                record(candidate)
                val pair=RecoveryFrame(sequence,elapsedMs,timestampNs,
                    listOf(measured.first(),measured.last()),runId)
                if(HistoryRecovery().endpointKey(pair)!=null) { preferred=input;break }
            }
        }
        return RecoveryFrame(sequence,elapsedMs,timestampNs,measured,runId)
    }
}
