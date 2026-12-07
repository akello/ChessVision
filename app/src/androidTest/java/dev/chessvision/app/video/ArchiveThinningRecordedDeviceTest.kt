package dev.chessvision.app.video

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.camera.*
import dev.chessvision.app.data.*
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.session.*
import java.io.*
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.Assume.assumeTrue

/** Copies images/indexes into an isolated root; original JPEGs/MP4 are read-only. */
class ArchiveThinningRecordedDeviceTest {
    @Test fun compareOriginalAndThinnedJpegsOnThe75PlyGame() {
        val args=InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("thinningAudit")=="true")
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val gameId="041e3a23-40fb-4e6a-ac5c-44401334009c"
        val clip="chessvision-0cd7e886-52c9-4a28-99f3-dba97552bd0c.mp4"
        val source=FrameArchive.scan(context,gameId,clip)
        val reportDir=File(context.filesDir,"thinning-audit").apply { mkdirs() }
        val cases=args.getString("budgets")?.split(",")?.map(String::toInt) ?: listOf(4096,256,64)
        val reports=JSONArray()
        for(mib in cases) {
            val sandbox=File(reportDir,"case-$mib").apply { mkdirs() }
            val wrapped=object:ContextWrapper(context) {
                override fun getFilesDir()=sandbox
                override fun getApplicationContext():Context=this
            }
            val directory=File(sandbox,"frame-archives/$gameId/${clip.removeSuffix(".mp4")}").apply { mkdirs() }
            val original=File(context.filesDir,"frame-archives/$gameId/${clip.removeSuffix(".mp4")}")
            val limit=mib*1024L*1024
            val retained=mutableListOf<ArchiveRetention.Entry>()
            var count=0L
            for(row in source.rows) {
                val entry=ArchiveRetention.Entry(row.sequence,row.elapsedMs,row.file.length())
                if(count+entry.bytes>limit) {
                    val victims=ArchiveRetention.evictions(retained+entry,limit*85/100)
                    victims.forEach { if(retained.remove(it)) count-=it.bytes }
                }
                if(count+entry.bytes<=limit) { retained+=entry;count+=entry.bytes }
            }
            val keep=retained.map { it.sequence }.toSet()
            val index=File(directory,"frames.tsv")
            index.bufferedWriter().use { out ->
                out.appendLine("sequence\tvideoOffsetMs\tcaptureElapsedMs\ttimestampNs\trotation\tname\tbytes")
                for(row in source.rows) {
                    out.appendLine("${row.sequence}\t${row.elapsedMs}\t${row.captureElapsedMs}\t${row.timestampNs}\t${row.rotation}\t${row.file.name}\t${row.file.length()}")
                    if(row.sequence in keep) {
                        val target=File(directory,row.file.name)
                        if(!target.exists()) row.file.copyTo(target)
                    } else out.appendLine("EVICT\t${row.sequence}")
                }
            }
            for(name in listOf("anchor.png","anchor.json")) File(original,name).takeIf { it.isFile }?.let { f ->
                val target=File(directory,name);if(!target.exists()) f.copyTo(target)
            }
            val video=File(sandbox,"recordings/$clip");video.parentFile!!.mkdirs()
            if(!video.exists()) File(context.filesDir,"recordings/$clip").copyTo(video)
            val scan=FrameArchive.scan(wrapped,gameId,clip)
            check(scan.malformedRows==0)
            val selector=ArchiveLiteObservations(wrapped)
            val selected=selector.select(scan.rows,FrameArchive.anchor(wrapped,gameId,clip))
            val entry=JSONObject().put("budgetMiB",mib).put("originalRows",source.rows.size)
                .put("originalMalformed",source.malformedRows).put("remaining",scan.rows.size).put("bytes",count)
                .put("firstMs",scan.rows.first().elapsedMs).put("lastMs",scan.rows.last().elapsedMs)
                .put("maxGapMs",scan.rows.zipWithNext().maxOf { (a,b)->b.elapsedMs-a.elapsedMs })
                .put("retainedTimes",JSONArray(scan.rows.map { it.elapsedMs }))
                .put("selected",selected.size).put("selectedTimes",JSONArray(selected.map { scan.rows[it].elapsedMs }))
            reports.put(entry);File(reportDir,"plan.json").writeText(reports.toString(2))
            if(args.getString("planOnly")=="true") { sandbox.deleteRecursively();continue }
            val name="thin-${UUID.randomUUID()}.db"
            val originalDb=context.getDatabasePath("chessvision.db")
            originalDb.copyTo(context.getDatabasePath(name))
            File(originalDb.path+"-wal").takeIf { it.isFile }?.copyTo(File(context.getDatabasePath(name).path+"-wal"))
            val db=Room.databaseBuilder(context,GameDatabase::class.java,name).build()
            val started=SystemClock.elapsedRealtime()
            try {
                val game=requireNotNull(RoomGameRepository(db).get(gameId))
                val store=VideoAnalysisStore(db);val pass=store.start(game,video)
                val measurements=File(reportDir,"measurements-$mib.bin")
                if(args.getString("reuseMeasured")=="true" && measurements.isFile) {
                    DataInputStream(measurements.inputStream().buffered()).use { input ->
                        check(input.readInt()==1)
                        while(true) {
                            val seq=try { input.readLong() } catch(e:EOFException) { break }
                            val elapsed=input.readLong();val timestamp=input.readLong()
                            val raw=ByteArray(input.readInt());input.readFully(raw)
                            store.append(pass.id,dev.chessvision.app.recovery.RecoveryFrame(seq,elapsed,timestamp,EvidenceCodec.decode(raw),pass.id))
                        }
                    }
                } else DataOutputStream(measurements.outputStream().buffered()).use { out ->
                    out.writeInt(1)
                    selector.read(gameId,clip,pass.id,{SystemClock.elapsedRealtime()-started>25*60_000}) { frame ->
                        store.append(pass.id,frame)
                        out.writeLong(frame.sequence);out.writeLong(frame.elapsedMs);out.writeLong(frame.imageTimestampNs)
                        val raw=EvidenceCodec.encode(frame.inputs);out.writeInt(raw.size);out.write(raw);out.flush()
                        File(reportDir,"progress.json").writeText(JSONObject().put("budgetMiB",mib)
                            .put("sequence",frame.sequence).put("ptsMs",frame.elapsedMs).put("elapsedMs",SystemClock.elapsedRealtime()-started).toString())
                    }
                }
                store.finish(pass.id,"WORKING_REPLAY_MEASUREMENTS",false)
                entry.put("measureMs",SystemClock.elapsedRealtime()-started)
                val replayStarted=SystemClock.elapsedRealtime()
                val result=WorkingPostGameRecovery(wrapped,db).analyze(game,{SystemClock.elapsedRealtime()-replayStarted>240_000},measureMissing=false)
                entry.put("replayMs",SystemClock.elapsedRealtime()-replayStarted).put("sans",result.sans.joinToString(" "))
                    .put("plies",result.sans.size).put("saved",result.saved)
                // Evaluation reference read AFTER model inference and replay.
                val expected=InstrumentationRegistry.getInstrumentation().context.assets.open("rollback/latest-expected.san")
                    .bufferedReader().use { it.readText().trim().split(" ") }
                entry.put("exact75",result.sans==expected).put("matchingPrefix",result.sans.zip(expected).takeWhile { it.first==it.second }.size)
                File(reportDir,"result-$mib.pgn").writeText(GameExport.workingBundle(game,listOf(WorkingPgnCandidate(result.sans,"replay",0,0,scan.rows.last().elapsedMs))).text)
            } catch(e:Exception) { entry.put("error",e.toString()) }
            finally { db.close();context.deleteDatabase(name);File(reportDir,"results.json").writeText(reports.toString(2));sandbox.deleteRecursively() }
        }
    }
}
