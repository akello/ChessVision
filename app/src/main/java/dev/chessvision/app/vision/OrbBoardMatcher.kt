package dev.chessvision.app.vision

import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.ORB
import org.opencv.imgproc.Imgproc
import kotlin.math.hypot

/** OpenCV ORB/Hamming mutual ratio matches + RANSAC. Fixed acquisition reference;
 * every recovery uses descriptors of THIS image, never a retained ROI as evidence. */
internal class OrbBoardMatcher(features: Int = 1500, private val spatialGate: Boolean = false) : AutoCloseable {
    private val orb=ORB.create(features,1.2f,8,15,0,2,ORB.HARRIS_SCORE,31,12)
    private val matcher=BFMatcher.create(Core.NORM_HAMMING,false)
    private val referenceKeys=MatOfKeyPoint()
    private val referenceDescriptors=Mat()
    private var anchor: BoardFit?=null
    var diagnostic = "uninitialized"; private set
    fun seed(gray: Mat, fit: BoardFit) {
        val mask=Mat.zeros(gray.rows(),gray.cols(),CvType.CV_8UC1)
        val cx=fit.corners.sumOf { it.x }/4;val cy=fit.corners.sumOf { it.y }/4
        val polygon=MatOfPoint(*fit.corners.map { org.opencv.core.Point(cx+(it.x-cx)*1.25,cy+(it.y-cy)*1.25) }.toTypedArray())
        try {
            Imgproc.fillConvexPoly(mask,polygon,Scalar(255.0))
            orb.detectAndCompute(gray,mask,referenceKeys,referenceDescriptors)
            anchor=fit
        } finally { mask.release();polygon.release() }
    }
    fun match(gray: Mat, historicalTranslation:Boolean=false): BoardFit? {
        fun reject(message: String): BoardFit? { diagnostic=message;return null }
        val fit=anchor ?: return reject("no-anchor")
        if(referenceDescriptors.empty()) return reject("no-reference-descriptors")
        val keys=MatOfKeyPoint();val descriptors=Mat();val empty=Mat()
        val pairs=mutableListOf<MatOfDMatch>();val backward=MatOfDMatch()
        val from=MatOfPoint2f();val to=MatOfPoint2f();val inliers=Mat()
        val corners=MatOfPoint2f(*fit.corners.map { org.opencv.core.Point(it.x,it.y) }.toTypedArray())
        val projected=MatOfPoint2f();var homography:Mat?=null
        try {
            orb.detectAndCompute(gray,empty,keys,descriptors)
            if(descriptors.rows()<2) return reject("no-current-descriptors")
            matcher.knnMatch(referenceDescriptors,descriptors,pairs,2)
            matcher.match(descriptors,referenceDescriptors,backward)
            val reverse=backward.toArray().associate { it.queryIdx to it.trainIdx }
            val a=referenceKeys.toArray();val b=keys.toArray()
            val side=fit.corners.indices.sumOf { i ->
                val p=fit.corners[i];val q=fit.corners[(i+1)%4];hypot(p.x-q.x,p.y-q.y)
            }/4
            val matches=pairs.mapNotNull { pair ->
                val m=pair.toArray()
                m.firstOrNull()?.takeIf {
                    if(m.size!=2 || it.distance>=.70*m[1].distance || reverse[it.trainIdx]!=it.queryIdx) false
                    else {
                        val p=a[it.queryIdx].pt;val q=b[it.trainIdx].pt
                        // A distant repeated square/piece cannot support the permitted small
                        // camera motion. Include a margin for the expanded reference border;
                        // the final four corners still obey the stricter 10% motion limit.
                        !spatialGate || hypot(p.x-q.x,p.y-q.y)<side*.15
                    }
                }
            }
            if(matches.size<24) return reject("matches:${matches.size}")
            from.fromArray(*matches.map { a[it.queryIdx].pt }.toTypedArray())
            to.fromArray(*matches.map { b[it.trainIdx].pt }.toTypedArray())
            homography=Calib3d.findHomography(from,to,Calib3d.RANSAC,2.0,inliers)
            if(homography.empty()) return reject("homography")
            val supported=ByteArray(matches.size);inliers.get(0,0,supported)
            val selected=matches.filterIndexed { i,_ -> supported[i].toInt()!=0 }
            if(selected.size<24 || selected.size<matches.size*.65) return reject("inliers:${selected.size}/${matches.size}")
            if(
                 !threeRegions(selected.map { a[it.queryIdx].pt.let { p->Point(p.x,p.y) } },fit.corners) ||
                !threeRegions(selected.map { b[it.trainIdx].pt.let { p->Point(p.x,p.y) } },fit.corners)) return reject("regions:${selected.size}")
            Core.perspectiveTransform(corners,projected,homography)
            val current=projected.toArray().map { Point(it.x,it.y) }
            if(!VisualBoardTracker.safeMotion(fit.corners,current,gray.cols(),gray.rows())) {
                if(!historicalTranslation || selected.size<40 || selected.size<matches.size*.75 ||
                    !VisualBoardTracker.distributed(selected.map { a[it.queryIdx].pt.let { p->Point(p.x,p.y) } },fit.corners) ||
                    !VisualBoardTracker.distributed(selected.map { b[it.trainIdx].pt.let { p->Point(p.x,p.y) } },current) ||
                    !coherentTranslation(fit.corners,current,side)) return reject("motion")
            }
            // Descriptor agreement alone cannot validate a different object or checker alias.
            val verified=BoardGridVerifier.refine(gray,fit.copy(corners=current)) { diagnostic="grid:$it" } ?: return null
            if(current.indices.any { i -> hypot(current[i].x-verified.corners[i].x,current[i].y-verified.corners[i].y)>side/16 })
                return reject("grid-disagrees")
            // Grid extrapolation from partially covered intersections is noisy near outer
            // corners. Verify agreement, but return the directly matched fixed-reference pose.
            diagnostic="verified:${selected.size}/${matches.size}"
            return fit.copy(corners=current)
        } finally {
            pairs.forEach { it.release() }
            listOf(keys,descriptors,empty,backward,from,to,inliers,corners,projected).forEach { it.release() }
            homography?.release()
        }
    }
    // Descriptors must span three non-collinear board regions. The independent fresh
    // indexed grid additionally verifies ALL FOUR quadrants; LK's four-region rule is unchanged.
    private fun threeRegions(points: List<Point>, corners: List<Point>): Boolean {
        val cx=corners.sumOf { it.x }/4;val cy=corners.sumOf { it.y }/4
        return (0..3).count { q -> points.count {
            (if(it.x>=cx) 1 else 0)+(if(it.y>=cy) 2 else 0)==q
        }>=4 }>=3
    }
    private fun coherentTranslation(before:List<Point>,after:List<Point>,side:Double):Boolean {
        val dx=before.indices.map { after[it].x-before[it].x }
        val dy=before.indices.map { after[it].y-before[it].y }
        val x=dx.average();val y=dy.average()
        return hypot(x,y)<=side*.23 && before.indices.all { hypot(dx[it]-x,dy[it]-y)<side*.045 }
    }
    fun reset() { referenceKeys.release();referenceDescriptors.release();anchor=null }
    override fun close() { reset();orb.clear();matcher.clear() }
}
