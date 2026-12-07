package dev.chessvision.app.data

import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.journal.EvidenceCodec
import dev.chessvision.app.journal.MeasuredInput
import dev.chessvision.app.recovery.SpeculativeMoveBeam
import dev.chessvision.app.recovery.WorkingObservationGate
import dev.chessvision.app.vision.BoardFit
import dev.chessvision.app.vision.BoardGeometry
import dev.chessvision.app.vision.Point
import dev.chessvision.app.video.ArchiveLiteObservations
import dev.chessvision.app.video.VideoHistory
import dev.chessvision.app.video.VideoLiteObservations
import dev.chessvision.app.video.LiteFrameEvidence
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.vision.LiteReviewEngine
import dev.chessvision.app.vision.NanoChessQEngine
import dev.chessvision.app.recovery.HistoricalMoveGraph
import dev.chessvision.app.session.GameHistory
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.io.File
import java.io.DataInputStream

/** Read-only replay of actual retained camera evidence through the installed working algorithm. */
class TwoRecordedGamesReplayTest {
    @Test fun inspectOlderLiteAtQueenMove() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("inspectOlderLite") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val gameId = "a010cab3-3680-4a6c-935f-f4885afb65c2"
        val clip = "chessvision-0e264f05-319b-4df2-ab10-ab73bb9b4768.mp4"
        val archive = FrameArchive.scan(context, gameId, clip)
        val anchor = requireNotNull(FrameArchive.anchor(context, gameId, clip))
        val prefix = "e4 e5 Nf3 Nc6 Bc4 Nf6 Ng5 d5 exd5 Nd4 d6 Qxd6 Nxf7 Qc5 Nxh8 Qxc4 d3"
        val expected = HistoricalMoveGraph.colors(GameHistory.replay(
            dev.chessvision.app.game.BayesianMoveTracker.START_FEN, "$prefix Qc6").fen)
        val times = listOf(195_000L, 202_000L, 206_000L, 210_000L, 220_000L, 230_000L, 240_000L)
        val rows = times.map { t -> archive.rows.minBy { kotlin.math.abs(it.elapsedMs - t) } }.distinctBy { it.elapsedMs }
        val result = JSONArray()
        NanoChessQEngine(context).use { geometry ->
            BitmapFactory.decodeFile(anchor.image.absolutePath)?.let { image ->
                try { geometry.seedArchivedAnchor(image, anchor.fit) } finally { image.recycle() }
            }
            LiteReviewEngine(context).use { lite ->
                val evidence = LiteFrameEvidence(lite, "targeted-lite")
                for ((index, row) in rows.withIndex()) {
                    val raw = requireNotNull(BitmapFactory.decodeFile(row.file.absolutePath))
                    val upright: Bitmap = if (row.rotation == 0) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height,
                        Matrix().apply { postRotate(row.rotation.toFloat()) }, true)
                    try {
                        val frame = evidence.read(upright, geometry.locate(raw, row.rotation), index + 1L,
                            row.elapsedMs, row.elapsedMs * 1_000_000, "targeted-lite")
                        val item = JSONObject().put("elapsedMs", row.elapsedMs).put("inputs", frame.inputs.size)
                        val reads = JSONArray()
                        for (input in frame.inputs) {
                            val p = input.probabilities ?: continue
                            val colors = WorkingObservationGate.colors(p)
                            fun group(square: Int): String {
                                val offset = square * 13
                                val vals = doubleArrayOf(p[offset].toDouble(),
                                    (1..6).sumOf { p[offset + it].toDouble() },
                                    (7..12).sumOf { p[offset + it].toDouble() })
                                val best = vals.indices.maxBy { vals[it] }
                                return "${".Wb"[best]}:${"%.4f".format(vals[best] / vals.sum())}"
                            }
                            val mismatches = colors?.let { c ->
                                val forward = c.indices.filter { c[it] != expected[it] }
                                val reverse = c.indices.filter { c[it] != expected[63 - it] }
                                if (forward.size <= reverse.size) forward else reverse
                            }
                            reads.put(JSONObject().put("name", input.pieceInput)
                                .put("c4", group(34)).put("c6", group(18))
                                .put("mismatches", mismatches?.size ?: -1)
                                .put("mismatchSquares", JSONArray(mismatches?.map { i ->
                                    "${'a' + i % 8}${8 - i / 8}"
                                } ?: emptyList<String>())))
                        }
                        item.put("reads", reads)
                        result.put(item)
                    } finally { if (upright !== raw) upright.recycle(); raw.recycle() }
                }
            }
        }
        File(context.filesDir, "diagnostic/older-lite-queen-move.json").apply {
            parentFile?.mkdirs(); writeText(result.toString(2))
        }
    }

    @Test fun replayOlderChessVisionVideoWithLite() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyOlderLite") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val gameId = "a010cab3-3680-4a6c-935f-f4885afb65c2"
        val clip = "chessvision-0e264f05-319b-4df2-ab10-ab73bb9b4768.mp4"
        val file = File(context.filesDir, "recordings/$clip")
        check(file.isFile)
        val output = File(context.filesDir, "diagnostic/older-video-lite-replay.json")
        output.parentFile?.mkdirs()
        val db = GameDatabase.open(context)
        try {
            val game = RoomGameRepository(db).get(gameId) ?: error("Missing game")
            val history = VideoHistory(game.startFen)
            val archive = ArchiveLiteObservations(context)
            val archived = archive.covers(gameId, clip, file)
            var frames = 0
            var lastMs = 0L
            val started = android.os.SystemClock.elapsedRealtime()
            fun progress(frame: dev.chessvision.app.recovery.RecoveryFrame) {
                frames++
                lastMs = frame.elapsedMs
                history.accept(frame)
                output.writeText(JSONObject().put("state", "RUNNING").put("archived", archived)
                    .put("frames", frames).put("lastMs", lastMs).put("status", history.status)
                    .put("provedThrough", history.provedThrough)
                    .put("plies", history.sans.size).put("sans", history.sans.joinToString(" ")).toString())
            }
            val end = if (archived) archive.read(gameId, clip, "read-only-lite-replay", { false }, progress = ::progress)
                else VideoLiteObservations(context).read(file, "read-only-lite-replay", { false }, consume = ::progress)
            history.finish()
            output.writeText(JSONObject().put("state", "FINISHED").put("archived", archived)
                .put("frames", frames).put("lastMs", lastMs).put("endPtsUs", end.ptsUs)
                .put("complete", end.complete).put("status", history.status)
                .put("provedThrough", history.provedThrough)
                .put("elapsedMs", android.os.SystemClock.elapsedRealtime() - started)
                .put("plies", history.sans.size).put("sans", history.sans.joinToString(" ")).toString(2))
        } finally {
            db.close()
        }
    }

    @Test fun replayBothChessVisionRecordings() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("verifyTwoRecordedGames") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val wide = InstrumentationRegistry.getArguments().getString("wideBeam") == "true"
        val protected = InstrumentationRegistry.getArguments().getString("protectDepths") == "true"
        val confirmedAnchor = InstrumentationRegistry.getArguments().getString("confirmedAnchor") == "true"
        val suffix = if (confirmedAnchor) "-anchored" else if (protected) "-protected" else if (wide) "-wide" else ""
        val output = File(context.filesDir, "diagnostic/two-recorded-games-replay$suffix.jsonl")
        output.parentFile?.mkdirs()
        output.writeText("")
        val branch = File(context.filesDir, "diagnostic/older-beam-branch$suffix.jsonl").apply { writeText("") }
        val expectedOlder = "e4 e5 Nf3 Nc6 Bc4 Nf6 Ng5 d5 exd5 Nd4 d6 Qxd6 Nxf7 Qc5 Nxh8 Qxc4 d3 Qc6 Nc3 Bg4 f3 Bxf3 gxf3 Nxf3+ Kf1 Ng4 Be3 Nxe3+ Kf2 Nxd1+ Raxd1".split(' ')
            .drop(if (confirmedAnchor) 13 else 0)
        fun compatibleCandidates(beam: SpeculativeMoveBeam): Pair<Int, Int> = DataInputStream(beam.checkpoint().inputStream()).use { input ->
            input.readInt(); input.readUTF()
            val count = input.readInt()
            val ranks = (0 until count).filter {
                input.readUTF()
                val sans = List(input.readInt()) { input.readUTF() }
                input.readDouble()
                val common = minOf(sans.size, expectedOlder.size)
                sans.take(common) == expectedOlder.take(common)
            }
            ranks.size to (ranks.firstOrNull()?.plus(1) ?: -1)
        }
        val db = GameDatabase.open(context)
        try {
            for (gameId in listOf(
                "a010cab3-3680-4a6c-935f-f4885afb65c2",
                "fd573fa9-7296-429d-915f-f99d57f5a482"
            )) {
                val run = db.journal().runs(gameId).single()
                val confirmed = if (confirmedAnchor) RoomGameRepository(db).get(gameId)!!.moves.map { it.san } else emptyList()
                val anchorFen = GameHistory.replay(run.startFen, confirmed.joinToString(" ")).fen
                val beam = SpeculativeMoveBeam(anchorFen,
                    width = if (wide) 256 else 64,
                    maxGenerated = if (wide) 100_000 else 20_000,
                    protectDepths = protected)
                val gate = WorkingObservationGate()
                var next = if (!confirmedAnchor) 1L else if (gameId.startsWith("a010")) 261L else 117L
                var frames = 0
                var measured = 0
                var settled = 0
                var updated = 0
                var budget = 0
                val started = android.os.SystemClock.elapsedRealtime()
                while (true) {
                    val page = db.journal().recoveryFrames(run.id, next, 64)
                    if (page.isEmpty()) break
                    for (frame in page) {
                        frames++
                        next = frame.sequence + 1
                        val inputs = frame.evidence?.let(EvidenceCodec::decode).orEmpty()
                        fun valid(input: MeasuredInput): Boolean {
                            val g = input.geometry
                            return input.probabilities != null && g.size == 12 && g.all(Double::isFinite) &&
                                BoardGeometry.inFrame(BoardFit((0..3).map {
                                    Point(g[4 + 2 * it], g[5 + 2 * it])
                                }, input.inliers, input.sigma), input.width, input.height)
                        }
                        val input = inputs.getOrNull(frame.selectedInput)?.takeIf(::valid)
                            ?: inputs.firstOrNull { it.source == "primary" && valid(it) }
                            ?: inputs.firstOrNull(::valid)
                        if (input != null) measured++
                        val p = gate.offer(input?.probabilities, frame.elapsedMs) ?: continue
                        settled++
                        when (beam.observe(p).status) {
                            SpeculativeMoveBeam.Status.UPDATED -> {
                                updated++
                                if (gameId.startsWith("a010")) branch.appendText(JSONObject()
                                    .put("sequence", frame.sequence).put("videoOffsetMs", frame.videoOffsetMs)
                                    .put("compatible", compatibleCandidates(beam).first)
                                    .put("bestCompatibleRank", compatibleCandidates(beam).second)
                                    .put("best", beam.best().joinToString(" ")).toString() + "\n")
                            }
                            SpeculativeMoveBeam.Status.BUDGET_EXHAUSTED -> budget++
                            SpeculativeMoveBeam.Status.NO_OBSERVATION -> Unit
                        }
                    }
                    output.appendText(JSONObject().put("gameId", gameId).put("interim", true)
                        .put("frames", frames).put("measured", measured).put("settled", settled)
                        .put("updated", updated).put("budget", budget)
                        .put("plies", beam.best().size).put("sans", beam.best().joinToString(" "))
                        .toString() + "\n")
                }
                output.appendText(JSONObject().put("gameId", gameId).put("interim", false)
                    .put("frames", frames).put("measured", measured).put("settled", settled)
                    .put("updated", updated).put("budget", budget)
                    .put("alternatives", beam.alternativeCount())
                    .put("elapsedMs", android.os.SystemClock.elapsedRealtime() - started)
                    .put("plies", beam.best().size).put("sans", beam.best().joinToString(" "))
                    .toString() + "\n")
            }
        } finally {
            db.close()
        }
    }
}
