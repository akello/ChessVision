package dev.chessvision.app.vision

import android.graphics.Bitmap
import android.os.SystemClock
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video
import kotlin.math.hypot

/** Standard OpenCV LK forward/backward matching + RANSAC homography.
 * See third_party/opencv/README.md. Matches a fixed reference with LK, then ORB + fresh checker-grid verification.
 * Does not retain piece probabilities or move candidates.
 */
class VisualBoardTracker(historical:Boolean=false) : AutoCloseable {
    init { check(OpenCVLoader.initLocal()) { "Cannot initialize bundled OpenCV" } }
    private val recent=if(historical) OrbBoardMatcher(features=3000) else null
    private var supportedFrames=0
    // Only direct matches against the fixed anchor may seed the backup.
    private fun remember(gray:Mat,fit:BoardFit) {
        if(recent!=null && supportedFrames++%12==0)
            BoardGridVerifier.refine(gray,fit)?.let { recent.seed(gray,it) }
    }
    private var reference: Mat? = null
    private var features: MatOfPoint2f? = null
    private var anchor: BoardFit? = null
    private var lastSupported = 0L
    private val orbMatcher = OrbBoardMatcher()
    // Sparse late positions need more static grid/border features. Do not perturb an
    // already validated pose by changing the descriptor population on every frame.
    private val sparseOrbMatcher = OrbBoardMatcher(features = 3000, spatialGate = true)
    var diagnostic = "uninitialized"
        private set
    var source = "lost"
        private set

    fun resolve(upright: Bitmap, detected: BoardFit?, nowMs: Long = SystemClock.elapsedRealtime()): BoardFit? {
        diagnostic = "no-reference"
        val rgba = Mat()
        val gray = Mat()
        try {
            Utils.bitmapToMat(upright, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            if (reference?.let { it.cols() != gray.cols() || it.rows() != gray.rows() } == true) reset()
            if (reference != null) {
                val tracked = track(gray)
                if (tracked != null) {
                    lastSupported = nowMs
                    source = "optical-flow"
                    remember(gray,tracked)
                    diagnostic = "tracked"
                    return tracked
                }
                val recovered = orbMatcher.match(gray) ?: sparseOrbMatcher.match(gray)
                if (recovered != null) {
                    lastSupported = nowMs
                    source = "orb-grid"
                    remember(gray,recovered)
                    diagnostic = "orb-grid-verified"
                    return recovered
                }
                recent?.match(gray,historicalTranslation=true)?.let {
                    lastSupported=nowMs
                    source="historical-orb-grid"
                    return it
                }
                diagnostic += "|orb:${orbMatcher.diagnostic}|sparse-orb:${sparseOrbMatcher.diagnostic}"
                source = "lost"
                if (nowMs - lastSupported <= AutoCrop.LOST_MS) return null
                // Keep the reference as a matching target after occlusion. It cannot supply a
                // crop unless track(gray) validates THIS frame. A good new model detection may
                // replace it after the grace period; weak detections must not destroy recovery.
            }
            if (!BoardGeometry.inFrame(detected, gray.cols(), gray.rows())) { diagnostic += "|model-fit-or-bounds"; return null }
            val verified = BoardGridVerifier.refine(gray, detected!!)
                ?: run { diagnostic = "model-grid-rejected"; return null }
            if (!seed(gray, verified)) { diagnostic = "model-features"; return null }
            lastSupported = nowMs
            source = "model-anchor"
            orbMatcher.seed(gray, verified)
            sparseOrbMatcher.seed(gray, verified)
            recent?.seed(gray,verified)
            diagnostic = "model-grid-verified"
            return verified
        } finally { rgba.release(); gray.release() }
    }

    private fun seed(gray: Mat, fit: BoardFit): Boolean {
        val mask = Mat.zeros(gray.rows(), gray.cols(), CvType.CV_8UC1)
        val polygon = MatOfPoint(*fit.corners.map { org.opencv.core.Point(it.x, it.y) }.toTypedArray())
        val points = MatOfPoint()
        try {
            Imgproc.fillConvexPoly(mask, polygon, Scalar(255.0))
            Imgproc.goodFeaturesToTrack(gray, points, 240, 0.01, 8.0, mask, 7)
            val found = points.toArray()
            if (found.size < 24 || !distributed(found.map { Point(it.x, it.y) }, fit.corners)) return false
            reference?.release()
            features?.release()
            reference = gray.clone()
            features = MatOfPoint2f(*found)
            anchor = fit
            return true
        } finally { mask.release(); polygon.release(); points.release() }
    }

    private fun track(gray: Mat): BoardFit? {
        val ref = reference ?: return null
        val original = features ?: return null
        val fit = anchor ?: return null
        val forward = MatOfPoint2f()
        val backward = MatOfPoint2f()
        val status = MatOfByte()
        val backStatus = MatOfByte()
        val errors = MatOfFloat()
        val backErrors = MatOfFloat()
        val from = MatOfPoint2f()
        val to = MatOfPoint2f()
        val inlierMask = Mat()
        var homography: Mat? = null
        val corners = MatOfPoint2f(*fit.corners.map { org.opencv.core.Point(it.x, it.y) }.toTypedArray())
        val transformed = MatOfPoint2f()
        try {
            Video.calcOpticalFlowPyrLK(ref, gray, original, forward, status, errors)
            Video.calcOpticalFlowPyrLK(gray, ref, forward, backward, backStatus, backErrors)
            val p0 = original.toArray(); val p1 = forward.toArray(); val back = backward.toArray()
            val ok = status.toArray(); val backOk = backStatus.toArray(); val err = errors.toArray()
            val indices = p0.indices.filter { i ->
                ok[i].toInt() != 0 && backOk[i].toInt() != 0 && err[i] < 15 &&
                    hypot(p0[i].x - back[i].x, p0[i].y - back[i].y) < 1.0 &&
                    p1[i].x in 0.0..(gray.cols() - 1.0) && p1[i].y in 0.0..(gray.rows() - 1.0)
            }
            if (indices.size < 24 || indices.size < p0.size * 0.65) { diagnostic = "lk-support:${indices.size}/${p0.size}"; return null }
            from.fromArray(*indices.map { p0[it] }.toTypedArray())
            to.fromArray(*indices.map { p1[it] }.toTypedArray())
            homography = Calib3d.findHomography(from, to, Calib3d.RANSAC, 2.0, inlierMask)
            if (homography.empty()) { diagnostic = "homography-empty"; return null }
            val inliers = ByteArray(indices.size)
            inlierMask.get(0, 0, inliers)
            val supported = indices.filterIndexed { i, _ -> inliers[i].toInt() != 0 }
            if (supported.size < 24 || supported.size < p0.size * 0.65 ||
                !distributed(supported.map { Point(p0[it].x, p0[it].y) }, fit.corners)) { diagnostic = "ransac-support:${supported.size}/${p0.size}"; return null }
            Core.perspectiveTransform(corners, transformed, homography)
            val current = transformed.toArray().map { Point(it.x, it.y) }
            if (!safeMotion(fit.corners, current, gray.cols(), gray.rows())) { diagnostic = "motion-or-bounds"; return null }
            // sigma/inliers describe anchor acquisition, NOT optical-flow confidence.
            return fit.copy(corners = current)
        } finally {
            listOf(forward, backward, status, backStatus, errors, backErrors, from, to,
                inlierMask, corners, transformed).forEach { it.release() }
            homography?.release()
        }
    }

    private fun reset() {
        reference?.release(); features?.release()
        reference = null; features = null; anchor = null; source = "lost"
        orbMatcher.reset()
        sparseOrbMatcher.reset()
        recent?.reset()
        supportedFrames=0
    }
    override fun close() { reset(); orbMatcher.close(); sparseOrbMatcher.close(); recent?.close() }

    companion object {
        // All four board quadrants must contribute; a moving hand/one piece cannot define the plane.
        internal fun distributed(points: List<Point>, corners: List<Point>): Boolean {
            val cx = corners.sumOf { it.x } / 4
            val cy = corners.sumOf { it.y } / 4
            return (0..3).all { quadrant -> points.count {
                (if (it.x >= cx) 1 else 0) + (if (it.y >= cy) 2 else 0) == quadrant
            } >= 4 }
        }

        internal fun safeMotion(before: List<Point>, after: List<Point>, width: Int, height: Int): Boolean {
            if (after.size != 4 || after.any { !it.x.isFinite() || !it.y.isFinite() ||
                    it.x !in 0.0..(width-1.0) || it.y !in 0.0..(height-1.0) } ||
                !BoardGeometry.convex(after)) return false
            val side = before.indices.sumOf { i ->
                hypot(before[i].x - before[(i + 1) % 4].x, before[i].y - before[(i + 1) % 4].y)
            } / 4
            // Large motion/rotation needs model reacquisition; avoid periodic checkerboard aliases.
            return side > 32 && before.indices.all { i ->
                hypot(before[i].x - after[i].x, before[i].y - after[i].y) < side * 0.10
            }
        }
    }
}
