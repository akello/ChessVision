package dev.chessvision.app.video

import android.content.Context
import android.graphics.BitmapFactory
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.LiteReviewEngine
import dev.chessvision.app.vision.NanoChessQEngine
import java.io.File

/** Slow post-game pass. Every accepted PTS is decoded anew; Lite sees the full
 * image and a crop built from that image's freshly checked geometry. */
class VideoLiteObservations(private val context: Context,private val liteThreads:Int=1) {
    fun read(file: File, passId: String, cancelled: () -> Boolean = { false }, endUs:Long=Long.MAX_VALUE,
        startUs:Long=0, anchor:FrameArchive.Companion.Anchor?=null, sampleStepUs:Long=1_000_000,denseTerminal:Boolean=true,
        allowOpeningReferenceScan:Boolean=true,onVideoRead:(Long,Long)->Unit={_,_->},
        consume: (RecoveryFrame)->Unit): VideoFrames.End {
        NanoChessQEngine(context,historical=true).use { geometry ->
            LiteReviewEngine(context,liteThreads).use { lite ->
                val evidence=LiteFrameEvidence(lite,"video-lite")
                var foundReference=false
                anchor?.let { saved -> BitmapFactory.decodeFile(saved.image.absolutePath)?.let { image ->
                    try { foundReference=geometry.seedArchivedAnchor(image,saved.fit) } finally { image.recycle() }
                } }
                if(!foundReference && allowOpeningReferenceScan) {
                    onVideoRead(0,90_000_000)
                    VideoFrames(file).read(endUs=90_000_000,cancelled=cancelled,
                        stopAfterSample={foundReference}) { sample ->
                        val observation=geometry.locate(sample.bitmap,0)
                        foundReference=BoardGeometry.goodFit(observation.effectiveFit) &&
                            observation.geometrySource=="model-anchor"
                    }
                }
                var sequence=0L
                onVideoRead(startUs,endUs)
                return VideoFrames(file).read(stepUs=sampleStepUs,startUs=startUs,endUs=endUs,cancelled=cancelled,denseTerminal=denseTerminal) { sample ->
                    sequence++
                    val observation=geometry.locate(sample.bitmap,0)
                    consume(evidence.read(sample.bitmap,observation,sequence,
                        sample.ptsUs/1000,sample.ptsUs*1000,passId))
                }
            }
        }
    }
}
