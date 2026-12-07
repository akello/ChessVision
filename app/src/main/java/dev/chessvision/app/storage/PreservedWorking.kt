package dev.chessvision.app.storage

import dev.chessvision.app.data.*
import dev.chessvision.app.session.*
import org.json.JSONArray
import org.json.JSONObject

object PreservedWorking {
    fun encode(candidates:List<WorkingPgnCandidate>)=JSONArray(candidates.map { c -> JSONObject()
        .put("sans",c.sans.joinToString(" ")).put("source",c.source).put("checkpoint",c.checkpointPlies)
        .put("alternatives",c.alternatives).put("through",c.analyzedThroughMs) }).toString()
    fun read(db:GameDatabase,game:SavedGame):List<WorkingPgnCandidate> {
        val row=db.storage().variants(game.id) ?: return emptyList()
        if(row.startFen!=game.startFen || row.confirmedMoves!=game.moves.joinToString(" ") { it.san } ||
            row.revisions!=db.journal().revisionCount(game.id)) return emptyList()
        val array=JSONArray(row.candidates)
        return (0 until array.length()).map { i ->
            val c=array.getJSONObject(i);val sans=GameHistory.sans(c.getString("sans"))
            GameHistory.replay(game.startFen,sans.joinToString(" "))
            WorkingPgnCandidate(sans,c.getString("source"),c.getInt("checkpoint"),c.getInt("alternatives"),c.getLong("through"))
        }
    }
}
