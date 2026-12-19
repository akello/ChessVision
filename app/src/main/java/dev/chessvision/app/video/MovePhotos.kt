package dev.chessvision.app.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.data.*
import dev.chessvision.app.journal.*
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import java.io.File

internal data class MovePhoto(val clip:String,val ptsUs:Long,val jpeg:FrameArchive.Row?) {
    fun load(context:Context):Bitmap? {
        if(jpeg!=null) {
            val image=BitmapFactory.decodeFile(jpeg.file.absolutePath) ?: return null
            if(jpeg.rotation==0) return image
            return Bitmap.createBitmap(image,0,0,image.width,image.height,
                Matrix().apply { postRotate(jpeg.rotation.toFloat()) },true).also { if(it!==image) image.recycle() }
        }
        var result:Bitmap?=null
        VideoFrames(File(context.filesDir,"recordings/$clip")).read(startUs=ptsUs,endUs=ptsUs,
            stopAfterSample={result!=null}) { sample ->
            if(sample.ptsUs==ptsUs) result=sample.bitmap.copy(Bitmap.Config.ARGB_8888,false)
        }
        return result
    }
}

/** Resolve against this exact variant on demand. An edited prefix, a new
 * video pass or a thinned archive cannot leave stale ply-to-file links. */
internal object MovePhotos {
    fun find(context:Context,game:SavedGame,line:WorkingPgnCandidate,
        checkActive:()->Unit={}):Map<Int,MovePhoto> {
        val db=GameDatabase.open(context)
        try {
            val index=MovePhotoIndex<MovePhoto>(line.reviewFen ?: game.startFen,line.sans)
            val clips=game.videos.filter { it.status==VideoStatus.READY && it.fileName==File(it.fileName).name }
            val passes=db.videoAnalysis().allForGame(game.id)
            for((number,clip) in clips.withIndex()) {
                val name=clip.fileName
                val rows=FrameArchive.scan(context,game.id,name).rows
                val stamps=rows.associateBy { it.timestampNs }
                val offsets=rows.associateBy { it.elapsedMs }
                fun offer(photo:MovePhoto,inputs:List<MeasuredInput>) {
                    val time=(number.toLong() shl 48)+photo.ptsUs
                    for(input in inputs.filter(WorkingHistoryReplay::valid))
                        index.offer(time,photo,requireNotNull(input.probabilities),input.source.contains("lite"),photo.jpeg!=null)
                }
                for(run in db.journal().runs(game.id)) {
                    val end=db.journal().lastFrame(run.id)?.sequence ?: continue
                    var since=1L
                    while(since<=end) {
                        checkActive()
                        val page=db.journal().recoveryPage(run.id,since,end)
                        if(page.isEmpty()) break
                        val reviews=db.journal().reviews(run.id,since,page.last().sequence).associateBy { it.sequence }
                        for(f in page) {
                            if(f.videoFile!=name || f.kind=="STALE_HISTORY") continue
                            val row=stamps[f.imageTimestampNs] ?: continue
                            val photo=MovePhoto(name,row.elapsedMs*1000,row)
                            f.evidence?.let { offer(photo,EvidenceCodec.decode(it)) }
                            reviews[f.sequence]?.let { offer(photo,EvidenceCodec.decode(it.evidence)) }
                        }
                        since=page.last().sequence+1
                    }
                }
                val file=File(context.filesDir,"recordings/$name")
                if(!file.isFile) continue
                val hash by lazy { VideoAnalysisStore.sha256(file) }
                for(pass in passes) {
                    if(pass.fileName!=name || pass.frameCount==0L || pass.fileSize!=file.length() ||
                        pass.state=="RUNNING" || pass.sha256!=hash) continue
                    var since=1L
                    while(since<=pass.frameCount) {
                        checkActive()
                        val page=db.videoAnalysis().frames(pass.id,since)
                        if(page.isEmpty()) break
                        for(f in page) {
                            val inputs=EvidenceCodec.decode(VideoAnalysisStore.unpack(f.evidence))
                            if(inputs.isEmpty()) continue
                            val row=when {
                                inputs.all { it.source.startsWith("archive-") } -> offsets[f.ptsUs/1000] ?: continue
                                inputs.all { it.source.startsWith("video-") } -> null
                                else -> continue
                            }
                            offer(MovePhoto(name,f.ptsUs,row),inputs)
                        }
                        since=page.last().sequence+1
                    }
                }
            }
            return index.resolve()
        } finally { db.close() }
    }

    /** A read-only audit of one complete Lite pass. Candidate moves are only
     * compared AFTER the independent search. This is not authority to write PGN. */
    fun audit(context:Context,game:SavedGame,line:WorkingPgnCandidate,checkActive:()->Unit={}):Int? {
        val clip=game.videos.singleOrNull()?.takeIf { it.status==VideoStatus.READY } ?: return null
        if(File(clip.fileName).name!=clip.fileName) return null
        val file=File(context.filesDir,"recordings/${clip.fileName}")
        if(!file.isFile) return null
        val db=GameDatabase.open(context)
        try {
            val pass=db.videoAnalysis().allForGame(game.id).firstOrNull {
                it.state.endsWith(":DEEP") && ReplayOutcome.completed(it.state) && it.frameCount>0 &&
                    it.error==null && it.fileName==clip.fileName && it.fileSize==file.length() &&
                    it.modifiedMs==file.lastModified() && it.startFen==game.startFen
            } ?: return null
            if(pass.sha256!=VideoAnalysisStore.sha256(file)) return null
            val start=line.reviewFen ?: game.startFen
            val proof=VideoHistory(start,maxMillis=200,minStableMs=VideoHistory.POSTGAME_STABLE_MS)
            var since=1L
            val deadline=System.nanoTime()+6_000_000_000L
            pages@ while(since<=pass.frameCount) {
                val page=db.videoAnalysis().frames(pass.id,since)
                if(page.isEmpty()) return null
                for(row in page) {
                    checkActive()
                    if(System.nanoTime()>=deadline) break@pages
                    if(row.sequence!=since++) return null
                    val inputs=EvidenceCodec.decode(VideoAnalysisStore.unpack(row.evidence))
                    if(inputs.any { it.source!="video-lite" }) return null
                    proof.accept(RecoveryFrame(row.sequence,row.ptsUs/1000,row.ptsUs*1000,inputs,pass.id))
                }
            }
            if(since>pass.frameCount) proof.finish()
            return line.sans.zip(proof.sans).takeWhile { it.first==it.second }.size
        } finally { db.close() }
    }
}
