package dev.chessvision.app.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.vision.LiteReviewEngine
import dev.chessvision.app.vision.NanoChessQEngine
import java.io.File

/** Primary postgame Lite source: the camera's persisted JPEGs. MP4 decoding is
 * unnecessary when this archive covers the complete clip. All fits are checked
 * afresh; the archived anchor is only a visual reference. */
class ArchiveLiteObservations(private val context:Context,private val liteThreads:Int=1,
    private val timer:AnalysisTimer?=null) {
    fun covers(gameId:String,clipName:String,file:File):Boolean {
        val scan=FrameArchive.scan(context,gameId,clipName)
        if(scan.rows.isEmpty() || scan.limited || scan.droppedByQueue>0 || scan.malformedRows>0) return false
        val duration=MediaMetadataRetriever().use { media ->
            media.setDataSource(file.absolutePath)
            media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } ?: return false
        val rows=scan.rows
        return rows.first().elapsedMs<=2_000 && kotlin.math.abs(duration-rows.last().elapsedMs)<=2_000 &&
            rows.zipWithNext().all { (a,b) -> b.elapsedMs-a.elapsedMs<=3_000 }
    }

    fun read(gameId:String,clipName:String,passId:String,cancelled:()->Boolean,endMs:Long=Long.MAX_VALUE,
        startMs:Long=0, laterFrames:Long=0, sharedGeometry:NanoChessQEngine?=null,
        sampleSpacingMs:Long?=null,progress:(RecoveryFrame)->Unit):VideoFrames.End {
        val scan=FrameArchive.scan(context,gameId,clipName)
        require(scan.malformedRows==0 && scan.droppedIntervals.none { it.first<=endMs && it.last>=startMs })
        val rows=scan.rows.filter { it.elapsedMs in startMs..endMs }
        if(rows.isEmpty()) return VideoFrames.End(-1,false)
        timer?.begin(AnalysisProgress.Stage.SELECT,rows.size.toLong(),startMs)
        val selected=if(sampleSpacingMs==null) select(rows,FrameArchive.anchor(context,gameId,clipName),cancelled)
            else spaced(rows,sampleSpacingMs)
        timer?.media(AnalysisProgress.Stage.JPEG,selected.size.toLong(),laterFrames,startMs)
        android.util.Log.i("ChessVision","ARCHIVE_LITE_SELECTION rows=${rows.size} selected=${selected.size}")
        val chosen=selected.map { rows[it] }
        measure(gameId,clipName,chosen,cancelled,sharedGeometry) { row,index,evidence ->
            progress(evidence.copy(sequence=index+1L,elapsedMs=row.elapsedMs,imageTimestampNs=row.elapsedMs*1_000_000,runId=passId))
        }
        return VideoFrames.End((chosen.lastOrNull()?.elapsedMs ?: -1000L)*1000,endMs==Long.MAX_VALUE)
    }

    /** Only the targeted audit keeps original CameraX sequence and capture time.
     * Video replay above has its own dense sequence and clip-relative clock. */
    internal fun measure(gameId:String,clipName:String,rows:List<FrameArchive.Row>,cancelled:()->Boolean,
        sharedGeometry:NanoChessQEngine?=null,progress:(FrameArchive.Row,Int,RecoveryFrame)->Unit) {
        val geometry=sharedGeometry ?: NanoChessQEngine(context,historical=true)
        try {
            if(sharedGeometry==null) FrameArchive.anchor(context,gameId,clipName)?.let { anchor ->
                BitmapFactory.decodeFile(anchor.image.absolutePath)?.let { image ->
                    try { geometry.seedArchivedAnchor(image,anchor.fit) } finally { image.recycle() }
                }
            }
            LiteReviewEngine(context,liteThreads).use { lite ->
                val evidence=LiteFrameEvidence(lite,"archive-lite")
                for((index,row) in rows.withIndex()) {
                    check(!cancelled()) { "VIDEO_CANCELLED" }
                    val raw=requireNotNull(BitmapFactory.decodeFile(row.file.absolutePath)) { "ARCHIVE_IMAGE_MISSING" }
                    val upright=if(row.rotation==0) raw else Bitmap.createBitmap(raw,0,0,raw.width,raw.height,
                        Matrix().apply { postRotate(row.rotation.toFloat()) },true)
                    try {
                        val fit=geometry.locate(raw,row.rotation)
                        val frame=evidence.read(upright,fit,row.sequence,row.captureElapsedMs ?: row.elapsedMs,
                            row.timestampNs,clipName)
                        progress(row,index,frame)
                    } finally { if(upright!==raw) upright.recycle();raw.recycle() }
                }
            }
        } finally { if(sharedGeometry==null) geometry.close() }
    }

    internal fun select(rows:List<FrameArchive.Row>,anchor:FrameArchive.Companion.Anchor?,
        cancelled:()->Boolean={false}):IntArray {
        if(anchor==null) return everySecond(rows)
        val dimensions=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeFile(anchor.image.absolutePath,dimensions)
        if(dimensions.outWidth<=0 || dimensions.outHeight<=0) return everySecond(rows)
        val elapsed=LongArray(rows.size) { rows[it].elapsedMs }
        val change=DoubleArray(rows.size)
        var previous:IntArray?=null
        for((index,row) in rows.withIndex()) {
            check(!cancelled()) { "VIDEO_CANCELLED" }
            val raw=BitmapFactory.decodeFile(row.file.absolutePath,BitmapFactory.Options().apply { inSampleSize=4 })
                ?: return everySecond(rows)
            val upright=if(row.rotation==0) raw else Bitmap.createBitmap(raw,0,0,raw.width,raw.height,
                Matrix().apply { postRotate(row.rotation.toFloat()) },true)
            try {
                val xs=anchor.fit.corners.map { it.x*upright.width/dimensions.outWidth }
                val ys=anchor.fit.corners.map { it.y*upright.height/dimensions.outHeight }
                val x0=(xs.min()-10.0*upright.width/dimensions.outWidth).toInt().coerceIn(0,upright.width-1)
                val y0=(ys.min()-10.0*upright.height/dimensions.outHeight).toInt().coerceIn(0,upright.height-1)
                val x1=(xs.max()+10.0*upright.width/dimensions.outWidth).toInt().coerceIn(x0+1,upright.width)
                val y1=(ys.max()+10.0*upright.height/dimensions.outHeight).toInt().coerceIn(y0+1,upright.height)
                val crop=Bitmap.createBitmap(upright,x0,y0,x1-x0,y1-y0)
                try {
                    val small=Bitmap.createScaledBitmap(crop,64,64,true)
                    try {
                        val colors=IntArray(64*64);small.getPixels(colors,0,64,0,0,64,64)
                        val gray=IntArray(colors.size) { i ->
                            val c=colors[i]
                            (((c shr 16) and 255)+((c shr 8) and 255)+(c and 255))/3
                        }
                        previous?.let { old -> change[index]=gray.indices.sumOf { kotlin.math.abs(gray[it]-old[it]).toDouble() }/gray.size }
                        previous=gray
                    } finally { if(small!==crop) small.recycle() }
                } finally { crop.recycle() }
            } finally { if(upright!==raw) upright.recycle();raw.recycle() }
            timer?.advance(row.elapsedMs)
        }
        return ArchiveFrameSelector.choose(elapsed,change,minPairMs=VideoHistory.POSTGAME_STABLE_MS,includeSparseFrames=true)
            .takeIf { it.size>=2 } ?: everySecond(rows)
    }

    private fun everySecond(rows:List<FrameArchive.Row>)=spaced(rows,1000)
    private fun spaced(rows:List<FrameArchive.Row>,spacing:Long):IntArray {
        require(spacing>0)
        var last=-spacing
        return rows.indices.filter { index ->
            (rows[index].elapsedMs-last>=spacing || index==rows.lastIndex).also { if(it) last=rows[index].elapsedMs }
        }.toIntArray()
    }
}
