package dev.chessvision.app.session

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList

/** Identifies the reviewed history, independent of video callbacks or pause timestamps. */
data class HistoryBasis(val id: String, val startFen: String, val sans: List<String>,
    val candidate: String?, val result: String, val finished: Boolean) {
    companion object {
        fun of(game: SavedGame) = HistoryBasis(game.id, game.startFen, game.moves.map { it.san },
            game.provisionalSan, game.result, game.status == SessionStatus.FINISHED)
    }
}

data class HistoryEdit(val basis: HistoryBasis, val ply: Int, val replacement: String?,
    val sans: List<String>, val firstInvalidPly: Int?, val removedCount: Int) {
    val requiresDiscard get() = removedCount > 0
}

enum class CandidateDecision { ACCEPT, REJECT }

object HistoryEditing {
    // Canvas indices run a8..h1, Chesslib squares a1..h8.
    data class Destination(val from:Int,val to:Int,val san:String)
    fun destinations(fen:String):List<Destination> {
        val board=Board().apply { loadFromFen(fen) }
        return board.legalMoves().map { move ->
            val san=MoveList(fen).apply { add(move) }.toSanArray().single()
            Destination(move.from.ordinal xor 56,move.to.ordinal xor 56,san)
        }
    }
    fun choices(fen:String)=destinations(fen).map { it.san }.sorted()

    /** Build a proposal only. A different move must not silently cut a working line. */
    fun suggest(game:SavedGame,line:List<String>,ply:Int,san:String):String {
        val copy=game.copy(moves=line.map { SavedMove(it,0) })
        val edit=preview(copy,ply,san)
        require(!edit.requiresDiscard) {
            "После $san продолжение не подходит с полухода ${requireNotNull(edit.firstInvalidPly)+1}. Запись не изменена. Сверьте следующие ходы по видео."
        }
        return edit.sans.joinToString(" ")
    }

    /** Null replacement means undo this move and the entire continuation. */
    fun preview(game: SavedGame, ply: Int, replacement: String?): HistoryEdit {
        require(ply in game.moves.indices) { "Выберите ход из истории" }
        val basis = HistoryBasis.of(game)
        if (replacement == null) return HistoryEdit(basis, ply, null, basis.sans.take(ply), null, basis.sans.size - ply)
        val oldMoves = MoveList(game.startFen).apply { loadFromSan(basis.sans.joinToString(" ")) }
        val board = Board().apply { loadFromFen(game.startFen) }
        val revised = MoveList(game.startFen)
        for (move in oldMoves.take(ply)) {
            check(move in board.legalMoves() && board.doMove(move))
            revised.add(move)
        }
        val entered = GameHistory.sans(replacement)
        require(entered.size == 1) { "Введите один ход в SAN, например Nf3" }
        GameHistory.replay(board.fen, entered.single())
        val changed = MoveList(board.fen).apply { loadFromSan(entered.single()) }.single()
        check(board.doMove(changed))
        revised.add(changed)
        var invalid: Int? = null
        // Preserve the actual from/to/promotion of each following move. Parsing its old SAN
        // again could silently move a different piece when disambiguation has changed.
        for (index in ply + 1 until oldMoves.size) {
            val move = oldMoves[index]
            if (move !in board.legalMoves() || !board.doMove(move)) { invalid = index; break }
            revised.add(move)
        }
        return HistoryEdit(basis, ply, entered.single(), revised.toSanArray().toList(), invalid,
            oldMoves.size - revised.size)
    }

    fun label(startFen: String, ply: Int): String {
        val parts = startFen.split(' ')
        val offset = if (parts[1] == "b") 1 else 0
        val number = parts[5].toInt() + (ply + offset) / 2
        return "$number${if ((ply + offset) % 2 == 0) "." else "..."}"
    }
}
