package dev.chessvision.app.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.session.*
import dev.chessvision.app.storage.PreservedWorking
import dev.chessvision.app.video.readWindow
import dev.chessvision.app.video.writeWindow
import dev.chessvision.app.video.WorkingPostGameRecovery
import dev.chessvision.app.recovery.RecoveryFrame
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in. Read the chosen sessions, write only to an in-memory database. */
class PausedPrefixAuditDeviceTest {
    @Test fun recordedGames() {
        val ids=InstrumentationRegistry.getArguments().getString("auditGames")
        assumeTrue(ids!=null)
        val atPause=InstrumentationRegistry.getArguments().getString("simulatePause")=="true"
        val replay=InstrumentationRegistry.getArguments().getString("replayAfterCommit")?.split(",").orEmpty()
        val full=InstrumentationRegistry.getArguments().getString("fullPostGame")=="true"
        val withCache=InstrumentationRegistry.getArguments().getString("copyMeasurements")=="true"
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val snapshot=InstrumentationRegistry.getArguments().getString("auditSnapshotSha")
        val scratch="prefix-audit-${java.util.UUID.randomUUID()}.db"
        val source=if(snapshot==null) GameDatabase.open(context) else {
            require(full && snapshot.matches(Regex("[a-f0-9]{64}")))
            val file=File(context.cacheDir,"audit-${snapshot.take(8)}-source.db")
            check(file.isFile && VideoAnalysisStore.sha256(file)==snapshot)
            Room.databaseBuilder(context,GameDatabase::class.java,scratch).createFromFile(file).build()
        }
        try {
            requireNotNull(ids).split(",").forEachIndexed { index,id ->
                val db=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
                try {
                    val repo=RoomGameRepository(db)
                    val saved=requireNotNull(RoomGameRepository(source).get(id))
                    // Reconstruct the moment before the user selected a result.
                    // Never edit or drop revisions in the source database.
                    val game=if(atPause) saved.copy(status=SessionStatus.PAUSED,result="*") else saved
                    val journal=source.journal()
                    val original=journal.issues(id)
                    val runs=journal.runs(id)
                    val revisions=journal.revisions(id)
                    val atStop=if(atPause && revisions.lastOrNull()?.origin=="FINISH") {
                        check(revisions.last().beforeMoves==revisions.last().afterMoves)
                        revisions.dropLast(1)
                    } else revisions
                    db.runInTransaction {
                        db.games().game(requireNotNull(source.games().get(id)).game.copy(status=game.status.name,result=game.result))
                        db.games().moves(requireNotNull(source.games().get(id)).moves)
                        db.games().videos(requireNotNull(source.games().get(id)).videos)
                        atStop.forEach(db.journal()::revision)
                        runs.forEach { run ->
                            db.journal().start(run)
                            var since=1L
                            while(since<=run.frameCount) {
                                val rows=journal.recoveryPage(run.id,since,run.frameCount)
                                db.journal().frames(rows)
                                since=rows.last().sequence+1
                            }
                        }
                        db.journal().issues(original)
                        if(full) source.working().get(id)?.let(db.working()::save)
                        if(withCache && (full || id in replay)) {
                            for(pass in source.videoAnalysis().allForGame(id).asReversed()) {
                                if(pass.frameCount==0L) continue
                                db.videoAnalysis().start(pass.copy(proposedMoves="",complete=false))
                                var next=1L
                                while(next<=pass.frameCount) {
                                    val page=source.videoAnalysis().frames(pass.id,next)
                                    check(page.isNotEmpty())
                                    page.forEach { check(it.sequence==next++);db.videoAnalysis().frame(it) }
                                }
                            }
                        }
                        source.storage().variants(id)?.let { db.storage().variants(it) }
                    }
                    assertEquals(game,repo.get(id))
                    val variants=PreservedWorking.read(db,game).filter { it.reviewFen!=null }
                    val captured=PausedPrefixAudit.capture(db,game)
                    val log=File(context.cacheDir,"audit-$index.txt")
                    if(full) {
                        val trace=File(context.cacheDir,"full-$id-$withCache.log")
                        val start=android.os.SystemClock.elapsedRealtime()
                        fun record(text:String) {
                            trace.appendText("${android.os.SystemClock.elapsedRealtime()-start} $text\n")
                        }
                        trace.writeText("")
                        val audit=captured
                        if(snapshot!=null) {
                            requireNotNull(audit)
                            val clip=File(context.filesDir,"recordings/${requireNotNull(audit.clip)}")
                            val digest=VideoAnalysisStore.sha256(clip)
                            check(db.videoAnalysis().allForGame(id).any { it.sha256==digest && it.fileName==clip.name })
                            record("snapshot=$snapshot sha=$digest stored=${game.moves.size} revision=${audit.revision}")
                        }
                        val beforePending=db.journal().pendingIssues(id)
                        record("begin pending=${beforePending.size} verified=${GameExport.verifiedPrefixCount(game.copy(uncertainties=beforePending.map { it.toDomain() }))} audit=${audit!=null}")
                        val media=mutableListOf<RecoveryFrame>()
                        val proof=audit?.examine(db,context,onMedia={ _,frames -> media.addAll(frames) },
                            measure=if(snapshot==null) null else { plan ->
                                val part=File(context.cacheDir,"fork-$id-${plan.fromMs}-${plan.throughMs}.bin")
                                val hash=db.videoAnalysis().allForGame(id).first { it.fileName==plan.clip }.sha256
                                if(InstrumentationRegistry.getArguments().getString("reuseWindows")=="true" && part.isFile) {
                                    record("reuse=${plan.fromMs}")
                                    readWindow(context,plan,audit,part)
                                } else {
                                    record("measure=${plan.fromMs}")
                                    plan.read(context,{false}) {
                                        if(it.sequence%10L==0L) record("measured=${it.elapsedMs}")
                                    }.also { writeWindow(part,plan,hash,audit,it) }
                                }
                            },
                            onExpand={ w -> record("expand=${w.fromMs}..${w.throughMs}") },
                            onPass={ w,before,after -> record("window=${w.fromMs}..${w.throughMs} $before -> $after") })
                        if(proof!=null) {
                            record("proof=$proof")
                            assertFalse(audit.copy(end=audit.end-1).apply(db,proof,game.updatedAtMs))
                            assertTrue(audit.apply(db,proof,System.currentTimeMillis()))
                            assertFalse(audit.apply(db,proof,System.currentTimeMillis()))
                        }
                        val pending=db.journal().pendingIssues(id)
                        val current=requireNotNull(repo.get(id)).copy(uncertainties=pending.map { it.toDomain() })
                        val verified=GameExport.verifiedPrefixCount(current)
                        record("strict=$verified stored=${current.moves.size} pending=${pending.size} media=${media.size}")
                        File(context.cacheDir,"verified-$id-$withCache.pgn").writeText(GameExport.create(current,ExportFormat.PGN).text)
                        if(proof?.result!=null) {
                            check(pending.isEmpty() && verified==current.moves.size && current.result==proof.result)
                            check(current.moves.last().san.endsWith("#"))
                            val board=com.github.bhlangonijr.chesslib.Board().apply { loadFromFen(current.snapshot().fen) }
                            check(board.isMated && board.legalMoves().isEmpty())
                            assertEquals(saved,RoomGameRepository(source).get(id))
                            assertEquals(revisions,journal.revisions(id))
                            assertEquals(original,journal.issues(id))
                            record("mate=${current.result} verified=$verified")
                            record("finished")
                            return@forEachIndexed
                        }
                        val result=WorkingPostGameRecovery(context,db,report={ text,ms -> record("$ms $text") })
                            .analyze(current,{false},prefixFrames=media) { ms,n -> record("progress=$ms n=$n") }
                        record("working=${result.sans.size} saved=${result.saved} conflict=${result.conflictMs} outcome=${result.outcome} metrics=${result.metrics}")
                        record(result.sans.joinToString(" "))
                        check(result.saved && result.sans.take(verified)==current.moves.take(verified).map { it.san })
                        if(InstrumentationRegistry.getArguments().getString("requireCache")=="true") {
                            check(result.independent && result.metrics.cachedFrames>0 && result.measured==0 &&
                                result.metrics.videoFrames==0 && result.metrics.jpegFrames==0)
                            assertEquals(current.moves,requireNotNull(repo.get(id)).moves)
                            assertEquals(pending,db.journal().pendingIssues(id))
                        }
                        val candidate=if(result.independent) PreservedWorking.read(db,current).first().also {
                            assertEquals("deep-video",it.source)
                            assertEquals(result.sans,it.sans)
                        } else WorkingPgnCandidate(result.sans,"replay",0,0,0)
                        File(context.cacheDir,"working-$id-$withCache.pgn").writeText(GameExport.workingBundle(current,listOf(candidate)).text)
                        assertEquals(saved,RoomGameRepository(source).get(id))
                        assertEquals(revisions,journal.revisions(id))
                        assertEquals(original,journal.issues(id))
                        record("finished")
                        return@forEachIndexed
                    }
                    val audit=requireNotNull(captured)
                    val originalProof=audit.examine(db)
                    log.writeText("journal=$originalProof\n")
                    val start=android.os.SystemClock.elapsedRealtime()
                    val extra=mutableListOf<RecoveryFrame>()
                    val trace=File(context.cacheDir,"series-$id.log")
                    trace.writeText("start\n")
                    var measuredCount=0
                    val frozen=audit.copy(revision=journal.revisionCount(id))
                    val proof=if(atPause) requireNotNull(audit.examine(db,context,onMedia={ _,frames -> extra.addAll(frames) },
                        measure={ plan ->
                            val part=File(context.cacheDir,"series-$id-${plan.fromMs}-${plan.throughMs}.bin")
                            trace.appendText("window ${plan.fromMs} ${plan.throughMs}\n")
                            when {
                                measuredCount==0 -> readWindow(context,plan,frozen)
                                part.exists() -> readWindow(context,plan,frozen,part)
                                else -> {
                                    val hash=VideoAnalysisStore.sha256(File(context.filesDir,"recordings/${plan.clip}"))
                                    val frames=plan.read(context,{false}) {
                                        trace.appendText("frame ${it.elapsedMs} ${it.inputs.firstOrNull()?.source}\n")
                                    }
                                    writeWindow(part,plan,hash,frozen,frames)
                                    frames
                                }
                            }.also { measuredCount+=it.size }
                        },onPass={ _,before,after ->
                            trace.appendText("verified $before $after frames=$measuredCount ms=${android.os.SystemClock.elapsedRealtime()-start}\n")
                        })) else requireNotNull(audit.examine(db,context,{ ms,n -> log.appendText("frame $n $ms\n") }))
                    if(atPause) check(extra.isNotEmpty() && trace.readLines().count { it.startsWith("window ") }==
                        trace.readLines().count { it.startsWith("verified ") })
                    log.appendText("elapsed=${android.os.SystemClock.elapsedRealtime()-start} proof=$proof\n")
                    assertFalse(audit.copy(end=audit.end-1).apply(db,proof,game.updatedAtMs))
                    assertTrue(audit.apply(db,proof,game.updatedAtMs))
                    assertFalse(audit.apply(db,proof,game.updatedAtMs))
                    val pending=db.journal().pendingIssues(id)
                    val updated=requireNotNull(repo.get(id)).copy(uncertainties=pending.map { it.toDomain() })
                    assertEquals(variants,PreservedWorking.read(db,updated).filter { it.reviewFen!=null })
                    val pgn=GameExport.create(updated,ExportFormat.PGN).text
                    File(context.cacheDir,if(atPause) "prefix-$id.pgn" else "audited-$index.pgn").writeText(pgn)
                    println("AUDIT index=$index pending=${pending.size} verified=${GameExport.verifiedPrefixCount(updated)} proof=$proof")
                    assertEquals(updated.moves.size,GameExport.verifiedPrefixCount(updated))
                    if(id in replay) {
                        // No previous working transcript or proof on the copy.
                        check(atPause && extra.isNotEmpty())
                        val trace=File(context.cacheDir,"after-$id.log")
                        trace.writeText("verified=${updated.moves.size} media=${extra.size}\n")
                        val result=WorkingPostGameRecovery(context,db).analyze(updated,{false},
                            measureMissing=false,prefixFrames=extra) { ms,n -> trace.appendText("$ms $n\n") }
                        check(result.saved && result.sans.take(updated.moves.size)==updated.moves.map { it.san })
                        val candidate=WorkingPgnCandidate(result.sans,"replay",0,0,0)
                        File(context.cacheDir,"after-$id.pgn").writeText(GameExport.workingBundle(updated,listOf(candidate)).text)
                        trace.appendText("done ${result.sans.size} ${result.outcome.end} ${result.conflictMs} cached=${result.metrics.cachedFrames}\n")
                    }
                    if(updated.moves.last().san.endsWith("#")) {
                        assertTrue(pending.isEmpty())
                        assertTrue(updated.result!="*" && pgn.contains(updated.moves.last().san))
                    } else assertEquals("REVIEW_TAIL",pending.single().reason)
                    trace.appendText("finished\n")
                    assertEquals(saved,RoomGameRepository(source).get(id))
                    assertEquals(revisions,journal.revisions(id))
                    assertEquals(original,journal.issues(id))
                } finally { db.close() }
            }
        } finally {
            source.close()
            if(snapshot!=null) context.deleteDatabase(scratch)
        }
    }
}
