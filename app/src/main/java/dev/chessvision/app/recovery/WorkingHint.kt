package dev.chessvision.app.recovery

import dev.chessvision.app.session.*

/** Only the user-entered segment constrains the continuation. No expected times. */
data class WorkingHint(val basis:HistoryBasis,val revisions:Long,val prefix:List<String>,val move:String,val reviewFen:String?=null,
    val following:List<String> = emptyList()) {
    val entered get()=listOf(move)+following
    val line get()=prefix+entered
    fun validate(game:SavedGame,currentRevision:Long) {
        require(HistoryBasis.of(game)==basis && revisions==currentRevision &&
            (if(reviewFen!=null) reviewFen in VideoLineSearch.starts(game.startFen) else prefix.take(basis.sans.size)==basis.sans)) { "История изменилась. Откройте рабочий протокол заново." }
        var fen=GameHistory.replay(reviewFen ?: game.startFen,prefix.joinToString(" ")).fen
        for(san in entered) {
            require(san in HistoryEditing.choices(fen)) { "Ход недоступен в этой позиции." }
            fen=GameHistory.replay(fen,san).fen
        }
    }

    /** Locate the move from a complete crop. A skipped move may first be visible
     * with its reply, but only after the preceding board was actually seen. */
    fun locate(frames:List<WorkingHistoryReplay.Frame>,checkActive:()->Unit):Long {
        val before=GameHistory.replay(reviewFen ?: basis.startFen,line.dropLast(1).joinToString(" ")).fen
        val after=GameHistory.replay(before,line.last()).fen
        val original=HistoricalMoveGraph.colors(before)
        val target=HistoricalMoveGraph.colors(after)
        val changed=target.indices.filter { original[it]!=target[it] }
        val replies by lazy { HistoryEditing.choices(after).map { GameHistory.replay(after,it).fen } }
        var prior:Long?=null
        var first:Long?=null
        var skipped:Long?=null
        var departed=false
        for(frame in frames) {
            checkActive()
            val reads=frame.inputs.filter(WorkingHistoryReplay::valid).mapNotNull { it.probabilities }
            if(reads.isEmpty()) continue
            fun matches(fen:String)=reads.any { p ->
                val crop=listOf(p)
                val cost=WorkingPathRepair.cost(fen,crop)
                if(cost<=0.75 && !WorkingPathRepair.strongConflict(fen,crop)) true
                else if(cost<=1.25 && fen==after) {
                    // A single unrelated phantom must not veto an observed
                    // move. Require every changed square on this same crop.
                    val colors=WorkingObservationGate.colors(p)
                    colors!=null && changed.all { colors[it]==target[it] } &&
                        target.indices.count { colors[it]!=target[it] }<=1
                } else false
            }
            if(matches(after)) {
                require(!departed) { "Позиция повторяется. Выберите ход ближе к уникальной позиции." }
                if(first==null) first=frame.elapsedMs
            } else if(matches(before)) {
                if(first!=null && frame.elapsedMs-first>3000) departed=true
                prior=frame.elapsedMs
            } else if(first==null && skipped==null && prior!=null && frame.elapsedMs-prior<=30000 &&
                replies.any(::matches)) skipped=frame.elapsedMs
        }
        return first ?: skipped ?: throw IllegalArgumentException(
            "Не удалось найти позицию с этим ходом на кадрах. Попробуйте указать соседний ход.")
    }
}
