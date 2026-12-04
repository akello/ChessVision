package dev.chessvision.app.session

import dev.chessvision.app.journal.ProtocolIssue

data class ReviewMoment(val issue: ProtocolIssue, val videoFile: String? = null, val offsetMs: Long? = null)
data class ManualReview(val basis: HistoryBasis, val revisions: Long, val issue: ProtocolIssue,
    val moves: String, val acknowledged: Boolean)

fun issueReason(reason: String) = when(reason) {
    "NO_GEOMETRY" -> "Доска потеряна из виду"
    "NO_OBSERVATION" -> "Недостаточно уверенных наблюдений"
    "UNALIGNED", "CONFLICT" -> "Не удалось согласовать позицию"
    "FRAME_GAP", "QUEUE_OVERFLOW" -> "Пропуск кадров"
    "CAMERA_ERROR" -> "Камера была недоступна"
    "ANALYSIS_ERROR" -> "Не удалось обработать кадр"
    "PROCESS_INTERRUPTED" -> "Приложение было закрыто"
    "REVIEW_TAIL" -> "Продолжение после восстановления"
    "CAPTURE_PAUSED" -> "Перерыв в записи"
    "EVIDENCE_LIMIT" -> "Недостаточно сохранённых наблюдений"
    "JOURNAL_WRITE_FAILED" -> "Ошибка сохранения наблюдений"
    else -> "Участок требует проверки"
}

fun videoTime(ms: Long): String {
    val seconds=ms.coerceAtLeast(0)/1000
    return "%d:%02d".format(seconds/60,seconds%60)
}
