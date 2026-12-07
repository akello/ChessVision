package dev.chessvision.app.journal

import dev.chessvision.app.game.BayesianMoveTracker
import java.io.*

/** Raw measured inputs, including rejected alternatives. No expected piece labels are stored here. */
data class MeasuredInput(val source: String, val pieceInput: String, val geometrySource: String,
    val sigma: Double, val inliers: Int, val width: Int, val height: Int, val rotation: Int,
    val geometry: DoubleArray, val probabilities: FloatArray?)

data class FrameEvidence(val sequence: Long, val elapsedMs: Long, val wallMs: Long,
    val imageTimestampNs: Long, val kind: String, val before: BayesianMoveTracker.Snapshot,
    val after: BayesianMoveTracker.Snapshot?, val inputs: List<MeasuredInput>, val selectedInput: Int,
    val videoFile: String? = null, val videoOffsetMs: Long? = null, val droppedCount: Int = 0, val historyEpoch: Long = 0,
    val chainContextElapsedMs: Long? = null)

data class ProtocolIssue(val id: String, val startedAtMs: Long, val endedAtMs: Long?,
    val reason: String, val anchorMoves: String, val anchorFen: String, val state: String = "OPEN", val startSequence: Long? = null,
    val chainContextElapsedMs: Long? = null)
data class JournalSummary(val frames: Long = 0, val bytes: Long = 0, val revisions: Long = 0,
    val limited: Boolean = false, val issues: List<ProtocolIssue> = emptyList())

object EvidenceCodec {
    const val VERSION = 1
    fun encode(inputs: List<MeasuredInput>): ByteArray {
        require(inputs.size <= 12)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(VERSION); out.writeInt(inputs.size)
            for (input in inputs) {
                out.writeUTF(input.source); out.writeUTF(input.pieceInput); out.writeUTF(input.geometrySource)
                out.writeDouble(input.sigma); out.writeInt(input.inliers)
                out.writeInt(input.width); out.writeInt(input.height); out.writeInt(input.rotation)
                require(input.geometry.size <= 16)
                out.writeInt(input.geometry.size); input.geometry.forEach(out::writeDouble)
                val p = input.probabilities
                require(p == null || p.size == 832 && p.all { it.isFinite() })
                out.writeBoolean(p != null)
                p?.forEach { out.writeInt(it.toRawBits()) }
            }
        }
        return bytes.toByteArray()
    }
    fun decode(bytes: ByteArray): List<MeasuredInput> = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        require(input.readInt() == VERSION)
        val count = input.readInt(); require(count in 0..12)
        val result = List(count) {
            val source = input.readUTF(); val piece = input.readUTF(); val geometrySource = input.readUTF()
            val sigma = input.readDouble(); val inliers = input.readInt()
            val width = input.readInt(); val height = input.readInt(); val rotation = input.readInt()
            val size = input.readInt(); require(size in 0..16)
            val geometry = DoubleArray(size) { input.readDouble() }
            val p = if (input.readBoolean()) {
                // ByteArrayInputStream exposes the exact remaining byte count. A bulk
                // big-endian view avoids 3328 synchronized byte reads per tensor.
                val length=832*4
                if(input.available()<length) throw EOFException()
                FloatArray(832).also { values ->
                    java.nio.ByteBuffer.wrap(bytes,bytes.size-input.available(),length)
                        .order(java.nio.ByteOrder.BIG_ENDIAN).asFloatBuffer().get(values)
                    check(input.skipBytes(length)==length)
                }
            } else null
            require(p == null || p.all { it.isFinite() })
            MeasuredInput(source, piece, geometrySource, sigma, inliers, width, height, rotation, geometry, p)
        }
        require(input.available() == 0)
        result
    }
}

/** Bounded, thread-safe handoff. Dropped frames become an explicit marker, never stale evidence. */
class EvidenceInbox(private val capacity: Int = 32) {
    private var token: String? = null
    private val frames = ArrayList<FrameEvidence>()
    private var loss: FrameEvidence? = null
    init { require(capacity > 0) }
    @Synchronized fun activate(value: String?) { check(frames.isEmpty() && loss == null); token = value }
    @Synchronized fun switchTo(value: String?): List<FrameEvidence> { val old = drain(); token = value; return old }
    @Synchronized fun offer(value: String, frame: FrameEvidence): Boolean {
        if (value != token) return false
        if (frames.size >= capacity) {
            loss = frame.copy(before = loss?.before ?: frame.before, wallMs = loss?.wallMs ?: frame.wallMs, kind = "QUEUE_OVERFLOW", inputs = emptyList(), selectedInput = -1,
                after = null, droppedCount = (loss?.droppedCount ?: 0) + 1)
            return false
        }
        frames += frame
        return true
    }
    @Synchronized fun drain(): List<FrameEvidence> {
        val batch = (frames + listOfNotNull(loss)).sortedBy { it.sequence }
        frames.clear(); loss = null
        return batch
    }
}

/** Visibility recovery closes an interval, but never proves the missing move sequence. */
class DisputeTracker(private val runId: String, private val delayMs: Long = 2000) {
    private var pending: FrameEvidence? = null
    private var issue: ProtocolIssue? = null
    private var last: FrameEvidence? = null
    fun fork() = DisputeTracker(runId, delayMs).also { it.pending = pending; it.issue = issue; it.last = last }
    fun observe(frame: FrameEvidence): List<ProtocolIssue> {
        if (frame.kind == "STALE_HISTORY") return emptyList()
        val updates = mutableListOf<ProtocolIssue>()
        val previous = last
        val gap = previous != null && (frame.elapsedMs - previous.elapsedMs > 3000 || frame.sequence > previous.sequence + 1)
        val bad = frame.kind !in setOf("CONSISTENT", "ALIGNING")
        if (gap && issue == null) {
            val anchor = pending ?: requireNotNull(previous)
            issue = ProtocolIssue("$runId:gap:${frame.sequence}", anchor.wallMs, null,
                pending?.kind ?: "FRAME_GAP", anchor.before.moves, anchor.before.fen, startSequence=anchor.sequence,
                chainContextElapsedMs=anchor.chainContextElapsedMs)
            updates += issue!!
        }
        if (bad) {
            if (pending == null) pending = frame
            val start = requireNotNull(pending)
            val immediate = frame.droppedCount > 0 || frame.kind in setOf("EVIDENCE_LIMIT", "JOURNAL_WRITE_FAILED", "CAMERA_ERROR")
            if (issue == null && (immediate || frame.elapsedMs - start.elapsedMs >= delayMs)) {
                issue = ProtocolIssue("$runId:${start.sequence}", start.wallMs, null, start.kind, start.before.moves, start.before.fen, startSequence=start.sequence,
                    chainContextElapsedMs=start.chainContextElapsedMs)
                updates += issue!!
            }
        } else {
            issue?.let { updates += it.copy(endedAtMs = frame.wallMs, state = "UNRESOLVED") }
            pending = null; issue = null
        }
        last = frame
        return updates
    }
    fun end(wallMs: Long): List<ProtocolIssue> {
        // Even a short terminal loss has no later evidence: preserve it for review.
        val active = issue ?: pending?.let { ProtocolIssue("$runId:${it.sequence}", it.wallMs, null, it.kind, it.before.moves, it.before.fen, startSequence=it.sequence,
            chainContextElapsedMs=it.chainContextElapsedMs) }
        pending = null; issue = null
        return listOfNotNull(active?.copy(endedAtMs = wallMs, state = "UNRESOLVED"))
    }
}
