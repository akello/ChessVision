package dev.chessvision.app.video

/** Image-change scheduling only. Stores pixels, never old model probabilities.
 * Dense for movement and 1.5s afterwards; otherwise still samples once per second. */
class VideoSampling {
    private var previous: IntArray?=null
    private var last=-1L
    private var denseUntil=0L
    fun accept(ptsUs: Long, pixels: IntArray): Boolean {
        val old=previous
        if(old==null || old.size!=pixels.size || pixels.indices.sumOf { kotlin.math.abs(pixels[it]-old[it]).toDouble() }/pixels.size>.75)
            denseUntil=ptsUs+1_500_000
        previous=pixels.copyOf()
        val keep=last<0 || ptsUs<=denseUntil || ptsUs-last>=1_000_000
        if(keep) last=ptsUs
        return keep
    }
}
