package dev.chessvision.app.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Process
import android.util.Log
import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.Point
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Bounded camera-image archive with indexed temporal thinning for later historical review.
 * Image copies are queued independently of Nano inference; failures never block the camera. */
class FrameArchive(private val context: Context, private val gameId: String, private val clipName: String,
    private val limit: Long = dev.chessvision.app.storage.StoragePolicy.read(context).imagesBytes) : AutoCloseable {
    data class Row(val sequence: Long, val elapsedMs: Long, val captureElapsedMs: Long?, val timestampNs: Long,
        val rotation: Int, val file: File)
    data class Scan(val rows: List<Row>, val limited: Boolean, val missingSequences: Long,
        val droppedByQueue: Long, val malformedRows: Int, val evictedFrames: Int = 0,
        val droppedIntervals: List<LongRange> = emptyList())

    private val directory = File(context.filesDir, "frame-archives/$gameId/${clipName.removeSuffix(".mp4")}")
    private val index = File(directory, "frames.tsv")
    private val selector = FrameSamplePolicy()
    private val moveFrames=java.util.concurrent.ConcurrentHashMap<Int,Long>()
    private val worker = Executors.newSingleThreadExecutor()
    private var pending = 0
    private var closed = false
    private var sequence = 0L
    private var droppedStart: Long? = null
    private var droppedEnd = 0L
    private var bytes = 0L // worker only
    private var limited = false // worker only
    private val retained=mutableListOf<ArchiveRetention.Entry>()
    private var anchorOffered = false

    init {
        require(limit>0 && gameId.matches(Regex("[a-zA-Z0-9-]+")) && clipName.matches(Regex("[a-zA-Z0-9-.]+")))
        directory.mkdirs()
        require(index.createNewFile()) { "Archive already exists" }
        index.writeText("sequence\tvideoOffsetMs\tcaptureElapsedMs\ttimestampNs\trotation\tname\tbytes\n")
        writers.computeIfAbsent(gameId) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.add(this)
    }

    @Synchronized fun offer(bitmap: Bitmap, elapsedMs: Long, timestampNs: Long, rotation: Int,
        captureElapsedMs: Long = android.os.SystemClock.elapsedRealtime(),measured:Boolean=false) {
        if (closed || elapsedMs < 0 || timestampNs <= 0) return
        val number = ++sequence
        val gray = IntArray(256) { i ->
            val color = bitmap.getPixel(i % 16 * bitmap.width / 16, i / 16 * bitmap.height / 16)
            (((color shr 16) and 255) + ((color shr 8) and 255) + (color and 255)) / 3
        }
        if (!selector.accept(elapsedMs, gray) && !measured) return
        if (pending >= 4) {
            if(droppedStart==null) droppedStart=number
            droppedEnd=number
            return
        }
        val dropped=droppedStart?.let { it to droppedEnd }
        droppedStart=null
        val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        pending++
        worker.execute {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            try {
                if(dropped!=null) appendDrop(dropped)
                save(number, elapsedMs, captureElapsedMs, timestampNs, rotation, copy)
            }
            catch (error: Exception) { Log.w("ChessVision", "FRAME_ARCHIVE_WRITE_FAILED", error) }
            finally { copy.recycle(); synchronized(this) { pending-- } }
        }
    }

    /** Preserve one exact, already visually verified live frame. The historical reader
     * checks its grid again before using it as an LK/ORB reference. */
    @Synchronized fun offerAnchor(bitmap: Bitmap, rotation: Int, fit: BoardFit) {
        if (closed || anchorOffered || !BoardGeometry.goodFit(fit) || rotation !in listOf(0,90,180,270)) return
        anchorOffered = true
        val upright = if (rotation == 0) bitmap.copy(Bitmap.Config.ARGB_8888,false) else
            Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,
                Matrix().apply { postRotate(rotation.toFloat()) },true)
        worker.execute {
            try {
                val factor=minOf(1.0,1280.0/maxOf(upright.width,upright.height))
                val width=(upright.width*factor).toInt().coerceAtLeast(1)
                val height=(upright.height*factor).toInt().coerceAtLeast(1)
                val scaled=if(width==upright.width && height==upright.height) upright else
                    Bitmap.createScaledBitmap(upright,width,height,true)
                try {
                    val xScale=width.toDouble()/upright.width
                    val yScale=height.toDouble()/upright.height
                    val scaledFit=fit.copy(corners=fit.corners.map { Point(it.x*xScale,it.y*yScale) })
                    if(!BoardGeometry.inFrame(scaledFit,width,height)) return@execute
                    val image=File(directory,"anchor.png")
                    val imageTemp=File(directory,"anchor.png.tmp")
                    val info=File(directory,"anchor.json")
                    val infoTemp=File(directory,"anchor.json.tmp")
                    try {
                        FileOutputStream(imageTemp).use { check(scaled.compress(Bitmap.CompressFormat.PNG,100,it)) }
                        infoTemp.writeText(JSONObject().apply {
                            put("width",width);put("height",height)
                            put("inliers",scaledFit.inliers);put("sigma",scaledFit.sigma)
                            put("corners",JSONArray(scaledFit.corners.map { JSONArray(listOf(it.x,it.y)) }))
                        }.toString())
                        check(imageTemp.renameTo(image))
                        check(infoTemp.renameTo(info))
                        bytes += image.length()+info.length()
                    } finally { imageTemp.delete();infoTemp.delete() }
                } finally { if(scaled!==upright) scaled.recycle() }
            } catch(error:Exception) { Log.w("ChessVision","FRAME_ARCHIVE_ANCHOR_FAILED",error) }
            finally { upright.recycle() }
        }
    }

    private fun save(number: Long, elapsedMs: Long, captureElapsedMs: Long, timestampNs: Long, rotation: Int, bitmap: Bitmap) {
        val scale = minOf(1.0, 1280.0 / maxOf(bitmap.width, bitmap.height))
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        val image = if (width == bitmap.width && height == bitmap.height) bitmap else
            Bitmap.createScaledBitmap(bitmap, width, height, true)
        val data = try { ByteArrayOutputStream().use { output ->
            check(image.compress(Bitmap.CompressFormat.JPEG, 92, output)); output.toByteArray()
        } } finally { if (image !== bitmap) image.recycle() }
        if(bytes+data.size>limit) {
            val overhead=(bytes-retained.sumOf { it.bytes }).coerceAtLeast(0)
            val victims=ArchiveRetention.evictions(retained+ArchiveRetention.Entry(number,elapsedMs,data.size.toLong()),(limit*85/100-overhead).coerceAtLeast(0),
                moveFrames.values.toSet())
            // Publish eviction markers before removing files. A crash can leave
            // an unused JPEG, but never a dangling observation presented as valid.
            FileOutputStream(index,true).use { out -> victims.forEach { out.write("EVICT\t${it.sequence}\n".toByteArray()) } }
            for(victim in victims) {
                val file=File(directory,"%08d.jpg".format(victim.sequence))
                if(!file.exists() || file.delete()) { bytes-=victim.bytes;retained.remove(victim) }
            }
        }
        if (bytes + data.size > limit || directory.usableSpace < dev.chessvision.app.storage.StoragePolicy.RESERVE) {
            if(!limited) FileOutputStream(index, true).use { it.write("LIMIT\t$number\t$elapsedMs\n".toByteArray()) }
            limited=true
            return
        }
        val name = "%08d.jpg".format(number)
        val target = File(directory, name)
        val temporary = File(directory, "$name.tmp")
        try {
            temporary.writeBytes(data)
            check(temporary.renameTo(target))
            FileOutputStream(index, true).use { it.write("$number\t$elapsedMs\t$captureElapsedMs\t$timestampNs\t$rotation\t$name\t${data.size}\n".toByteArray()) }
            bytes += data.size
            retained+=ArchiveRetention.Entry(number,elapsedMs,data.size.toLong(),timestampNs)
        } catch (error: Exception) { target.delete(); throw error }
        finally { temporary.delete() }
    }

    private fun appendDrop(range: Pair<Long,Long>) {
        FileOutputStream(index,true).use { it.write("DROP\t${range.first}\t${range.second}\n".toByteArray()) }
    }

    @Synchronized override fun close() {
        if(closed) return
        closed=true
        droppedStart?.let { start -> val range=start to droppedEnd
            worker.execute { runCatching { appendDrop(range) }.onFailure { Log.w("ChessVision","FRAME_ARCHIVE_DROP_MARKER_FAILED",it) } }
        }
        worker.execute { writers[gameId]?.remove(this) }
        worker.shutdown()
    }
    /** For offline readers and tests; never call from the camera or UI thread. */
    fun awaitClosed(timeoutMs:Long):Boolean = worker.awaitTermination(timeoutMs,TimeUnit.MILLISECONDS)

    fun rows(): List<Row> = scan(context,gameId,clipName).rows

    companion object {
        private val writers=java.util.concurrent.ConcurrentHashMap<String,MutableSet<FrameArchive>>()
        fun preferMove(gameId:String,clipName:String,ply:Int,timestampNs:Long) {
            if(timestampNs<=0 || ply<0) return
            writers[gameId]?.forEach { writer ->
                if(writer.clipName==clipName) writer.moveFrames[ply]=timestampNs
            }
        }
        fun awaitForGame(gameId:String,timeoutMs:Long=15_000):Boolean {
            val end=android.os.SystemClock.elapsedRealtime()+timeoutMs
            for(writer in writers[gameId]?.toList().orEmpty()) {
                val remaining=end-android.os.SystemClock.elapsedRealtime()
                if(remaining<=0 || !writer.awaitClosed(remaining)) return false
            }
            return true
        }
        data class Anchor(val image:File,val fit:BoardFit)
        fun anchor(context:Context,gameId:String,clipName:String):Anchor? {
            require(gameId.matches(Regex("[a-zA-Z0-9-]+")) && clipName.matches(Regex("[a-zA-Z0-9-.]+")))
            val directory=File(context.filesDir,"frame-archives/$gameId/${clipName.removeSuffix(".mp4")}")
            val image=File(directory,"anchor.png")
            val info=File(directory,"anchor.json")
            if(!image.isFile || !info.isFile) return null
            return runCatching {
                val json=JSONObject(info.readText())
                val corners=json.getJSONArray("corners")
                val fit=BoardFit((0 until corners.length()).map { i ->
                    val pair=corners.getJSONArray(i);Point(pair.getDouble(0),pair.getDouble(1))
                },json.getInt("inliers"),json.getDouble("sigma"))
                if(!BoardGeometry.goodFit(fit)) return null
                Anchor(image,fit)
            }.getOrNull()
        }
        /** Read-only after process restart. Invalid rows are reported, never used as evidence. */
        fun scan(context: Context, gameId: String, clipName: String): Scan {
            require(gameId.matches(Regex("[a-zA-Z0-9-]+")) && clipName.matches(Regex("[a-zA-Z0-9-.]+")))
            val directory=File(context.filesDir,"frame-archives/$gameId/${clipName.removeSuffix(".mp4")}")
            val index=File(directory,"frames.tsv")
            if(!index.isFile) return Scan(emptyList(),false,0,0,0)
            val rows=mutableListOf<Row>()
            var limited=false;var missing=0L;var dropped=0L;var malformed=0
            val drops=mutableListOf<LongRange>()
            val lines=index.readLines().drop(1)
            val evicted=lines.filter { it.startsWith("EVICT\t") }.mapNotNull { it.substringAfter('\t').toLongOrNull() }.toSet()
            for(line in lines) {
                if(line.startsWith("EVICT\t")) {
                    if(line.substringAfter('\t').toLongOrNull()?.let { it>0 }!=true) malformed++
                    continue
                }
                if(line.startsWith("LIMIT\t")) { limited=true;continue }
                if(line.startsWith("DROP\t")) {
                    val parts=line.split('\t')
                    val first=parts.getOrNull(1)?.toLongOrNull()
                    val last=parts.getOrNull(2)?.toLongOrNull()
                    if(parts.size==3 && first!=null && last!=null && first>0 && last>=first) {
                        dropped+=last-first+1;drops+=first..last
                    }
                    else malformed++
                    continue
                }
                val cells=line.split('\t')
                val modern=cells.size==7
                val sequence=cells.getOrNull(0)?.toLongOrNull()
                val elapsed=cells.getOrNull(1)?.toLongOrNull()
                val capture=if(modern) cells.getOrNull(2)?.toLongOrNull() else null
                val timestamp=cells.getOrNull(if(modern) 3 else 2)?.toLongOrNull()
                val rotation=cells.getOrNull(if(modern) 4 else 3)?.toIntOrNull()
                val name=cells.getOrNull(if(modern) 5 else 4)
                val size=cells.getOrNull(if(modern) 6 else 5)?.toLongOrNull()
                if(cells.size !in setOf(6,7) || sequence==null || sequence<=0 || elapsed==null || elapsed<0 ||
                    (modern && (capture==null || capture<=0)) || timestamp==null || timestamp<=0 || rotation !in listOf(0,90,180,270) ||
                    name==null || !name.matches(Regex("[0-9]+\\.jpg")) || size==null || size<=0 ||
                    (rows.isNotEmpty() && (sequence<=rows.last().sequence || elapsed<=rows.last().elapsedMs || timestamp<=rows.last().timestampNs ||
                        (capture!=null && rows.last().captureElapsedMs!=null && capture<requireNotNull(rows.last().captureElapsedMs))))) {
                    malformed++;continue
                }
                if(sequence in evicted) continue
                val file=File(directory,name)
                if(!file.isFile || file.length()!=size) { malformed++;continue }
                missing+=(sequence-(rows.lastOrNull()?.sequence ?: 0L)-1).coerceAtLeast(0)
                rows+=Row(sequence,elapsed,capture,timestamp,requireNotNull(rotation),file)
            }
            return Scan(rows,limited,missing,dropped,malformed,evicted.size,
                ArchiveDropIntervals.map(rows.map { it.sequence to it.elapsedMs },drops))
        }
    }
}
