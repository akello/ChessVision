package dev.chessvision.app.data

import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in replay of a single-game Room fixture without the original video.
 * No camera access, no input PGN, no proposed moves, no writes to the source.
 * The sample cadence is that of the stored video pass, not the JPEG archive. */
class RecordedMeasurementsDeviceTest {
    @Test fun replayStoredTensors() {
        val id=InstrumentationRegistry.getArguments().getString("measuredGame")
        assumeTrue(id!=null)
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val name="measurements-${UUID.randomUUID()}.db"
        val db=Room.databaseBuilder(context,GameDatabase::class.java,name)
            .createFromFile(File(context.cacheDir,"measured.db")).build()
        try {
            val repo=RoomGameRepository(db)
            val game=requireNotNull(repo.get(requireNotNull(id)))
            val audit=requireNotNull(PausedPrefixAudit.capture(db,game))
            val video=db.videoAnalysis().allForGame(id).single()
            check(video.proposedMoves.isEmpty() && video.fileName==audit.clip &&
                video.startFen==game.startFen && video.revisions==audit.revision &&
                video.basisMoves==audit.basis.sans.joinToString(" ") &&
                video.journalBoundary==VideoAnalysisStore(db).boundary(id))
            val frames=mutableListOf<WorkingHistoryReplay.Frame>()
            while(frames.size<video.frameCount) {
                val page=db.videoAnalysis().frames(video.id,frames.size+1L)
                check(page.isNotEmpty())
                for(row in page) {
                    check(row.sequence==frames.size+1L)
                    val inputs=EvidenceCodec.decode(VideoAnalysisStore.unpack(row.evidence))
                    check(inputs.all { it.source=="video-lite" })
                    frames+=WorkingHistoryReplay.Frame(row.ptsUs/1000,inputs)
                }
            }
            val log=File(context.cacheDir,"measurements.txt")
            log.writeText("frames=${frames.size}\n")
            // Camera scheduling + working beam only. No archived Lite inputs,
            // no delayed worker and no expected SAN in this replay.
            val beam=SpeculativeMoveBeam(game.startFen)
            val gate=WorkingObservationGate()
            var next=1L
            while(next<=audit.end) {
                val page=db.journal().recoveryPage(audit.run.id,next,audit.end)
                check(page.isNotEmpty())
                for(row in page) {
                    check(row.sequence==next++)
                    val inputs=if(row.kind=="STALE_HISTORY") emptyList() else row.evidence?.let(EvidenceCodec::decode).orEmpty()
                    val ordered=listOfNotNull(inputs.getOrNull(row.selectedInput))+
                        inputs.filterIndexed { i,_ -> i!=row.selectedInput }
                    val reads=ordered.filter(WorkingHistoryReplay::valid).take(4).mapNotNull { it.probabilities }
                    beam.retainObservation(reads,row.elapsedMs)
                    val settled=gate.offerAlternatives(reads,row.elapsedMs)
                    if(settled!=null) beam.observeAlternatives(settled) else beam.repairSkipped()
                }
            }
            log.appendText("liveRollbacks=${beam.rollbacks} live=${beam.best().joinToString(" ")}\n")
            val start=SystemClock.elapsedRealtime()
            val choice=VideoLineSearch.solve(game.startFen,frames,{}) {}
            val conflict=TranscriptCheck.firstConflict(choice.fen,choice.sans,frames) {}
            log.appendText("searchMs=${SystemClock.elapsedRealtime()-start} conflict=$conflict\n")
            log.appendText(choice.sans.joinToString(" ")+"\n")
            val since=SystemClock.elapsedRealtime()
            val base=audit.examine(db)
            val onset=RecoveryWindows(db,true).onsetSequence(audit.issue)
            val plan=requireNotNull(PrefixMedia.plan(audit,db.journal(),onset,base))
            val journal=requireNotNull(RecoveryWindows(db,true).load(audit.issue,audit.run.id))
                .map { RecoveryFrame(it.sequence,requireNotNull(it.videoOffsetMs),it.imageTimestampNs,
                    emptyList(),it.runId,encodedInputs=it.evidence) }.toList()
            val proof=plan.recheck(audit.issue.anchorFen,base,journal,onset,{false},read={ window ->
                frames.filter { it.elapsedMs in window.fromMs..window.throughMs }.mapIndexed { i,f ->
                    RecoveryFrame(i+1L,f.elapsedMs,f.elapsedMs*1_000_000,f.inputs,"prefix-${plan.clip}")
                }
            },onPass={ w,a,b -> log.appendText("window=${w.fromMs}-${w.throughMs} $a -> $b\n") })
            if(proof!=null) assertTrue(audit.apply(db,proof,System.currentTimeMillis()))
            val updated=requireNotNull(repo.get(id))
            log.appendText("strictMs=${SystemClock.elapsedRealtime()-since} stored=${updated.moves.size} verified=${GameExport.verifiedPrefixCount(updated)} pending=${updated.uncertainties.size}\n")
            log.appendText(GameExport.create(updated,ExportFormat.PGN).text)
        } finally { db.close();context.deleteDatabase(name) }
    }
}
