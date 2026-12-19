package dev.chessvision.app.session

import dev.chessvision.app.game.BayesianMoveTracker
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class ExportFormat(val extension: String) { PGN("pgn"), FEN("fen"), WORKING_PGN("pgn") }
data class ExportPayload(val name: String, val text: String)

/** Formatting only: move legality, canonical SAN and FEN come from Chesslib through GameHistory. */
object GameExport {
    fun inferredFromPly(game:SavedGame,revisions:List<dev.chessvision.app.data.HistoryRevisionRow>):Int? {
        val current=game.moves.map { it.san }
        return revisions.filter { it.origin.startsWith("RECOVERY_V6_VIDEO_INFERRED") }.mapNotNull { revision ->
            val after=GameHistory.sans(revision.afterMoves)
            if(after.size<=current.size && current.take(after.size)==after)
                GameHistory.sans(revision.beforeMoves).size else null
        }.minOrNull()
    }
    /** Separate multi-game PGN: one game for each distinct working history.
     * Each line is legal, but only the verified prefix is a confirmed record. */
    fun workingBundle(game:SavedGame,candidates:List<WorkingPgnCandidate>,
        zone:ZoneId=ZoneId.systemDefault(),inferredFromPly:Int?=null):ExportPayload {
        val verifiedPrefix=minOf(verifiedPrefixCount(game),inferredFromPly ?: Int.MAX_VALUE)
        val confirmed=game.moves.map { it.san }
        val distinct=candidates.filter { it.reviewFen!=null || it.sans.take(confirmed.size)==confirmed && it.sans.size>confirmed.size }
            .sortedWith(WorkingPgnCandidate.presentationOrder)
            .distinctBy { it.reviewFen to it.sans }
        val fallback=WorkingPgnCandidate(if(inferredFromPly!=null) confirmed else confirmed.take(verifiedPrefix),
            if(inferredFromPly!=null) "video-inferred" else "no-working-continuation",0,0,0)
        val pages=(distinct.ifEmpty { listOf(fallback) }).mapIndexed { index,candidate ->
            val start=candidate.reviewFen ?: game.startFen
            val verified=if(candidate.reviewFen==null) verifiedPrefix else 0
            val observation=GameHistory.replay(start,candidate.sans.joinToString(" "))
            val snapshot=GameHistory.withObservation(game.copy(startFen=start,moves=emptyList(),uncertainties=emptyList(),result=if(candidate.reviewFen!=null || candidate.source=="replay" || candidate.source.startsWith("hint-")) game.result else "*",
                provisionalSan=null),observation,game.updatedAtMs)
            val plain=create(snapshot,ExportFormat.PGN,zone).text
            val tags="[ChessVisionWorking \"${index+1}/${distinct.size.coerceAtLeast(1)}\"]\n"+
                "[ChessVisionSource \"${candidate.source}\"]\n"+
                "[ChessVisionVerifiedPlies \"$verified\"]\n"+
                "[ChessVisionVideoCheckpointPlies \"${candidate.checkpointPlies}\"]\n"+
                "[ChessVisionAlternatives \"${candidate.alternatives}\"]\n"
            val note=if(distinct.isEmpty() && inferredFromPly==null)
                "{ChessVision: no longer working continuation was saved; only the verified prefix is shown.}\n"
            else if(distinct.isEmpty())
                "{ChessVision: video-inferred working history. Moves after ply $verified may be wrong.}\n"
            else "{ChessVision: working hypothesis, not a verified game. Moves after ply $verified may be wrong; " +
                (if(candidate.source=="live-lite") "delayed Lite camera frames" else if(candidate.source=="live-independent") "independent camera history" else if(candidate.reviewFen!=null) "independent video reconstruction" else if(candidate.source.startsWith("video:")) "video checkpoint through ply ${candidate.checkpointPlies}"
                    else if(candidate.source.startsWith("hint-")) "user supplied move at ply ${candidate.source.removePrefix("hint-")}"
                    else if(candidate.source=="before-hint") "working version before the user hint"
                    else if(candidate.source.endsWith("replay")) "revised historical working hypothesis" else "live camera hypothesis") + "; source ${candidate.source}.}\n"
            plain.replaceFirst("\n\n","\n$tags\n$note")
        }
        val standard=create(game,ExportFormat.PGN,zone)
        return ExportPayload(standard.name.removeSuffix(".pgn")+"-working.pgn",pages.joinToString("\n"))
    }

    fun videoDraft(game:SavedGame,sans:List<String>,zone:ZoneId=ZoneId.systemDefault()):ExportPayload {
        require(sans.size>game.moves.size && sans.take(game.moves.size)==game.moves.map { it.san })
        val observation=GameHistory.replay(game.startFen,sans.joinToString(" "))
        val draft=GameHistory.withObservation(game.copy(uncertainties=emptyList(),result="*",provisionalSan=null),
            observation,game.updatedAtMs)
        val payload=create(draft,ExportFormat.PGN,zone)
        val note="{ChessVision: ходов по видео ${sans.size}; исходный журнал содержит спор. Это рабочий протокол, требующий проверки.}"
        return payload.copy(name=payload.name.removeSuffix(".pgn")+"-video-draft.pgn",
            text=payload.text.replaceFirst("\n\n","\n\n$note\n"))
    }
    fun verifiedPrefixCount(game: SavedGame): Int {
        val sans = game.moves.map { it.san }
        return game.uncertainties.filter { dev.chessvision.app.journal.blocksProtocol(it.state) }.minOfOrNull { issue ->
            val anchor = GameHistory.sans(issue.anchorMoves)
            sans.zip(anchor).takeWhile { (a, b) -> a == b }.size
        } ?: sans.size
    }
    fun create(game: SavedGame, format: ExportFormat, zone: ZoneId = ZoneId.systemDefault(),
        inferredFromPly:Int?=null): ExportPayload {
        val pending = game.uncertainties.filter { dev.chessvision.app.journal.blocksProtocol(it.state) }
        var confirmed = game.snapshot()
        val stamp = Instant.ofEpochMilli(game.createdAtMs).atZone(zone)
        val name = "chessvision-${stamp.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}-${game.id.take(8)}.${format.extension}"
        if (format == ExportFormat.FEN) return ExportPayload(name, confirmed.fen + "\n")
        val result = if (pending.isEmpty()) game.result else "*"
        if (pending.isNotEmpty()) confirmed = GameHistory.replay(game.startFen,
            game.moves.take(verifiedPrefixCount(game)).joinToString(" ") { it.san })
        require(game.result in setOf("*", "1-0", "0-1", "1/2-1/2"))
        val tags = linkedMapOf("Event" to "ChessVision", "Site" to "?",
            "Date" to stamp.format(DateTimeFormatter.ofPattern("yyyy.MM.dd")), "Round" to "?",
            "White" to "?", "Black" to "?", "Result" to result)
        if(inferredFromPly!=null) tags["ChessVisionVideoInferredFromPly"]=(inferredFromPly+1).toString()
        if (game.startFen != BayesianMoveTracker.START_FEN) {
            tags["SetUp"] = "1"
            tags["FEN"] = game.startFen
        }
        val tokens = mutableListOf<String>()
        GameHistory.sans(confirmed.moves).forEachIndexed { index, san ->
            val label = HistoryEditing.label(game.startFen, index)
            if (index == 0 || !label.endsWith("...")) tokens += label
            tokens += san
        }
        tokens += result
        val body = buildString {
            var width = 0
            for (token in tokens) {
                if (width > 0) {
                    if (width + token.length + 1 > 80) { append('\n'); width = 0 }
                    else { append(' '); width++ }
                }
                append(token); width += token.length
            }
        }
        val header = tags.entries.joinToString("\n") { (key,value) ->
            "[$key \"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\"]"
        }
        val note = buildString {
            if(inferredFromPly!=null) append("{ChessVision: moves after ply $inferredFromPly were inferred from video and may be wrong.}\n")
            if(pending.isNotEmpty()) append("{ChessVision: ${pending.size} unresolved observation interval(s). Only the verified prefix is exported.}\n")
        }
        return ExportPayload(name, "$header\n\n$note$body\n")
    }
}
