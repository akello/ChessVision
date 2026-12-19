package dev.chessvision.app.storage

import android.content.Context
import dev.chessvision.app.data.*
import dev.chessvision.app.session.*
import java.io.File
import java.nio.file.Files
import org.json.JSONArray

enum class DeleteMode { MEDIA, ALL }
data class GameSpace(val id:String,val createdAtMs:Long,val plies:Int,val video:Long,val images:Long,val records:Long) {
    val total get()=video+images+records
}
data class StorageSnapshot(val privateBytes:Long,val installBytes:Long,val cacheBytes:Long,val databaseBytes:Long,
    val freeBytes:Long,val games:List<GameSpace>,val limits:StoragePolicy.Limits) {
    val total get()=privateBytes+installBytes
}

/** IO only; caller must drain camera/recovery writers before deleting. */
class GameStorage(private val context:Context,private val db:GameDatabase) {
    private val root get()=context.filesDir
    private fun gameId(id:String):String { require(id.matches(Regex("[a-zA-Z0-9-]+")));return id }
    private fun child(relative:String):File {
        require(relative.split('/').none { it.isBlank() || it=="." || it==".." })
        val file=if(relative.startsWith("cache-working/")) {
            val name=relative.removePrefix("cache-working/");require(name==File(name).name)
            return File(context.cacheDir,"working-export-cache/$name").also {
                require(it.canonicalPath.startsWith(context.cacheDir.canonicalPath+File.separator))
                require(!Files.isSymbolicLink(it.toPath()))
            }
        } else File(root,relative)
        require(file.canonicalPath.startsWith(root.canonicalPath+File.separator))
        require(!Files.isSymbolicLink(file.toPath()))
        return file
    }
    fun snapshot():StorageSnapshot {
        val games=RoomGameRepository(db).all().map { g ->
            val videos=g.videos.sumOf { child("recordings/${it.fileName}").length() }
            val records=db.journal().bytes(g.id)+db.videoAnalysis().bytes(g.id)+
                (db.working().get(g.id)?.frontier?.size ?: 0)+
                (db.storage().variants(g.id)?.candidates?.toByteArray()?.size ?: 0)+
                g.moves.sumOf { it.san.toByteArray().size.toLong()+16 }+
                child("analysis-logs/${gameId(g.id)}.tsv").length()
            GameSpace(g.id,g.createdAtMs,g.moves.size,videos,size(child("frame-archives/${gameId(g.id)}")),records)
        }
        val info=context.applicationInfo
        val apk=(listOf(info.sourceDir)+info.splitSourceDirs.orEmpty()).distinct().sumOf { File(it).length() }
        val caches=size(context.cacheDir)+size(File(root,"working-export-cache"))+size(File(root,"pending-exports"))
        return StorageSnapshot(size(File(info.dataDir)),apk+size(File(info.nativeLibraryDir)),caches,
            size(context.getDatabasePath("chessvision.db").parentFile!!),root.usableSpace,games,StoragePolicy.read(context))
    }
    fun delete(id:String,mode:DeleteMode) {
        gameId(id)
        val game=requireNotNull(RoomGameRepository(db).get(id)) { "Партия уже удалена" }
        require(game.status!=SessionStatus.ACTIVE && game.videos.none { it.status==VideoStatus.RECORDING }) { "Сначала остановите запись" }
        check(dev.chessvision.app.camera.FrameArchive.awaitForGame(id)) { "Сохраняются последние кадры; повторите удаление через несколько секунд" }
        val others=RoomGameRepository(db).all().filter { it.id!=id }.flatMap { it.videos }.map { it.fileName }.toSet()
        require(game.videos.none { it.fileName in others }) { "Видео связано с другой партией" }
        val paths=game.videos.map { clip ->
            require(clip.fileName==File(clip.fileName).name);"recordings/${clip.fileName}"
        }.toMutableList()
        paths+="frame-archives/$id"
        if(mode==DeleteMode.ALL) {
            paths+="analysis-logs/$id.tsv"
            val passIds=db.videoAnalysis().allForGame(id).map { it.id }
            File(root,"working-export-cache").listFiles()?.filter { f -> passIds.any { f.name.startsWith("v1-$it-") } }
                ?.forEach { paths+="working-export-cache/${it.name}" }
            File(context.cacheDir,"working-export-cache").listFiles()?.filter { f -> passIds.any { f.name.startsWith("v1-$it-") } }
                ?.forEach { paths+="cache-working/${it.name}" }
            File(root,"pending-exports").listFiles()?.filter { it.name.startsWith("$id-") }
                ?.forEach { paths+="pending-exports/${it.name}" }
        }
        paths.forEach(::child)
        // Freeze every available working protocol BEFORE any media is removed.
        val store=VideoAnalysisStore(db,File(context.cacheDir,"working-export-cache"))
        val variants=if(mode==DeleteMode.MEDIA) (game.videos.map { child("recordings/${it.fileName}") }
            .ifEmpty { listOf(File(root,"recordings/no-video")) }.flatMap { store.exportWorkingCandidates(game,it) })
            .distinctBy { it.reviewFen to it.sans } else emptyList()
        db.runInTransaction {
            check(RoomGameRepository(db).get(id)==game) { "Партия изменилась" }
            if(mode==DeleteMode.MEDIA) db.storage().variants(SavedWorkingVariantsRow(id,game.startFen,
                game.moves.joinToString(" ") { it.san },db.journal().revisionCount(id),PreservedWorking.encode(variants)))
            db.storage().pending(StorageDeletionRow(id,mode.name,JSONArray(paths).toString()))
        }
        finishPendingDeletes()
    }
    /** Retry a durable intent after a crash. Files first, metadata last; snapshots already exist. */
    fun finishPendingDeletes() {
        for(task in db.storage().pending()) {
            val game=RoomGameRepository(db).get(task.gameId)
            check(game?.status!=SessionStatus.ACTIVE && game?.videos?.none { it.status==VideoStatus.RECORDING }!=false)
            val paths=JSONArray(task.paths)
            for(i in 0 until paths.length()) {
                val file=child(paths.getString(i))
                check(!file.exists() || file.deleteRecursively()) { "Не удалось удалить ${file.name}; повторите очистку" }
            }
            db.runInTransaction {
                if(task.mode==DeleteMode.ALL.name) {
                    db.storage().clearSelection(task.gameId);db.storage().deleteGame(task.gameId)
                } else db.storage().markMediaDeleted(task.gameId)
                db.storage().clearPending(task.gameId)
            }
            if(task.mode==DeleteMode.ALL.name) context.getSharedPreferences("postgame-analysis-control",0).edit().remove(task.gameId).commit()
        }
        // SQLite may keep freed pages for reuse. Reclaim when there are no writers;
        // insufficient temporary disk space must not turn a completed deletion into failure.
        runCatching { db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
            db.openHelper.writableDatabase.execSQL("VACUUM") }
    }
    companion object {
        fun size(file:File):Long {
            if(Files.isSymbolicLink(file.toPath())) return 0
            return if(file.isFile) file.length() else file.listFiles()?.sumOf(::size) ?: 0
        }
    }
}
