package dev.chessvision.app.session

import dev.chessvision.app.game.BayesianMoveTracker
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

enum class ExportFormat(val extension: String) { PGN("pgn"), FEN("fen") }
data class ExportPayload(val name: String, val text: String)

/** Formatting only: move legality, canonical SAN and FEN come from Chesslib through GameHistory. */
object GameExport {
    fun create(game: SavedGame, format: ExportFormat, zone: ZoneId = ZoneId.systemDefault()): ExportPayload {
        val confirmed = game.snapshot()
        val stamp = Instant.ofEpochMilli(game.createdAtMs).atZone(zone)
        val name = "chessvision-${stamp.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}-${game.id.take(8)}.${format.extension}"
        if (format == ExportFormat.FEN) return ExportPayload(name, confirmed.fen + "\n")
        require(game.result in setOf("*", "1-0", "0-1", "1/2-1/2"))
        val tags = linkedMapOf("Event" to "ChessVision", "Site" to "?",
            "Date" to stamp.format(DateTimeFormatter.ofPattern("yyyy.MM.dd")), "Round" to "?",
            "White" to "?", "Black" to "?", "Result" to game.result)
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
        tokens += game.result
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
        return ExportPayload(name, "$header\n\n$body\n")
    }
}
