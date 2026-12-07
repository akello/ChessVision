package dev.chessvision.app.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File

/** Sequential decoder: timestamps come from decoded output, never requested seek times.
 * Android MediaCodec/Image documentation checked 2026-12-05 (ADR-033). */
class VideoFrames(private val file: File) {
    data class Sample(val index: Long, val ptsUs: Long, val bitmap: Bitmap, val terminalRegion: Boolean)
    data class End(val ptsUs: Long, val complete: Boolean)
    fun read(stepUs: Long = 250_000, endUs: Long = Long.MAX_VALUE,
        cancelled: () -> Boolean = { false }, stopAfterSample: () -> Boolean = { false },
        startUs:Long=0, denseTerminal:Boolean=true, consume: (Sample) -> Unit): End {
        require(stepUs > 0 && startUs>=0 && endUs>=startUs)
        val extractor=MediaExtractor()
        var decoder: MediaCodec?=null
        try {
            extractor.setDataSource(file.absolutePath)
            val track=(0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
            extractor.selectTrack(track)
            val format=extractor.getTrackFormat(track)
            val rotation=if(format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
            val duration=if(format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else Long.MAX_VALUE
            if(startUs>0) extractor.seekTo(startUs,MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            format.setInteger(MediaFormat.KEY_ROTATION,0)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val codec=MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
            decoder=codec;codec.configure(format,null,null,0);codec.start()
            val info=MediaCodec.BufferInfo()
            var inputEnd=false;var outputEnd=false;var next=startUs;var index=0L;var last=-1L
            while(!outputEnd && !cancelled()) {
                if(!inputEnd) {
                    val id=codec.dequeueInputBuffer(10000)
                    if(id>=0) {
                        val size=extractor.readSampleData(requireNotNull(codec.getInputBuffer(id)),0)
                        if(size<0) { codec.queueInputBuffer(id,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);inputEnd=true }
                        else { codec.queueInputBuffer(id,0,size,extractor.sampleTime,0);extractor.advance() }
                    }
                }
                val id=codec.dequeueOutputBuffer(info,10000)
                if(id>=0) {
                    try {
                        outputEnd=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if(info.size>0) {
                            require(info.presentationTimeUs>last) { "Non-increasing decoded PTS" }
                            last=info.presentationTimeUs
                            if(last>endUs) break
                            val terminal=last>=duration-stepUs
                            if(last>=startUs && (last>=next || (terminal && denseTerminal))) {
                                val decoded=requireNotNull(codec.getOutputImage(id)) { "Decoder has no YUV output image" }
                                val bitmap=decoded.use { image(it,rotation) }
                                try { consume(Sample(++index,last,bitmap,terminal)) } finally { bitmap.recycle() }
                                if(stopAfterSample()) return End(last,false)
                                next=last+stepUs
                            }
                        }
                    } finally { codec.releaseOutputBuffer(id,false) }
                }
            }
            check(!cancelled()) { "VIDEO_CANCELLED" }
            return End(last,outputEnd)
        } finally { decoder?.let { runCatching { it.stop() };it.release() };extractor.release() }
    }

    private fun image(image: Image, rotation: Int): Bitmap {
        val rect=image.cropRect
        val scale=minOf(640.0/rect.width(),640.0/rect.height(),1.0)
        val w=(rect.width()*scale).toInt();val h=(rect.height()*scale).toInt()
        val planes=image.planes
        fun value(plane: Int,x: Int,y: Int): Int {
            val p=planes[plane]
            return p.buffer.get(p.buffer.position()+y*p.rowStride+x*p.pixelStride).toInt() and 255
        }
        val pixels=IntArray(w*h)
        for(y in 0 until h) for(x in 0 until w) {
            val sx=rect.left+(x/scale).toInt();val sy=rect.top+(y/scale).toInt()
            val yy=(value(0,sx,sy)-16).coerceAtLeast(0);val u=value(1,sx/2,sy/2)-128;val v=value(2,sx/2,sy/2)-128
            val r=((298*yy+409*v+128) shr 8).coerceIn(0,255)
            val g=((298*yy-100*u-208*v+128) shr 8).coerceIn(0,255)
            val b=((298*yy+516*u+128) shr 8).coerceIn(0,255)
            pixels[y*w+x]=(255 shl 24) or (r shl 16) or (g shl 8) or b
        }
        val raw=Bitmap.createBitmap(pixels,w,h,Bitmap.Config.ARGB_8888)
        val upright=if(rotation==0) raw else Bitmap.createBitmap(raw,0,0,w,h,Matrix().apply { postRotate(rotation.toFloat()) },true).also { raw.recycle() }
        // Preserve aspect ratio; same neutral canvas as the camera's 4:3 analysis image.
        val out=Bitmap.createBitmap(maxOf(upright.width,(upright.height*.75).toInt()),upright.height,Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(upright,(out.width-upright.width)/2f,0f,null);upright.recycle()
        return out
    }
}
