package dev.chessvision.app.session

import dev.chessvision.app.game.BayesianMoveTracker
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class ExportFormat(val extension: String) { PGN("pgn"), FEN("fen") }
data class ExportPayload(val name: String, val text: String)

/** Formatting only: move legality, canonical SAN and FEN come from Chesslib through GameHistory. */
object GameExport {
    fun verifiedPrefixCount(game: SavedGame): Int {
        val sans = game.moves.map { it.san }
        return game.uncertainties.filter { dev.chessvision.app.journal.blocksProtocol(it.state) }.minOfOrNull { issue ->
            val anchor = GameHistory.sans(issue.anchorMoves)
            sans.zip(anchor).takeWhile { (a, b) -> a == b }.size
        } ?: sans.size
    }
    fun create(game: SavedGame, format: ExportFormat, zone: ZoneId = ZoneId.systemDefault()): ExportPayload {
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
        val note = if (pending.isEmpty()) "" else
            "{ChessVision: ${pending.size} unresolved observation interval(s). Only the verified prefix is exported.}\n"
        return ExportPayload(name, "$header\n\n$note$body\n")
    }
}
