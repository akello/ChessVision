package dev.chessvision.app.video

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.data.*
import dev.chessvision.app.journal.*
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.*
import dev.chessvision.app.storage.PreservedWorking
import java.io.*
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Run after ArchiveLiteDeviceTest with that game's id. Replays measured JPEG
 * outputs in order, using the actual timestamps of the original camera journal.
 * No expected moves or reference setup are used. All writes use isolated Room. */
class ArchiveLiteScheduleTest {
    @Test fun chronologicalSelectionAndExport() {
        val args=InstrumentationRegistry.getArguments()
        val id=args.getString("sampledGame")
        val delay=args.getString("frameCostMs")?.toLong() ?: 0L
        require(delay in 0..30000)
        assumeTrue(id!=null)
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=GameDatabase.open(context)
        val sandbox=Room.inMemoryDatabaseBuilder(context,GameDatabase::class.java).build()
        try {
            val original=requireNotNull(RoomGameRepository(db).get(requireNotNull(id)))
            val dao=db.journal()
            val run=dao.runs(id).single()
            val times=FrameArchive.scan(context,id,original.videos.single().fileName).rows.map { it.elapsedMs }.toSet()
            val reads=DataInputStream(File(context.cacheDir,"extra-lite.bin").inputStream().buffered()).use { input ->
                buildList<Pair<Long,FloatArray>> {
                    while(input.available()>0) {
                        val ms=input.readLong()
                        check(ms in times && (isEmpty() || ms>last().first))
                        add(ms to FloatArray(832) { input.readFloat() })
                    }
                }
            }
            val last=requireNotNull(dao.lastFrame(run.id))
            val end=last.sequence
            val reviews=dao.reviews(run.id,1,end).groupBy { it.batchId }.map { (key,rows) ->
                val meta=rows.first()
                check(meta.modelHash==ReviewedBatch.MODEL_HASH && rows.size==2)
                ReviewedBatch(key,meta.historyEpoch,meta.startedElapsedMs,meta.completedElapsedMs,rows.map {
                    val frame=requireNotNull(dao.frame(run.id,it.sequence))
                    ReviewedFrame(it.sequence,frame.elapsedMs,frame.imageTimestampNs,EvidenceCodec.decode(it.evidence))
                })
            }.sortedBy { it.completedElapsedMs }
            val repo=RoomGameRepository(sandbox)
            val game=SavedGame(id,original.createdAtMs,original.updatedAtMs,startFen=run.startFen)
            repo.save(game)
            val search=VideoLineSearch.Incremental(run.startFen)
            val sampling=LiteSampling()
            var seen=0
            var index=0
            var batch=0
            var available=0L
            var through=0L
            var next=1L
            File(context.cacheDir,"sampled-live.tsv").printWriter().use { log ->
                while(next<=end) {
                    val page=dao.recoveryPage(run.id,next,end)
                    check(page.isNotEmpty())
                    for(frame in page) {
                        val ms=frame.videoOffsetMs ?: continue
                        val inputs=frame.evidence?.let(EvidenceCodec::decode).orEmpty()
                        val selected=inputs.getOrNull(frame.selectedInput)?.takeIf(WorkingHistoryReplay::valid)
                            ?: inputs.firstOrNull(WorkingHistoryReplay::valid)
                        sampling.observe(ms,selected?.probabilities,false,frame.elapsedMs)
                        while(batch<reviews.size && reviews[batch].completedElapsedMs<=frame.elapsedMs)
                            sampling.review(reviews[batch++])
                        if(!sampling.requested || ms<available) continue
                        val window=sampling.window()
                        // Only schedule available JPEGs. During catch-up, at most
                        // four inferences per group, as in the background reader.
                        var work=0
                        var candidate:WorkingPgnCandidate?=null
                        while(index<reads.size && reads[index].first<=ms && work<4) {
                            val (t,p)=reads[index++]
                            if(!window.includes((t-1000)/2000*2000+1000)) continue
                            seen++;work++
                            val line=search.offer(t,p) ?: continue
                            if(line.lastCost>1.25 || line.sans.isEmpty()) continue
                            candidate=WorkingPgnCandidate(line.sans,"live-lite",0,0,t,line.fen)
                        }
                        available=ms+work*delay
                        if(candidate==null || available-candidate.analyzedThroughMs>30000 ||
                            available>requireNotNull(last.videoOffsetMs)) continue
                        through=candidate.analyzedThroughMs
                        PreservedWorking.saveLiveLite(sandbox,game,0,candidate)
                        log.println("$seen\t$available\t$through\t${candidate.reviewFen}\t${candidate.sans.joinToString(" ")}")
                    }
                    next=page.last().sequence+1
                }
            }
            check(through>0)
            val finish=game.copy(status=SessionStatus.FINISHED,result=original.result)
            repo.saveHistory(finish,"FINISH",null)
            val variants=PreservedWorking.read(sandbox,finish)
            check(variants.single().analyzedThroughMs==through)
            val pgn=GameExport.workingBundle(finish,variants).text
            check("ChessVisionVerifiedPlies \"0\"" in pgn)
            File(context.cacheDir,"sampled-live.pgn").writeText(pgn)
            repo.saveHistory(game,"MANUAL_REPLACE",null)
            check(PreservedWorking.read(sandbox,game).isEmpty())
            check(repo.get(id)?.moves?.isEmpty()==true)
            check(original==RoomGameRepository(db).get(id))
        } finally { db.close();sandbox.close() }
    }
}
