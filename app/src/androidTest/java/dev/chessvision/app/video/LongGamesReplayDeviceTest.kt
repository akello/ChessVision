package dev.chessvision.app.video

import android.media.MediaMetadataRetriever
import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.data.*
import dev.chessvision.app.session.*
import dev.chessvision.app.recovery.ObservedPrefix
import dev.chessvision.app.recovery.RecoveryFrame
import dev.chessvision.app.recovery.WorkingObservationGate
import java.io.File
import java.io.DataOutputStream
import java.io.DataInputStream
import dev.chessvision.app.journal.EvidenceCodec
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

    /** Diagnostic only. Compare a bounded, independently sampled Lite window
     * against the actual prefix audit. No game or journal writes, no input SAN. */
    @Test fun sampleDisputedWindows() {
        val spec=InstrumentationRegistry.getArguments().getString("sampleWindows")
        assumeTrue(spec!=null)
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=GameDatabase.open(context)
        val threads=dev.chessvision.app.vision.LiteReviewEngine.postGameThreads
        val folder=File(context.filesDir,"long-games-audit").apply { mkdirs() }
        try {
            for(part in requireNotNull(spec).split(",")) {
                val (id,from,through,step)=part.split(":")
                val start=from.toLong()
                val end=through.toLong()
                val stride=step.toLong()
                require(start>=0 && end-start in 1000L..30000L && stride in 500L..3000L)
                val game=requireNotNull(RoomGameRepository(db).get(id))
                val issue=db.journal().pendingIssues(id).single()
                val clip=game.videos.single().fileName
                val scan=FrameArchive.scan(context,id,clip)
                check(scan.malformedRows==0)
                val frames=mutableListOf<RecoveryFrame>()
                val started=SystemClock.elapsedRealtime()
                val times=JSONArray()
                val rows=scan.rows.filter { it.elapsedMs in start..end }
                val file=File(folder,"window-$id.json")
                val data=JSONObject().put("id",id).put("anchor",issue.anchorMoves)
                    .put("source",if(rows.isEmpty()) "MP4" else "JPEG").put("frames",times)
                fun observe(t:Long,f:RecoveryFrame) {
                    val entry=JSONObject().put("ms",t).put("seq",f.sequence)
                    val maps=JSONArray()
                    for(input in f.inputs) input.probabilities?.let { maps.put(WorkingObservationGate.colors(it)) }
                    entry.put("maps",maps)
                    times.put(entry)
                    frames+=f.copy(sequence=frames.size+1L)
                    file.writeText(data.toString())
                }
                if(rows.isEmpty()) {
                    VideoLiteObservations(context,threads).read(File(context.filesDir,"recordings/$clip"),
                        id,startUs=start*1000,endUs=end*1000,sampleStepUs=stride*1000,
                        denseTerminal=false) { frame -> observe(frame.elapsedMs,frame) }
                } else {
                    val samples=mutableListOf<FrameArchive.Row>()
                    for(row in rows) if(samples.isEmpty() || row.elapsedMs-samples.last().elapsedMs>=stride) samples+=row
                    ArchiveLiteObservations(context,threads).measure(id,clip,samples,{false}) { row,_,frame ->
                        observe(row.elapsedMs,frame)
                    }
                }
                val evidence=ObservedPrefix.checkWindow(issue.anchorFen,frames.asSequence(),1)
                data.put("proof",evidence.toString()).put("elapsedMs",SystemClock.elapsedRealtime()-started)
                file.writeText(data.toString())
            }
        } finally { db.close() }
    }

    /** Opt-in test fixture for repeating the exact same device measurements
     * while testing different reducers. No position labels or SAN in the file. */
    @Test fun measureAutomaticPrefixWindows() {
        val ids=InstrumentationRegistry.getArguments().getString("measurePrefixGames")
        assumeTrue(ids!=null)
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=GameDatabase.open(context)
        try {
            val dao=db.journal()
            for(id in requireNotNull(ids).split(",")) {
                val game=requireNotNull(RoomGameRepository(db).get(id))
                val issue=dao.pendingIssues(id).single()
                val run=dao.runs(id).single()
                val clip=game.videos.single().fileName
                val audit=PausedPrefixAudit(HistoryBasis.of(game),dao.revisionCount(id),issue,run,run.frameCount,clip)
                // Capture the actual plan after the full journal and JPEG
                // checks, including a reply not yet eligible for export.
                var selected:PrefixMedia?=null
                audit.examine(db,context,measure={ plan -> selected=plan;emptyList() })
                val plan=requireNotNull(selected)
                val log=File(context.cacheDir,"prefix-$id.log")
                val started=SystemClock.elapsedRealtime()
                val hash=VideoAnalysisStore.sha256(File(context.filesDir,"recordings/$clip"))
                log.writeText("$plan\n")
                val frames=plan.read(context,{false}) {
                    log.appendText("${it.sequence} ${it.elapsedMs} ${it.inputs.firstOrNull()?.source}\n")
                }
                writeWindow(File(context.cacheDir,"prefix-$id.bin"),plan,hash,audit,frames)
                log.appendText("done ${SystemClock.elapsedRealtime()-started}\n")
            }
        } finally { db.close() }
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
            val compare=args.getString("comparePrefixes")=="true"
            val limit=args.getString("maxSeconds")?.toLongOrNull() ?: 240
            for(i in 0 until inventory.length()) {
                val info=inventory.getJSONObject(i)
                if(info.getInt("clips")!=1 || (requested==null && info.getLong("durationMs")<(if(compare) 1_200_001L else 600_000L)) ||
                    (requested!=null && info.getString("id")!=requested)) continue
                val game=requireNotNull(repo.get(info.getString("id")))
                val started=SystemClock.elapsedRealtime()
                val entry=JSONObject().put("id",game.id).put("durationMs",info.getLong("durationMs"))
                File(folder,"progress.json").writeText(entry.put("phase","replay").toString())
                runCatching {
                    val basis=HistoryBasis.of(game);val revisions=db.journal().revisionCount(game.id)
                    val measurements=mutableListOf<RecoveryFrame>()
                    var commit:(()->Unit)?=null
                    if(compare) {
                        val issue=db.journal().pendingIssues(game.id).single()
                        val run=db.journal().runs(game.id).single()
                        check(issue.reason=="CONFLICT" && issue.runId==run.id && !run.limited)
                        val eligible=PausedPrefixAudit.capture(db,game)
                        // Read-only diagnostic of the evidence even for games
                        // locked by FINISH/result. No replay result is applied.
                        val audit=eligible ?: PausedPrefixAudit(basis,revisions,issue,run,
                            requireNotNull(db.journal().lastFrame(run.id)).sequence,game.videos.single().fileName)
                        val jpeg=JSONArray()
                        val journal=audit.examine(db)
                        var firstWindow=true
                        val measure:((PrefixMedia)->List<RecoveryFrame>)?=if(args.getString("frozenPrefix")=="true")
                            { plan -> if(firstWindow) readWindow(context,plan,audit).also { firstWindow=false } else plan.read(context,{false}) } else null
                        val proof=audit.examine(db,context,{ ms,_ -> jpeg.put(ms) },
                            onMedia={ _,frames -> measurements.addAll(frames) },measure=measure)
                        if(measure!=null) check(measurements.isNotEmpty()) { "Missing recorded window" }
                        if(eligible!=null && proof!=null) commit={
                            check(eligible.apply(db,proof,System.currentTimeMillis()))
                            check(!eligible.apply(db,proof,System.currentTimeMillis()))
                            val updated=requireNotNull(repo.get(game.id))
                            check(GameExport.verifiedPrefixCount(updated)==updated.moves.size)
                            entry.put("committedOnCopy",updated.moves.size)
                            File(folder,"verified-${game.id}.pgn").writeText(GameExport.create(updated,ExportFormat.PGN).text)
                        }
                        entry.put("media",measurements.size).put("video",measurements.count { f ->
                            f.inputs.any { it.source=="video-lite" }
                        })
                        val anchor=GameHistory.sans(issue.anchorMoves)
                        fun line(x:ObservedPrefix.Proof?) =
                            if(x==null) basis.sans else anchor+x.moves.map { it.san }
                        GameHistory.replay(game.startFen,line(proof).joinToString(" "))
                        entry.put("automatic",eligible!=null).put("before",GameExport.verifiedPrefixCount(game))
                            .put("journal",line(journal).joinToString(" ")).put("verified",line(proof).joinToString(" "))
                            .put("proof",proof.toString()).put("jpegMs",jpeg).put("auditMs",SystemClock.elapsedRealtime()-started)
                        File(folder,"prefix-${game.id}.json").writeText(entry.toString(2))
                    }
                    val result=WorkingPostGameRecovery(context,db).analyze(game,
                        cancelled={SystemClock.elapsedRealtime()-started>limit*1000},measureMissing=false,
                        prefixFrames=measurements) { pts,plies ->
                        File(folder,"progress.json").writeText(JSONObject().put("id",game.id).put("ptsMs",pts)
                            .put("plies",plies).put("elapsedMs",SystemClock.elapsedRealtime()-started).toString())
                    }
                    entry.put("cached",result.metrics.cachedFrames).put("end",result.outcome.end.name)
                        .put("conflict",result.conflictMs).put("from",result.metrics.repairFromMs)
                    check(result.saved && basis==HistoryBasis.of(requireNotNull(repo.get(game.id))))
                    check(revisions==db.journal().revisionCount(game.id))
                    val fen=GameHistory.replay(game.startFen,result.sans.joinToString(" ")).fen
                    entry.put("status","WORKING").put("sans",result.sans.joinToString(" ")).put("plies",result.sans.size)
                        .put("fen",fen).put("rollbacks",result.rollbacks)
                    val candidate=WorkingPgnCandidate(result.sans,"replay",0,0,info.getLong("durationMs"))
                    File(folder,(if(compare) "compare-" else "")+game.id+".pgn").writeText(GameExport.workingBundle(game,listOf(candidate)).text)
                    commit?.invoke()
                    if(game.id=="041e3a23-40fb-4e6a-ac5c-44401334009c") {
                        val expected=InstrumentationRegistry.getInstrumentation().context.assets.open("rollback/latest-expected.san")
                            .bufferedReader().use { it.readText().trim().split(" ") }
                        entry.put("expectedMatches",result.sans==expected)
                    }
                }.onFailure { entry.put("status","ERROR").put("error",it.toString()) }
                entry.put("elapsedMs",SystemClock.elapsedRealtime()-started)
                results.put(entry);File(folder,if(compare) "compare.json" else "results.json").writeText(results.toString(2))
            }
            if(compare) {
                check(results.length()>0) { "No matching recordings" }
                val errors=(0 until results.length()).map { results.getJSONObject(it) }
                    .filter { it.getString("status")=="ERROR" }
                check(errors.isEmpty()) { errors.joinToString { it.optString("error") } }
            }
        } finally { db.close();context.deleteDatabase(name) }
    }
}

internal fun writeWindow(output:File,plan:PrefixMedia,hash:String,audit:PausedPrefixAudit,frames:List<RecoveryFrame>) {
    DataOutputStream(output.outputStream().buffered()).use { d ->
        d.writeUTF(plan.toString())
        d.writeUTF(hash)
        d.writeLong(audit.revision)
        d.writeUTF(audit.run.id)
        d.writeLong(audit.end)
        d.writeInt(frames.size)
        for(f in frames) {
            d.writeLong(f.sequence);d.writeLong(f.elapsedMs);d.writeLong(f.imageTimestampNs)
            val bytes=EvidenceCodec.encode(f.inputs)
            d.writeInt(bytes.size);d.write(bytes)
        }
    }
}

internal fun readWindow(context:android.content.Context,plan:PrefixMedia,audit:PausedPrefixAudit,
    input:File=File(context.cacheDir,"prefix-${plan.gameId}.bin")):List<RecoveryFrame> {
    val file=File(context.filesDir,"recordings/${plan.clip}")
    return DataInputStream(input.inputStream().buffered()).use { d ->
        val recorded=d.readUTF()
        check(recorded==plan.toString()) { "Recorded $recorded, requested $plan" }
        check(d.readUTF()==VideoAnalysisStore.sha256(file)) { "Video changed" }
        check(d.readLong()==audit.revision && d.readUTF()==audit.run.id && d.readLong()==audit.end)
        val frames=List(d.readInt().also { require(it in 1..120) }) {
            val sequence=d.readLong();val ms=d.readLong();val stamp=d.readLong()
            val bytes=ByteArray(d.readInt().also { require(it in 1..65536) })
            d.readFully(bytes)
            RecoveryFrame(sequence,ms,stamp,EvidenceCodec.decode(bytes),"prefix-${plan.clip}")
        }
        check(d.read()==-1)
        frames
    }
}
