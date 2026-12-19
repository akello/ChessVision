package dev.chessvision.app.export

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import dev.chessvision.app.session.*
import dev.chessvision.app.data.GameDatabase
import dev.chessvision.app.data.VideoAnalysisStore
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/** Snapshot is frozen before opening another Activity; all file IO stays off the UI thread. */
object ExportFiles {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private fun collectWorkingCandidates(app:Context,game:SavedGame):List<WorkingPgnCandidate> =
        GameDatabase.open(app).let { db -> try {
            val store=VideoAnalysisStore(db,File(app.cacheDir,"working-export-cache"))
            val clips=game.videos.filter { it.status==VideoStatus.READY && it.fileName==File(it.fileName).name }
            val ongoing=(if(clips.isEmpty()) listOf(File(app.filesDir,"recordings/no-video"))
                else clips.map { File(app.filesDir,"recordings/${it.fileName}") })
                .flatMap { store.exportWorkingCandidates(game,it) }
            val inferred=GameExport.inferredFromPly(game,db.journal().revisions(game.id))
            val applied=if(inferred!=null && game.moves.size>inferred) listOf(WorkingPgnCandidate(
                game.moves.map { it.san },"video-inferred",
                db.videoAnalysis().latest(game.id)?.let { GameHistory.sans(it.proposedMoves).size } ?: 0,0,0)) else emptyList()
            (ongoing+applied)
                .sortedWith(WorkingPgnCandidate.presentationOrder)
                .distinctBy { it.reviewFen to it.sans }
        } finally { db.close() } }

    fun workingCandidates(context:Context,game:SavedGame,
        callback:(Result<List<WorkingPgnCandidate>>)->Unit) {
        val app=context.applicationContext
        worker.execute {
            val result=runCatching {
                collectWorkingCandidates(app,game).let { options ->
                    if(game.moves.isEmpty() || options.any { it.reviewFen==null }) options else options+listOf(
                        WorkingPgnCandidate(game.moves.map { it.san },"saved",0,0,0))
                }
            }
            main.post { callback(result) }
        }
    }
    fun prepare(context: Context, game: SavedGame, format: ExportFormat, callback: (Result<Pair<ExportPayload, File>>) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val result = runCatching {
                dev.chessvision.app.storage.StoragePolicy.cleanTemporary(app)
                val draft:List<String>?=runCatching {
                    if(format==ExportFormat.PGN && game.videos.singleOrNull()?.status==VideoStatus.READY)
                        GameDatabase.open(app).let { db -> try {
                            val clip=game.videos.single()
                            if(clip.fileName!=File(clip.fileName).name) null else
                                VideoAnalysisStore(db).exportDraft(game,File(app.filesDir,"recordings/${clip.fileName}"))
                        } finally { db.close() } } else null
                }.getOrNull()
                val inferredFromPly=if(format==ExportFormat.FEN) null else GameDatabase.open(app).let { db -> try {
                    GameExport.inferredFromPly(game,db.journal().revisions(game.id))
                } finally { db.close() } }
                val payload = if(format==ExportFormat.WORKING_PGN) {
                    GameExport.workingBundle(game,collectWorkingCandidates(app,game),inferredFromPly=inferredFromPly)
                } else if(draft!=null) GameExport.videoDraft(game,draft) else GameExport.create(game,format,inferredFromPly=inferredFromPly)
                val directory = File(app.filesDir, "pending-exports").apply { mkdirs() }
                val file = File(directory, "${game.id}-${UUID.randomUUID()}.txt")
                file.writeText(payload.text, Charsets.UTF_8)
                payload to file
            }
            main.post { callback(result) }
        }
    }
    fun pending(context: Context, name: String?): File? = name?.takeIf { it == File(it).name }
        ?.let { File(context.filesDir, "pending-exports/$it") }?.takeIf { it.isFile }
    fun write(context: Context, source: File, uri: Uri, callback: (Result<Unit>) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val result = runCatching {
                val stream = requireNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "Не удалось открыть файл" }
                stream.use { output -> source.inputStream().use { it.copyTo(output) } }
                Unit
            }
            if (result.isSuccess) source.delete()
            main.post { callback(result) }
        }
    }
}
