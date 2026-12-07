package dev.chessvision.app.vision

import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import kotlin.math.hypot

/** Fresh checker-grid evidence, using OpenCV cornerSubPix + RANSAC (4.12.0).
 * A model contour is only a proposal. Piece identities and expected positions are never used.
 * The indexed 7x7 lattice independently checks the model proposal or descriptor-matched pose.
 */
internal object BoardGridVerifier {
    fun refine(gray: Mat, fit: BoardFit, reason: (String)->Unit = {}): BoardFit? {
        fun reject(message: String): BoardFit? { reason(message); return null }
        if (!BoardGeometry.inFrame(fit, gray.cols(), gray.rows())) return reject("bounds")
        val src = MatOfPoint2f(*fit.corners.map { org.opencv.core.Point(it.x,it.y) }.toTypedArray())
        val outer = MatOfPoint2f(org.opencv.core.Point(0.0,0.0),org.opencv.core.Point(256.0,0.0),
            org.opencv.core.Point(256.0,256.0),org.opencv.core.Point(0.0,256.0))
        val h = Imgproc.getPerspectiveTransform(src,outer)
        val inv = h.inv()
        val warped = Mat(); val patch = Mat()
        val ideal = (1..7).flatMap { r -> (1..7).map { c -> org.opencv.core.Point(c*32.0,r*32.0) } }
        val refined = MatOfPoint2f(*ideal.toTypedArray())
        val from = MatOfPoint2f(); val pixels = MatOfPoint2f(); val to = MatOfPoint2f(); val mask = Mat()
        val projected = MatOfPoint2f(); var model: Mat? = null
        try {
            Imgproc.warpPerspective(gray,warped,h,Size(256.0,256.0))
            Imgproc.cornerSubPix(warped,refined,Size(10.0,10.0),Size(-1.0,-1.0),
                TermCriteria(TermCriteria.EPS or TermCriteria.COUNT,30,.01))
            val points = refined.toArray()
            val signed = mutableListOf<Pair<Int,Int>>()
            for (i in points.indices) {
                val p = points[i]; val initial = ideal[i]
                if (!p.x.isFinite() || !p.y.isFinite() || hypot(p.x-initial.x,p.y-initial.y)>13) continue
                fun sample(dx: Double, dy: Double): Double {
                    Imgproc.getRectSubPix(warped,Size(3.0,3.0),org.opencv.core.Point(p.x+dx,p.y+dy),patch)
                    return Core.mean(patch).`val`[0]
                }
                val a=sample(-5.0,-5.0);val b=sample(5.0,-5.0)
                val c=sample(-5.0,5.0);val d=sample(5.0,5.0)
                val differences=listOf(a-b,a-c,d-b,d-c)
                val sign=when { differences.all { it>12 } -> 1; differences.all { it< -12 } -> -1; else -> continue }
                signed += i to sign*(if ((i/7+i%7)%2==0) 1 else -1)
            }
            val majority=if(signed.sumOf { it.second }>=0) 1 else -1
            val good=signed.filter { it.second==majority }.map { it.first }
            if(good.size<20) return reject("checker:${good.size}")
            from.fromArray(*good.map { ideal[it] }.toTypedArray())
            pixels.fromArray(*good.map { points[it] }.toTypedArray())
            Core.perspectiveTransform(pixels,to,inv)
            model=Calib3d.findHomography(from,to,Calib3d.RANSAC,2.0,mask)
            if(model.empty()) return reject("homography")
            val support=ByteArray(good.size);mask.get(0,0,support)
            val indices=good.filterIndexed { i,_ -> support[i].toInt()!=0 }
            if(indices.size<20 || indices.size<good.size*.65 || (0..3).any { q ->
                indices.none { (if(it%7>=3) 1 else 0)+(if(it/7>=3) 2 else 0)==q }
            }) return reject("grid-support:${indices.size}/${good.size}")
            Core.perspectiveTransform(outer,projected,model)
            val corners=projected.toArray().map { Point(it.x,it.y) }
            val result=fit.copy(corners=corners)
            if(!BoardGeometry.inFrame(result,gray.cols(),gray.rows())) return reject("refined-bounds")
            // Refinement cannot repair an arbitrarily distorted or differently indexed proposal.
            val side=fit.corners.indices.sumOf { i ->
                val a=fit.corners[i];val b=fit.corners[(i+1)%4];hypot(a.x-b.x,a.y-b.y)
            }/4
            if(corners.indices.any { hypot(corners[it].x-fit.corners[it].x,corners[it].y-fit.corners[it].y)>side*.20 }) return reject("refinement-motion")
            return result
        } finally {
            listOf(src,outer,h,inv,warped,patch,refined,from,pixels,to,mask,projected).forEach { it.release() }
            model?.release()
        }
    }
}
