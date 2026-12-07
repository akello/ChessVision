package dev.chessvision.app.video

import android.content.Context
import dev.chessvision.app.journal.*
import dev.chessvision.app.recovery.*
import dev.chessvision.app.vision.*
import java.io.File

/** Each callback owns the evidence of one distinct decoded video PTS. */
class VideoObservations(private val context: Context) {
    fun read(file: File, passId: String, currentFen: () -> String,
        endUs: Long = Long.MAX_VALUE, cancelled: () -> Boolean = { false },
        consume: (RecoveryFrame)->Unit): VideoFrames.End {
        val sampling=VideoSampling()
        var sequence=0L
        NanoChessQEngine(context).use { engine ->
            val evidence=NanoFrameEvidence(engine,"video-nano")
            // The live camera may carry a visually verified reference from preparation,
            // while a closed MP4 begins with an empty tracker. Find a real later model
            // anchor, then rewind the decoder; every early frame still needs fresh
            // LK/ORB verification against that image. No crop or probability is reused.
            var foundReference=false
            VideoFrames(file).read(endUs=90_000_000,cancelled=cancelled,
                stopAfterSample={ foundReference }) { sample ->
                val observation=engine.classify(sample.bitmap,0)
                foundReference=BoardGeometry.goodFit(observation.effectiveFit) &&
                    observation.geometrySource=="model-anchor"
            }
            return VideoFrames(file).read(endUs=endUs,cancelled=cancelled) { sample ->
                val pixels=IntArray(32*32) { i ->
                    val color=sample.bitmap.getPixel(i%32*sample.bitmap.width/32,i/32*sample.bitmap.height/32)
                    (((color shr 16) and 255)+((color shr 8) and 255)+(color and 255))/3
                }
                if(!sampling.accept(sample.ptsUs,pixels) && !sample.terminalRegion) return@read
                sequence++
                consume(evidence.read(sample.bitmap,0,sequence,sample.ptsUs/1000,
                    sample.ptsUs*1000,passId))
            }
        }
    }
}
