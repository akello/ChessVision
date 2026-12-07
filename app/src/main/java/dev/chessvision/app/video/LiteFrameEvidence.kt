package dev.chessvision.app.video

import android.graphics.Bitmap
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.ChessQObservation
import dev.chessvision.app.vision.LiteReviewEngine
import dev.chessvision.app.vision.PieceCrop

/** Historical Lite probabilities from one owned image and fresh verified geometry.
 * Nano contributes only the fit; its piece probabilities are never substituted. */
class LiteFrameEvidence(private val lite: LiteReviewEngine, private val source: String) {
    fun read(upright: Bitmap, geometry: ChessQObservation, sequence: Long, elapsedMs: Long,
        timestampNs: Long, runId: String): RecoveryFrame {
        val fit=geometry.effectiveFit
        if(!BoardGeometry.goodFit(fit) || geometry.frameWidth!=upright.width ||
            geometry.frameHeight!=upright.height) {
            return RecoveryFrame(sequence,elapsedMs,timestampNs,emptyList(),runId)
        }
        val validated=requireNotNull(fit)
        val crop=PieceCrop.create(upright,validated)
            ?: return RecoveryFrame(sequence,elapsedMs,timestampNs,emptyList(),runId)
        try {
            val rect=geometry.readRect
            val coordinates=(listOf(rect.x,rect.y,rect.width,rect.height)+
                validated.corners.flatMap { listOf(it.x,it.y) }).toDoubleArray()
            fun input(name:String,image:Bitmap)=MeasuredInput(source,name,geometry.geometrySource,
                validated.sigma,validated.inliers,upright.width,upright.height,
                geometry.localizationRotation,coordinates,lite.classify(image))
            return RecoveryFrame(sequence,elapsedMs,timestampNs,
                listOf(input("lite-full",upright),input("lite-crop",crop)),runId)
        } finally { crop.recycle() }
    }
}
