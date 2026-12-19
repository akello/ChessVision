package dev.chessvision.app.video

import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.data.*
import dev.chessvision.app.journal.*
import dev.chessvision.app.recovery.*
import dev.chessvision.app.session.GameHistory
import java.io.File
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Read-only opt-in replay of a single uninterrupted camera run. Delivery
 * uses recorded completion time, never the earlier camera timestamp. */
class DelayedReviewDeviceTest {
    @Test fun compare() {
        val id=InstrumentationRegistry.getArguments().getString("delayedGame")
        assumeTrue(id!=null)
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val db=GameDatabase.open(context)
        try {
            val dao=db.journal()
            val run=dao.runs(requireNotNull(id)).single()
            val end=requireNotNull(dao.lastFrame(run.id)).sequence
            val rows=buildList {
                while(size<end) {
                    val page=dao.recoveryPage(run.id,size+1L,end)
                    check(page.isNotEmpty())
                    addAll(page)
                }
            }
            val batches=dao.reviews(run.id,1,end).groupBy { it.batchId }.map { (key,pair) ->
                val meta=pair.first()
                check(meta.historyEpoch==0L && pair.size==2 && meta.modelHash==ReviewedBatch.MODEL_HASH)
                ReviewedBatch(key,0,meta.startedElapsedMs,meta.completedElapsedMs,pair.map {
                    val row=rows[it.sequence.toInt()-1]
                    ReviewedFrame(row.sequence,row.elapsedMs,row.imageTimestampNs,EvidenceCodec.decode(it.evidence))
                })
            }.sortedBy { it.completedElapsedMs }
            val game=requireNotNull(RoomGameRepository(db).get(id))
            for(enabled in listOf(true,false)) {
                val gate=WorkingObservationGate()
                val delayed=DelayedWorkingReview()
                var beam=SpeculativeMoveBeam(run.startFen)
                var index=0
                var prev=emptyList<String>()
                File(context.cacheDir,"delayed-$enabled.tsv").printWriter().use { log ->
                    for(row in rows) {
                        while(enabled && index<batches.size && batches[index].completedElapsedMs<=row.elapsedMs) {
                            val batch=batches[index++]
                            val plan=delayed.plan(batch) ?: continue
                            val start=System.nanoTime()
                            val paths=plan.solve() ?: continue
                            val updated=delayed.merge(plan,beam,paths) ?: continue
                            val cost=(System.nanoTime()-start)/1000000
                            beam=updated
                            val at=(row.videoOffsetMs ?: 0)+batch.completedElapsedMs-row.elapsedMs
                            log.println("$at\tLite\t${beam.best().joinToString(" ")}\t$cost")
                            log.flush()
                            prev=beam.best()
                        }
                        val raw=row.evidence?.let(EvidenceCodec::decode).orEmpty()
                        val valid=raw.filter(WorkingHistoryReplay::valid)
                        val selected=raw.getOrNull(row.selectedInput)?.takeIf(WorkingHistoryReplay::valid)
                        val reads=(listOfNotNull(selected)+valid.filterNot { it===selected }).take(4).mapNotNull { it.probabilities }
                        beam.retainObservation(reads)
                        val settled=gate.offerAlternatives(reads,row.elapsedMs)
                        if(settled!=null) beam.observeAlternatives(settled)
                        delayed.record(row.sequence,row.elapsedMs,row.imageTimestampNs,beam,settled)
                        if(beam.best()!=prev) log.println("${row.videoOffsetMs}\tNano\t${beam.best().joinToString(" ")}")
                        prev=beam.best()
                    }
                    check(GameHistory.replay(run.startFen,beam.best().joinToString(" ")).fen==beam.bestFen())
                    check(SpeculativeMoveBeam.restore(run.startFen,beam.checkpoint()).best()==beam.best())
                    log.println("end\t$index\t${beam.best().joinToString(" ")}")
                }
            }
            check(game==RoomGameRepository(db).get(id))
        } finally { db.close() }
    }
}
