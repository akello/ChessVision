package dev.chessvision.app.data

import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class VideoAnalysisStore(private val db:GameDatabase,private val workingCache:File?=null) {
    private fun cachedWorking(pass:VideoAnalysisRow):Pair<List<String>,Int>? = runCatching {
        val file=File(requireNotNull(workingCache),"v1-${pass.id}-${pass.frameCount}.json")
        if(!file.isFile) return@runCatching null
        val json=org.json.JSONObject(file.readText())
        if(json.getString("sha256")!=pass.sha256 || json.getString("state")!=pass.state ||
            json.getLong("lastPtsUs")!=pass.lastPtsUs) return@runCatching null
        GameHistory.sans(json.getString("sans")) to json.getInt("alternatives")
    }.getOrNull()

    private fun cacheWorking(pass:VideoAnalysisRow,sans:List<String>,alternatives:Int) {
        runCatching {
            val dir=workingCache ?: return
            dir.mkdirs()
            val target=File(dir,"v1-${pass.id}-${pass.frameCount}.json")
            val temporary=File(dir,"${target.name}.${UUID.randomUUID()}.tmp")
            try {
                temporary.writeText(org.json.JSONObject().put("sha256",pass.sha256)
                    .put("state",pass.state).put("lastPtsUs",pass.lastPtsUs)
                    .put("sans",sans.joinToString(" ")).put("alternatives",alternatives).toString())
                if(!temporary.renameTo(target)) temporary.delete()
            } finally { temporary.delete() }
        }
    }

    /** Every distinct legal working history available from the stored video
     * passes and live beam. Incomplete/cutoff passes remain eligible here only;
     * none of these candidates changes the confirmed game. */
    fun exportWorkingCandidates(game:SavedGame,file:File):List<WorkingPgnCandidate> {
        val confirmed=game.moves.map { it.san }
        val validVideo=file.isFile && game.videos.any { it.fileName==file.name && it.status==VideoStatus.READY }
        val videoHash=if(validVideo) sha256(file) else null
        val candidates=dev.chessvision.app.storage.PreservedWorking.read(db,game).toMutableList()
        for(pass in if(validVideo) db.videoAnalysis().allForGame(game.id) else emptyList()) {
            if(pass.state.endsWith(":DEEP")) continue // stored with its own FEN in PreservedWorking
            if(dev.chessvision.app.video.ReplayOutcome.completed(pass.state) && pass.fileName==file.name && pass.fileSize==file.length() &&
                pass.sha256==videoHash && pass.startFen==game.startFen && pass.revisions==db.journal().revisionCount(game.id) &&
                pass.journalBoundary==boundary(game.id) && pass.basisMoves==confirmed.joinToString(" ") &&
                pass.basisCandidate==game.provisionalSan && pass.basisResult==game.result &&
                pass.basisFinished==(game.status==SessionStatus.FINISHED)) {
                val hintPly=pass.state.substringAfter(":HINT-","").toIntOrNull()
                val source=if(candidates.any { it.source=="replay" || it.source.startsWith("hint-") }) "previous-replay"
                    else hintPly?.let { "hint-$it" } ?: "replay"
                val sans=GameHistory.sans(pass.proposedMoves)
                if(sans.take(confirmed.size)==confirmed && sans.size>confirmed.size) runCatching {
                    GameHistory.replay(game.startFen,sans.joinToString(" "))
                    candidates+=WorkingPgnCandidate(sans,source,0,db.working().summary(game.id)?.alternatives ?: 1,(pass.lastPtsUs/1000).coerceAtLeast(0))
                }
                continue
            }
            if(pass.state.startsWith("WORKING_REPLAY_") || pass.state=="RUNNING" || pass.state=="APPLIED" || pass.fileName!=file.name ||
                pass.startFen!=game.startFen || pass.fileSize!=file.length() || pass.sha256!=videoHash ||
                pass.frameCount<=0) continue
            runCatching {
                val recorded=db.videoAnalysis().proofs(pass.id).lastOrNull()
                val checkpoint=recorded?.let { GameHistory.sans(it.moves) } ?: emptyList()
                val cached=cachedWorking(pass)
                val result=cached ?: run {
                    val anchorFen=GameHistory.replay(game.startFen,checkpoint.joinToString(" ")).fen
                    val working=dev.chessvision.app.video.VideoWorkingHistory(anchorFen)
                    var since=(recorded?.sequence ?: 0L)+1
                    while(since<=pass.frameCount) {
                        val page=db.videoAnalysis().frames(pass.id,since)
                        if(page.isEmpty() || page.first().sequence!=since) break
                        for(row in page) {
                            if(row.sequence!=since) break
                            working.accept(RecoveryFrame(row.sequence,row.ptsUs/1000,row.ptsUs*1000,
                                emptyList(),pass.id,encodedInputs=unpack(row.evidence)))
                            since++
                        }
                        if(page.last().sequence>=since) break
                    }
                    (checkpoint+working.best() to working.alternatives()).also {
                        cacheWorking(pass,it.first,it.second)
                    }
                }
                val sans=result.first
                if(sans.size>confirmed.size && sans.take(confirmed.size)==confirmed) {
                    GameHistory.replay(game.startFen,sans.joinToString(" "))
                    candidates+=WorkingPgnCandidate(sans,"video:${pass.state}",checkpoint.size,
                        result.second,pass.lastPtsUs/1000)
                }
            }
        }
        db.working().get(game.id)?.let { live ->
            runCatching {
                val sans=GameHistory.sans(live.bestSans)
                val revisions=db.journal().revisions(game.id)
                if(live.revisionAtStart in 0..revisions.size.toLong() &&
                    revisions.drop(live.revisionAtStart.toInt()).none { it.origin.startsWith("MANUAL_") })
                    WorkingPgnCandidate.live(game.startFen,sans,confirmed,live.alternatives)?.let { candidates+=it }
            }
        }
        return candidates.sortedWith(WorkingPgnCandidate.presentationOrder)
            .distinctBy { it.reviewFen to it.sans }
    }

    /** Longest video-proven draft. It never changes the confirmed game or closes an
     * issue; callers must label it as video-derived when exporting. */
    fun exportDraft(game:SavedGame,file:File):List<String>? {
        val pass=db.videoAnalysis().latest(game.id) ?: return null
        val current=RoomGameRepository(db).get(game.id) ?: return null
        if(current.startFen!=game.startFen || current.moves!=game.moves || current.result!=game.result ||
            current.status!=game.status || current.provisionalSan!=game.provisionalSan || current.videos!=game.videos) return null
        if(pass.state=="RUNNING" || pass.state=="APPLIED" || pass.fileName!=file.name ||
            !file.isFile || file.length()!=pass.fileSize || file.lastModified()!=pass.modifiedMs ||
            pass.startFen!=game.startFen || pass.basisMoves!=game.moves.joinToString(" "){it.san} ||
            pass.basisCandidate!=game.provisionalSan || pass.basisResult!=game.result ||
            pass.basisFinished!=(game.status==SessionStatus.FINISHED) ||
            pass.revisions!=db.journal().revisionCount(game.id) || pass.journalBoundary!=boundary(game.id) ||
            sha256(file)!=pass.sha256) return null
        val recorded=db.videoAnalysis().proofs(pass.id).lastOrNull() ?: return null
        if(recorded.moves!=pass.proposedMoves || recorded.sequence!=pass.provedThrough) return null
        val anchor=GameHistory.sans(recorded.anchorMoves)
        val fen=GameHistory.replay(pass.startFen,recorded.anchorMoves).fen
        val tail=mutableListOf<RecoveryFrame>()
        var since=recorded.fromSequence
        if(since<1 || since>recorded.sequence) return null
        while(since<=pass.frameCount) {
            val page=db.videoAnalysis().frames(pass.id,since)
            if(page.isEmpty() || page.first().sequence!=since) return null
            for(row in page) {
                if(row.sequence!=since++) return null
                tail+=RecoveryFrame(row.sequence,row.ptsUs/1000,row.ptsUs*1000,
                    emptyList(),pass.id,encodedInputs=unpack(row.evidence))
            }
        }
        val proof=HistoryRecovery(minStableMs=dev.chessvision.app.video.VideoHistory.POSTGAME_STABLE_MS).recover(fen,tail)
        val full=anchor+proof.sans
        val draft=if(proof.status=="UNIQUE" && proof.references.lastOrNull()?.sequence==pass.frameCount &&
            full.take(GameHistory.sans(recorded.moves).size)==GameHistory.sans(recorded.moves)) full else GameHistory.sans(recorded.moves)
        val confirmed=game.moves.map { it.san }
        if(draft.size<=confirmed.size || draft.take(confirmed.size)!=confirmed) return null
        GameHistory.replay(game.startFen,draft.joinToString(" "))
        return draft
    }
    fun boundary(gameId:String)=db.journal().runs(gameId).joinToString(";") {
        "${it.id}:${it.endedWallMs}:${db.journal().lastFrame(it.id)?.sequence}:${it.limited}"
    }
    fun start(game:SavedGame,file:File):VideoAnalysisRow {
        require(game.status!=SessionStatus.ACTIVE && game.videos.single().let { it.status==VideoStatus.READY && it.fileName==file.name })
        val row=VideoAnalysisRow(UUID.randomUUID().toString(),game.id,file.name,sha256(file),file.length(),file.lastModified(),
            System.currentTimeMillis(),game.startFen,game.moves.joinToString(" "){it.san},game.provisionalSan,game.result,game.status==SessionStatus.FINISHED,
            db.journal().revisionCount(game.id),boundary(game.id),"RUNNING")
        db.videoAnalysis().start(row);return row
    }
    /** Continue persisted Lite measurements only for the exact same immutable
     * source and game basis. Model probabilities are reused, not recomputed. */
    fun resumeLite(game:SavedGame,file:File):VideoAnalysisRow? {
        val prior=db.videoAnalysis().latest(game.id) ?: return null
        if(prior.state !in setOf("CANCELLED","INTERRUPTED","LITE_INTERRUPTED") || prior.complete || prior.frameCount<=0 ||
            game.status==SessionStatus.ACTIVE || prior.fileName!=file.name || prior.fileSize!=file.length() ||
            prior.modifiedMs!=file.lastModified() || prior.startFen!=game.startFen ||
            prior.basisMoves!=game.moves.joinToString(" "){it.san} || prior.basisCandidate!=game.provisionalSan ||
            prior.basisResult!=game.result || prior.basisFinished!=(game.status==SessionStatus.FINISHED) ||
            prior.revisions!=db.journal().revisionCount(game.id) || prior.journalBoundary!=boundary(game.id)) return null
        val sources=db.videoAnalysis().frames(prior.id).flatMap { row -> EvidenceCodec.decode(unpack(row.evidence)) }.map { it.source }
        if(sources.isEmpty() || sources.any { it !in setOf("video-lite","archive-lite") } || sha256(file)!=prior.sha256) return null
        var resumed:VideoAnalysisRow?=null
        db.runInTransaction {
            if(db.videoAnalysis().get(prior.id)!=prior || db.journal().revisionCount(game.id)!=prior.revisions ||
                boundary(game.id)!=prior.journalBoundary) return@runInTransaction
            val current=RoomGameRepository(db).get(game.id) ?: return@runInTransaction
            if(HistoryBasis.of(current)!=HistoryBasis.of(game)) return@runInTransaction
            resumed=prior.copy(state="RUNNING",error=null)
            db.videoAnalysis().update(requireNotNull(resumed))
        }
        return resumed
    }
    fun append(id:String,frame:RecoveryFrame) = db.runInTransaction {
        val dao=db.videoAnalysis();val row=requireNotNull(dao.get(id))
        require(row.state=="RUNNING" && frame.runId==id && frame.sequence==row.frameCount+1 && frame.imageTimestampNs/1000>row.lastPtsUs)
        val bytes=pack(EvidenceCodec.encode(frame.inputs))
        check(row.frameCount<100_000 && dao.bytes(row.gameId)+db.journal().bytes(row.gameId)+bytes.size<=64L*1024*1024 &&
            dao.totalBytes()+db.journal().totalBytes()+bytes.size<=256L*1024*1024) { "VIDEO_EVIDENCE_LIMIT" }
        dao.frame(VideoFrameRow(id,frame.sequence,frame.imageTimestampNs/1000,bytes))
        dao.update(row.copy(frameCount=frame.sequence,byteCount=row.byteCount+bytes.size,lastPtsUs=frame.imageTimestampNs/1000))
    }
    fun proof(id:String,sans:List<String>,proof:RecoveryResult) = db.runInTransaction {
        val dao=db.videoAnalysis();val row=requireNotNull(dao.get(id))
        require(proof.status=="UNIQUE" && proof.horizon==6 && proof.lastRunId==id && proof.references.last().sequence==row.frameCount)
        require(proof.references.all { it.runId==id && dao.frame(id,it.sequence)!=null })
        val existing=dao.proofs(id).lastOrNull()
        require(sans.takeLast(proof.sans.size)==proof.sans)
        val anchor=sans.dropLast(proof.sans.size)
        val previous=existing?.let { GameHistory.sans(it.moves) } ?: emptyList()
        require(anchor==previous.take(anchor.size) && sans.take(previous.size)==previous)
        val first=requireNotNull(proof.readStart);require(first.runId==id && dao.frame(id,first.sequence)!=null)
        if(existing==null) require(first.sequence==1L && anchor.isEmpty())
        if(existing?.sequence!=row.frameCount) dao.proof(VideoProofRow(id,row.frameCount,sans.joinToString(" "),anchor.joinToString(" "),first.sequence,proof.horizon,proof.nodes,
            proof.references.joinToString(",") { "${it.runId}:${it.sequence}" }))
        dao.update(row.copy(proposedMoves=sans.joinToString(" "),provedThrough=row.frameCount))
    }
    fun original(gameId:String):Sequence<RecoveryFrame> = sequence {
        for(run in db.journal().runs(gameId)) {
            var since=1L
            val end=db.journal().lastFrame(run.id)?.sequence ?: continue
            while(since<=end) {
                val page=db.journal().recoveryPage(run.id,since,end)
                check(page.isNotEmpty() && page.first().sequence==since) { "ORIGINAL_EVIDENCE_GAP" }
                for(row in page) {
                    check(row.sequence==since++ && row.evidence!=null) { "ORIGINAL_EVIDENCE_GAP" }
                    yield(RecoveryFrame(row.sequence,row.elapsedMs,row.imageTimestampNs,emptyList(),run.id,encodedInputs=row.evidence))
                }
            }
        }
    }
    /** Freeze the original-camera audit at one archive capture in the active run.
     * Prior runs are read entirely, even if a device reboot reset image timestamps. */
    fun originalThrough(gameId:String,activeRunId:String,throughTimestampNs:Long):Sequence<RecoveryFrame> = sequence {
        require(throughTimestampNs>0)
        val runs=db.journal().runs(gameId)
        require(runs.any { it.id==activeRunId })
        for(run in runs) {
            var since=1L
            val end=db.journal().lastFrame(run.id)?.sequence ?: if(run.id==activeRunId) break else continue
            while(since<=end) {
                val page=db.journal().recoveryPage(run.id,since,end)
                check(page.isNotEmpty() && page.first().sequence==since) { "ORIGINAL_EVIDENCE_GAP" }
                for(row in page) {
                    check(row.sequence==since++ && row.evidence!=null) { "ORIGINAL_EVIDENCE_GAP" }
                    if(run.id==activeRunId && row.imageTimestampNs>throughTimestampNs) return@sequence
                    yield(RecoveryFrame(row.sequence,row.elapsedMs,row.imageTimestampNs,emptyList(),run.id,encodedInputs=row.evidence))
                }
            }
            if(run.id==activeRunId) break
        }
    }
    fun finish(id:String,state:String,complete:Boolean,error:String?=null) {
        val row=requireNotNull(db.videoAnalysis().get(id));db.videoAnalysis().update(row.copy(state=state,complete=complete,error=error))
    }
    fun apply(id:String,file:File):Boolean {
        val dao=db.videoAnalysis();val before=dao.get(id) ?: return false
        val legacyConflict=before.state in setOf("ORIGINAL_CONFLICT","LITE_ORIGINAL_CONFLICT")
        if(before.state!="READY" && !legacyConflict || !before.complete || file.length()!=before.fileSize ||
            file.lastModified()!=before.modifiedMs || sha256(file)!=before.sha256) return false
        val inferred=legacyConflict || before.error?.startsWith("ORIGINAL_")==true
        var applied=false
        db.runInTransaction {
            val pass=dao.get(id) ?: return@runInTransaction
            val repo=RoomGameRepository(db);val game=repo.get(pass.gameId) ?: return@runInTransaction
            if(pass!=before || game.status==SessionStatus.ACTIVE || game.startFen!=pass.startFen ||
                game.moves.joinToString(" "){it.san}!=pass.basisMoves || game.provisionalSan!=pass.basisCandidate ||
                game.result!=pass.basisResult || (game.status==SessionStatus.FINISHED)!=pass.basisFinished ||
                db.journal().revisionCount(game.id)!=pass.revisions || boundary(game.id)!=pass.journalBoundary ||
                game.videos.singleOrNull()?.let { it.fileName==pass.fileName && it.status==VideoStatus.READY }!=true ||
                db.journal().runs(game.id).any { it.endedWallMs==null || it.limited }) return@runInTransaction
            val proof=dao.proofs(id).lastOrNull() ?: return@runInTransaction
            if(proof.sequence!=pass.frameCount || pass.provedThrough!=pass.frameCount || proof.moves!=pass.proposedMoves) return@runInTransaction
            val observation=GameHistory.replay(game.startFen,pass.proposedMoves)
            if(GameHistory.sans(observation.moves).take(game.moves.size)!=game.moves.map { it.san }) return@runInTransaction
            val issues=db.journal().pendingIssues(game.id)
            if(issues.any { !RecoveryWindows(db,true).supported(it) }) return@runInTransaction
            repo.saveHistory(GameHistory.withObservation(game,observation,System.currentTimeMillis()),
                "${if(inferred) "RECOVERY_V6_VIDEO_INFERRED" else "RECOVERY_V6_VIDEO"} pass=$id sha256=${pass.sha256} frames=${pass.frameCount} horizon=6 originalAudit=${pass.error ?: pass.state}")
            db.journal().issues(issues.map { it.copy(state=if(inferred) "RESOLVED_VIDEO_INFERRED" else "RESOLVED",
                endedAtMs=it.endedAtMs ?: System.currentTimeMillis()) })
            dao.update(pass.copy(state="APPLIED"));applied=true
        }
        return applied
    }
    companion object {
        fun sha256(file:File)=sha256(file.inputStream())
        internal fun sha256(stream:java.io.InputStream):String {
            val digest=MessageDigest.getInstance("SHA-256")
            stream.buffered().use { input -> val buffer=ByteArray(128*1024);while(true) { val n=input.read(buffer);if(n<0)break;digest.update(buffer,0,n) } }
            return digest.digest().joinToString(""){"%02x".format(it)}
        }
        fun pack(bytes:ByteArray)=ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()
        fun unpack(bytes:ByteArray)=GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
    }
}
