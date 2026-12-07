package dev.chessvision.app.video

import android.content.Context
import android.graphics.BitmapFactory
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.NanoChessQEngine

/** Incremental historical inference while CameraX keeps recording.
 * The model and geometry state live only on the recovery worker. No output is
 * fed to the live tracker as a fresh camera image. */
class ArchiveObservations(context: Context, private val gameId:String, private val clipName:String,
    val firstIndex:Int=0) : AutoCloseable {
    data class Progress(val state:String,val processed:Int,val total:Int,
        val lastRow:FrameArchive.Row?=null)
    private val context=context.applicationContext
    private val engine=NanoChessQEngine(this.context)
    private val evidence=NanoFrameEvidence(engine,"archive-nano")
    private val runId="archive:$gameId:$clipName:$firstIndex"
    private var prepass=firstIndex
    private var processed=0
    private var anchorReady=false
    private var archiveAnchorChecked=false
    private var closed=false

    init { require(firstIndex>=0) }

    fun process(maxFrames:Int=8,cancelled:()->Boolean={false},consume:(RecoveryFrame)->Unit):Progress {
        require(maxFrames in 1..32)
        check(!closed)
        val scan=FrameArchive.scan(context,gameId,clipName)
        // Incremental strict proofs use stable index-based source references.
        // A thinned archive is still usable by historical working/video replay,
        // but cannot silently remap those references or hide skipped transitions.
        if(scan.evictedFrames>0) return Progress("ARCHIVE_THINNED",processed,scan.rows.size)
        if(scan.malformedRows>0) return Progress("MALFORMED_ARCHIVE",processed,(scan.rows.size-firstIndex).coerceAtLeast(0))
        val rows=scan.rows
        val total=(rows.size-firstIndex).coerceAtLeast(0)
        if(rows.size<firstIndex+processed) return Progress("ARCHIVE_CHANGED",processed,total)
        if(!anchorReady) {
            if(!archiveAnchorChecked) {
                archiveAnchorChecked=true
                FrameArchive.anchor(context,gameId,clipName)?.let { anchor ->
                    val image=BitmapFactory.decodeFile(anchor.image.absolutePath)
                    if(image!=null) try {
                        anchorReady=engine.seedArchivedAnchor(image,anchor.fit)
                    } finally { image.recycle() }
                }
            }
        }
        if(!anchorReady) {
            var checked=0
            while(prepass<rows.size && checked<maxFrames && !cancelled()) {
                val row=rows[prepass]
                if(row.elapsedMs-rows[firstIndex].elapsedMs>90_000) return Progress("NO_ANCHOR",processed,total)
                val image=BitmapFactory.decodeFile(row.file.absolutePath)
                    ?: return Progress("MALFORMED_ARCHIVE",processed,total)
                try {
                    val observation=engine.classify(image,row.rotation)
                    if(BoardGeometry.goodFit(observation.effectiveFit) && observation.geometrySource=="model-anchor") {
                        anchorReady=true
                    }
                } finally { image.recycle() }
                prepass++;checked++
                if(anchorReady) break
            }
            if(!anchorReady) return Progress(if(cancelled()) "CANCELLED" else "WAITING_FOR_ANCHOR",processed,total)
        }
        var count=0
        while(firstIndex+processed<rows.size && count<maxFrames && !cancelled()) {
            val row=rows[firstIndex+processed]
            val image=BitmapFactory.decodeFile(row.file.absolutePath)
                ?: return Progress("MALFORMED_ARCHIVE",processed,total)
            try {
                consume(evidence.read(image,row.rotation,processed.toLong()+1,row.elapsedMs,
                    row.timestampNs,runId))
            } finally { image.recycle() }
            processed++;count++
        }
        return Progress(if(cancelled()) "CANCELLED" else "READY",processed,total,
            rows.getOrNull(firstIndex+processed-1))
    }

    override fun close() { if(!closed) { closed=true;engine.close() } }
}
