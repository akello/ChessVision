package dev.chessvision.app.session

import dev.chessvision.app.journal.ProtocolIssue
import dev.chessvision.app.video.AnalysisProgress
import dev.chessvision.app.video.AnalysisProgress.Stage
import dev.chessvision.app.video.ReplayOutcome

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

fun analysisLabel(progress: AnalysisProgress): String {
    val phase = when (progress.stage) {
        Stage.JOURNAL -> "Проверяем журнал"
        Stage.SELECT -> "Отбираем снимки"
        Stage.JPEG -> "Анализируем снимки"
        Stage.VIDEO -> "Анализируем видео"
        Stage.CACHE -> "Сверяем сохранённые кадры"
        Stage.FINAL -> "Пересчитываем ходы"
        Stage.SAVE -> return "Проверяем и сохраняем протокол…"
    }
    val detail = when {
        progress.missingSinceMs!=null -> "С ${videoTime(progress.missingSinceMs)} доска не распознана. Ищем её дальше."
        progress.conflictSinceMs!=null -> "С ${videoTime(progress.conflictSinceMs)} позиция не сходится с протоколом. Проверяем другие варианты."
        progress.stage==Stage.JPEG || progress.stage==Stage.VIDEO -> "Ищем дополнительные данные для проверки ходов."
        progress.stage==Stage.FINAL -> "Сверяем варианты по новым кадрам."
        else -> null
    }
    val time = "$phase · ${videoTime(progress.positionMs)}" + (detail?.let { "\n$it" } ?: "")
    val ms = progress.remainingMs ?: return "$time\nОцениваем оставшееся время…"
    val prefix = if (progress.stage == Stage.JOURNAL || progress.stage == Stage.SELECT)
        "До конца этапа" else "До конца анализа"
    val minutes = (ms + 59_999) / 60_000
    val estimate = when {
        ms < 60_000 -> "меньше минуты"
        minutes < 60 -> "≈ $minutes мин"
        minutes % 60 == 0L -> "≈ ${minutes/60} ч"
        else -> "≈ ${minutes/60} ч ${minutes%60} мин"
    }
    return "$time\n$prefix $estimate"
}

fun replayLabel(status:String):String {
    val count=status.substringAfterLast(':')
    val result=ReplayOutcome.parse(status.substringBeforeLast(':'))
        ?: return "В рабочем протоколе $count полуходов. Данных о точности разбора нет."
    val change=if(":DEEP:" in status) "Отдельный вариант доступен в «Рабочий протокол и доска»." else if(result.changed) "Рабочая версия изменилась." else "Разбор не изменил протокол."
    val detail=when(result.end) {
        ReplayOutcome.End.NO_BOARD -> "Не удалось распознать доску. Восстановить ходы по кадрам не получилось."
        ReplayOutcome.End.NO_MOVES -> "За пределами подтверждённых ходов продолжение не найдено."
        ReplayOutcome.End.GAP -> "В конце записи доска потеряна. Последние ходы могли не попасть в протокол."
        ReplayOutcome.End.HISTORY_CONFLICT -> "Кадры в середине партии расходятся с протоколом. Откройте журнал и проверьте ходы с первого расхождения."
        ReplayOutcome.End.CONFLICT -> "Не удалось согласовать конец протокола с кадрами. Проверьте последние ходы."
        ReplayOutcome.End.MATCH -> "Конечная позиция согласуется с кадром. Порядок ходов требует проверки."
    }
    return "$change Полуходов в рабочей версии — $count.\n$detail"
}
