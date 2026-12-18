package dev.chessvision.app.session

/** Display grouping only. Drafts remain in the full library. */
internal fun SavedGame.emptyDraft() = moves.isEmpty() && videos.isEmpty() &&
    provisionalSan==null && result=="*" && status==SessionStatus.PAUSED

internal fun SavedGame.resultLabel()=when(result) {
    "1-0" -> "Белые выиграли"
    "0-1" -> "Чёрные выиграли"
    "1/2-1/2" -> "Ничья"
    else -> if(emptyDraft()) "Черновик" else "Без результата"
}
