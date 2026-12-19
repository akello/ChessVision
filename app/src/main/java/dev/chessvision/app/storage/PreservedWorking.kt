package dev.chessvision.app.storage

import dev.chessvision.app.data.*
import dev.chessvision.app.session.*
import org.json.JSONArray
import org.json.JSONObject

object PreservedWorking {
    fun encode(candidates:List<WorkingPgnCandidate>)=JSONArray(candidates.map { c -> JSONObject()
        .put("reviewFen",c.reviewFen).put("sans",c.sans.joinToString(" ")).put("source",c.source).put("checkpoint",c.checkpointPlies)
        .put("alternatives",c.alternatives).put("through",c.analyzedThroughMs) }).toString()
    internal fun saveLiveLite(db:GameDatabase,game:SavedGame,revision:Long,candidate:WorkingPgnCandidate) {
        require(candidate.source=="live-lite" && candidate.sans.isNotEmpty())
        GameHistory.replay(requireNotNull(candidate.reviewFen),candidate.sans.joinToString(" "))
        db.runInTransaction {
            check(db.journal().revisionCount(game.id)==revision)
            val current=requireNotNull(RoomGameRepository(db).get(game.id))
            check(current.moves==game.moves && current.startFen==game.startFen)
            val old=read(db,current).filterNot { it.source=="live-lite" }
            db.storage().variants(SavedWorkingVariantsRow(game.id,game.startFen,
                current.moves.joinToString(" ") { it.san },revision,encode(old+candidate)))
        }
    }

    fun latestStart(db:GameDatabase,game:SavedGame,revisions:Long):String? {
        val row=db.storage().variants(game.id) ?: return null
        if(row.startFen!=game.startFen) return null
        if(row.revisions!=revisions || row.confirmedMoves!=game.moves.joinToString(" ") { it.san })
            return runCatching { read(db,game).firstOrNull()?.reviewFen }.getOrNull()
        return runCatching { JSONArray(row.candidates).optJSONObject(0)?.optString("reviewFen") }.getOrNull()
    }

    fun read(db:GameDatabase,game:SavedGame):List<WorkingPgnCandidate> {
        val row=db.storage().variants(game.id) ?: return emptyList()
        if(row.startFen!=game.startFen) return emptyList()
        val count=db.journal().revisionCount(game.id)
        val sameBasis=row.revisions==count && row.confirmedMoves==game.moves.joinToString(" ") { it.san }
        // Only the independent live JPEG branch can survive later automatic
        // revisions or the result entry. A manual edit invalidates it too.
        if(!sameBasis && (row.revisions !in 0 until count ||
            db.journal().revisions(game.id).drop(row.revisions.toInt()).any { it.origin.startsWith("MANUAL_") }))
            return emptyList()
        val array=JSONArray(row.candidates)
        return (0 until array.length()).mapNotNull { i ->
            val c=array.getJSONObject(i)
            if(!sameBasis && (c.optString("source")!="live-lite" || c.isNull("reviewFen"))) return@mapNotNull null
            val sans=GameHistory.sans(c.getString("sans"))
            val fen=if(c.isNull("reviewFen")) null else c.getString("reviewFen")
            GameHistory.replay(fen ?: game.startFen,sans.joinToString(" "))
            WorkingPgnCandidate(sans,c.getString("source"),c.getInt("checkpoint"),c.getInt("alternatives"),c.getLong("through"),fen)
        }
    }
}
