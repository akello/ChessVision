package dev.chessvision.app.recovery

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.MoveList

/**
 * Offline graph of legal move histories. Equal full states share a future node,
 * while every distinct incoming move remains an edge. No score-based pruning is
 * permitted here: a budget cutoff leaves the previous frontier unchanged.
 *
 * This is a candidate graph, not permission to write PGN. The caller must prove
 * which observed color maps are trustworthy before confirming its common prefix.
 */
class HistoricalMoveGraph(startFen: String, private val maxGenerated: Int = 100_000) {
    init { require(maxGenerated > 0) }
    private data class Edge(val parent: Node, val san: String)
    private class Node(val fen: String, val ply: Int, val parents: MutableList<Edge> = mutableListOf())
    private var frontier = listOf(Node(startFen, 0))

    enum class Status { ADVANCED, NO_MATCH, BUDGET_EXHAUSTED }
    data class Step(val status: Status, val states: Int, val generated: Int)

    /** Groups are 64 chars in FEN order: '.', 'W', 'b'. Call only with independently
     * established alternatives for one settled position, never a guessed best FEN. */
    fun advance(groups: Set<String>, maxPlies: Int = 1): Step {
        require(groups.isNotEmpty() && groups.all { it.length == 64 && it.all { c -> c in ".Wb" } })
        require(maxPlies in 1..6)
        val staged = HashMap<Pair<Int, String>, Node>()
        val matches = linkedSetOf<Node>()
        var layer = frontier
        var generated = 0
        repeat(maxPlies) {
            val next = ArrayList<Node>()
            for (parent in layer) {
                val board = Board().apply { loadFromFen(parent.fen); isEnableEvents = false }
                for (move in board.legalMoves()) {
                    if (++generated > maxGenerated) return Step(Status.BUDGET_EXHAUSTED, frontier.size, generated)
                    val san = MoveList(parent.fen).apply { add(move) }.toSanArray().single()
                    check(board.doMove(move))
                    val fen = board.fen
                    board.undoMove()
                    val key = parent.ply + 1 to fen
                    val child = staged.getOrPut(key) { Node(fen, parent.ply + 1).also(next::add) }
                    child.parents += Edge(parent, san)
                    if (colors(fen) in groups) matches += child
                }
            }
            layer = next
        }
        if (matches.isEmpty()) return Step(Status.NO_MATCH, frontier.size, generated)
        // A later color map may match at several depths. Keep every matching
        // legal history; future observations can disambiguate the turn count.
        frontier = matches.toList()
        return Step(Status.ADVANCED, frontier.size, generated)
    }

    fun stateCount(): Int = frontier.size

    /** Candidate histories only; throws rather than silently truncating paths. */
    fun histories(limit: Int = 256): List<List<String>> {
        require(limit > 0)
        val out = ArrayList<List<String>>()
        fun visit(node: Node, suffix: List<String>) {
            if (out.size > limit) return
            if (node.parents.isEmpty()) { out += suffix; return }
            for (edge in node.parents) visit(edge.parent, listOf(edge.san) + suffix)
        }
        frontier.forEach { visit(it, emptyList()) }
        check(out.size <= limit) { "TOO_MANY_HISTORIES" }
        return out.distinct()
    }

    /** Common SAN prefix without enumerating an exponential number of paths. */
    fun commonPrefix(): List<String> {
        val memo = java.util.IdentityHashMap<Node, List<String>>()
        fun shared(paths: List<List<String>>): List<String> {
            if (paths.isEmpty()) return emptyList()
            return paths.first().takeWhileIndexed { index, san -> paths.all { it.getOrNull(index) == san } }
        }
        fun prefix(node: Node): List<String> {
            memo[node]?.let { return it }
            val result = if (node.parents.isEmpty()) emptyList() else shared(node.parents.map { edge ->
                val parent = prefix(edge.parent)
                if (parent.size == edge.parent.ply) parent + edge.san else parent
            })
            memo[node] = result
            return result
        }
        return shared(frontier.map(::prefix))
    }

    companion object {
        fun colors(fen: String): String = buildString(64) {
            for (char in fen.substringBefore(' ')) when {
                char == '/' -> Unit
                char in '1'..'8' -> repeat(char.digitToInt()) { append('.') }
                char.isUpperCase() -> append('W')
                else -> append('b')
            }
        }.also { require(it.length == 64) }
    }
}

private inline fun <T> Iterable<T>.takeWhileIndexed(predicate: (Int, T) -> Boolean): List<T> {
    val result = ArrayList<T>()
    for ((index, item) in withIndex()) {
        if (!predicate(index, item)) break
        result += item
    }
    return result
}
