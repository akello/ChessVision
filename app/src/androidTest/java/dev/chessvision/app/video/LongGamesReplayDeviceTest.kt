package dev.chessvision.app.video

import android.media.MediaMetadataRetriever
import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.data.*
import dev.chessvision.app.session.*
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Opt-in read/replay audit. All mutations go to a disposable DB copy. */
class LongGamesReplayDeviceTest {
    @Test fun replayMultiClipJournalWithoutAssumingContiguousVideo() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("auditMultiClips")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="multi-audit-${UUID.randomUUID()}.db"
        val original=context.getDatabasePath("chessvision.db")
        original.copyTo(context.getDatabasePath(name))
        File(original.path+"-wal").takeIf { it.isFile }?.copyTo(File(context.getDatabasePath(name).path+"-wal"))
        val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        val folder=File(context.filesDir,"long-games-audit").apply { mkdirs() }
        val report=JSONObject().put("method","multi-clip journal diagnostic; no DB mutation")
        try {
            val game=requireNotNull(RoomGameRepository(db).get("4a121e48-ff08-48e3-b14e-2a05ae06460a"))
            val rows=db.journal().runs(game.id).flatMap { run ->
                val result=mutableListOf<JournalFrameRow>();var since=1L
                val end=db.journal().lastFrame(run.id)?.sequence ?: 0L
                while(since<=end) { val page=db.journal().recoveryPage(run.id,since,end);check(page.isNotEmpty());result+=page;since=page.last().sequence+1 }
                result
            }.sortedBy { it.wallMs }
            val reducer=dev.chessvision.app.recovery.WorkingHistoryReplay(game.startFen)
            val started=SystemClock.elapsedRealtime()
            for(row in rows) {
                check(SystemClock.elapsedRealtime()-started<240_000) { "MULTI_REPLAY_TIME_LIMIT" }
                val prefix=GameHistory.sans(row.anchorMoves)
                check(prefix==game.moves.take(prefix.size).map { it.san }) { "OLDER_MANUAL_REVISION_BOUNDARY" }
                reducer.accept(dev.chessvision.app.recovery.WorkingHistoryReplay.Frame(row.wallMs-rows.first().wallMs,
                    if(row.kind=="STALE_HISTORY") emptyList() else row.evidence?.let(dev.chessvision.app.journal.EvidenceCodec::decode).orEmpty(),row.selectedInput,prefix))
            }
            val sans=reducer.best()
            report.put("id",game.id).put("frames",rows.size).put("clips",game.videos.size).put("plies",sans.size)
                .put("sans",sans.joinToString(" ")).put("elapsedMs",SystemClock.elapsedRealtime()-started).put("rollbacks",reducer.rollbacks)
            File(folder,"multiclip-working.pgn").writeText(GameExport.workingBundle(game,listOf(WorkingPgnCandidate(sans,"live",0,reducer.alternatives(),0))).text)
        } catch(e:Exception) { report.put("error",e.toString()) }
        finally { db.close();context.deleteDatabase(name);File(folder,"multiclip.json").writeText(report.toString(2)) }
    }

    @Test fun inventoryAndReplaySavedLongGames() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("auditLongGames")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val folder=File(context.filesDir,"long-games-audit").apply { mkdirs() }
        val original=context.getDatabasePath("chessvision.db")
        val name="long-games-${UUID.randomUUID()}.db"
        original.copyTo(context.getDatabasePath(name))
        File(original.path+"-wal").takeIf { it.isFile }?.copyTo(File(context.getDatabasePath(name).path+"-wal"))
        val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
        try {
            val repo=RoomGameRepository(db)
            val games=repo.all()
            val inventory=JSONArray()
            for(game in games) for(clip in game.videos) {
                val file=File(context.filesDir,"recordings/${clip.fileName}")
                val duration=runCatching { MediaMetadataRetriever().use { m -> m.setDataSource(file.path)
                    requireNotNull(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong() } }.getOrDefault(-1)
                val scan=FrameArchive.scan(context,game.id,clip.fileName)
                inventory.put(JSONObject().put("id",game.id).put("createdMs",game.createdAtMs).put("clip",clip.fileName)
                    .put("durationMs",duration).put("bytes",file.length()).put("clips",game.videos.size)
                    .put("confirmed",game.moves.size).put("working",db.working().summary(game.id)?.bestSans.orEmpty())
                    .put("jpegCount",scan.rows.size).put("jpegThroughMs",scan.rows.lastOrNull()?.elapsedMs ?: -1)
                    .put("jpegBytes",scan.rows.sumOf { it.file.length() }).put("limited",scan.limited)
                    .put("journalFrames",db.journal().count(game.id)).put("videoPasses",db.videoAnalysis().allForGame(game.id).size))
            }
            File(folder,"inventory.json").writeText(inventory.toString(2))
            if(args.getString("inventoryOnly")=="true") return
            val results=JSONArray()
            val requested=args.getString("gameId")
            val limit=args.getString("maxSeconds")?.toLongOrNull() ?: 240
            for(i in 0 until inventory.length()) {
                val info=inventory.getJSONObject(i)
                if(info.getInt("clips")!=1 || (requested==null && info.getLong("durationMs")<600_000) ||
                    (requested!=null && info.getString("id")!=requested)) continue
                val game=requireNotNull(repo.get(info.getString("id")))
                val started=SystemClock.elapsedRealtime()
                val entry=JSONObject().put("id",game.id).put("durationMs",info.getLong("durationMs"))
                File(folder,"progress.json").writeText(entry.put("phase","replay").toString())
                runCatching {
                    val basis=HistoryBasis.of(game);val revisions=db.journal().revisionCount(game.id)
                    val result=WorkingPostGameRecovery(context,db).analyze(game,
                        cancelled={SystemClock.elapsedRealtime()-started>limit*1000},measureMissing=false) { pts,plies ->
                        File(folder,"progress.json").writeText(JSONObject().put("id",game.id).put("ptsMs",pts)
                            .put("plies",plies).put("elapsedMs",SystemClock.elapsedRealtime()-started).toString())
                    }
                    check(result.saved && basis==HistoryBasis.of(requireNotNull(repo.get(game.id))))
                    check(revisions==db.journal().revisionCount(game.id))
                    val fen=GameHistory.replay(game.startFen,result.sans.joinToString(" ")).fen
                    entry.put("status","WORKING").put("sans",result.sans.joinToString(" ")).put("plies",result.sans.size)
                        .put("fen",fen).put("rollbacks",result.rollbacks)
                    val candidate=WorkingPgnCandidate(result.sans,"replay",0,0,info.getLong("durationMs"))
                    File(folder,"${game.id}.pgn").writeText(GameExport.workingBundle(game,listOf(candidate)).text)
                    if(game.id=="041e3a23-40fb-4e6a-ac5c-44401334009c") {
                        val expected=InstrumentationRegistry.getInstrumentation().context.assets.open("rollback/latest-expected.san")
                            .bufferedReader().use { it.readText().trim().split(" ") }
                        entry.put("expectedMatches",result.sans==expected)
                    }
                }.onFailure { entry.put("status","ERROR").put("error",it.toString()) }
                entry.put("elapsedMs",SystemClock.elapsedRealtime()-started)
                results.put(entry);File(folder,"results.json").writeText(results.toString(2))
            }
        } finally { db.close();context.deleteDatabase(name) }
    }
}
