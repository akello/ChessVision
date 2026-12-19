package dev.chessvision.app.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.recovery.*
import dev.chessvision.app.vision.*

/** One clip, one background worker. A delayed working hypothesis only. */
internal class WorkingArchiveLite(context:Context, startFen:String):AutoCloseable {
    private val geometry=NanoChessQEngine(context,historical=true)
    private val lite=try { LiteReviewEngine(context,2) } catch(e:Exception) { geometry.close();throw e }
    private val search=VideoLineSearch.Incremental(startFen)
    private var nextMs=1000L
    private var seeded=false
    var measuredThrough=-1L
        private set

    fun advance(rows:List<FrameArchive.Row>,anchor:FrameArchive.Companion.Anchor?,
        limit:Int=4,window:LiteSampling.Window?=null,cancelled:()->Boolean={false},trace:(Long,FloatArray)->Unit={_,_->}):VideoLineSearch.Choice? {
        if(!seeded && anchor!=null) BitmapFactory.decodeFile(anchor.image.absolutePath)?.let {
            try { seeded=geometry.seedArchivedAnchor(it,anchor.fit) } finally { it.recycle() }
        }
        var count=0
        var result:VideoLineSearch.Choice?=null
        for(row in rows) {
            if(row.elapsedMs<nextMs) continue
            if(cancelled() || count>=limit || (window!=null && row.elapsedMs>window.through)) break
            // Work on capture time rather than indices, which change on thinning.
            val target=(row.elapsedMs-1000)/2000*2000+1000
            nextMs=target+2000
            if(window!=null && !window.includes(target)) continue
            count++
            val raw=BitmapFactory.decodeFile(row.file.absolutePath) ?: continue
            try {
                val image=if(row.rotation==0) raw else Bitmap.createBitmap(raw,0,0,raw.width,raw.height,
                    Matrix().apply { postRotate(row.rotation.toFloat()) },true)
                try {
                    val observation=geometry.locate(image,0)
                    if(!BoardGeometry.goodFit(observation.effectiveFit) || cancelled()) continue
                    seeded=true
                    val p=lite.classify(image)
                    trace(row.elapsedMs,p)
                    val choice=search.offer(row.elapsedMs,p)
                    if(choice!=null && choice.lastCost<=1.25) {
                        result=choice
                        measuredThrough=row.elapsedMs
                    }
                } finally { if(image!==raw) image.recycle() }
            } finally { raw.recycle() }
        }
        return result
    }

    override fun close() { try { lite.close() } finally { geometry.close() } }
}
