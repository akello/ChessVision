package dev.chessvision.app.ui

import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.chessvision.app.vision.PositionCandidate
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.session.*

data class CameraUiState(
    val status: String = "Подготовка камеры…",
    val ready: Boolean = false,
    val aligned: Boolean = false,
    val recording: Boolean = false,
    val inferences: Int = 0,
    val inferenceMs: Double = 0.0,
    val savedFile: String? = null,
    val position: PositionCandidate? = null,
    val game: BayesianMoveTracker.Snapshot = BayesianMoveTracker.Snapshot(BayesianMoveTracker.START_FEN, "", null),
)

@Composable
fun ChessVisionScreen(
    previewView: PreviewView,
    state: CameraUiState,
    sessions: SessionState,
    onNew: () -> Unit,
    onOpen: (String) -> Unit,
    onResume: () -> Unit,
    onPause: () -> Unit,
    onFinish: (String, CandidateDecision?, HistoryBasis) -> Unit,
    onEdit: (HistoryEdit, Boolean) -> Unit,
    onExport: (SavedGame, ExportFormat, Boolean) -> Unit,
    onRecord: () -> Unit,
    onStop: () -> Unit,
    onCorrect: (String) -> Unit,
) {
    var editedMoves by remember(sessions.current?.id,state.game.moves) { mutableStateOf(state.game.moves) }
    var finishing by remember(sessions.current?.id) { mutableStateOf<SavedGame?>(null) }
    var editing by remember(sessions.current?.id) { mutableStateOf<SavedGame?>(null) }
    var exporting by remember(sessions.current?.id) { mutableStateOf<SavedGame?>(null) }
    var exportRequested by remember(sessions.current?.id) { mutableStateOf(false) }
    var showJournal by remember(sessions.current?.id) { mutableStateOf(false) }
    val current=sessions.current
    val active=sessions.runToken!=null
    val editable=current!=null && current.status!=SessionStatus.FINISHED
    // Pause publication follows the journal flush, including a terminal visibility gap.
    // Never capture an export snapshot while the final evidence batch is still pending.
    LaunchedEffect(exportRequested, active, current) {
        if (exportRequested && !active) { exporting = current; exportRequested = false }
    }
    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("ChessVision", style = MaterialTheme.typography.headlineMedium)
                Text(state.status)
                sessions.journalWarning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (current != null && (active || sessions.journal.frames > 0 || sessions.journal.issues.isNotEmpty())) {
                    Text("Журнал: ${sessions.journal.frames} записей · изменений истории: ${sessions.journal.revisions}")
                    if (sessions.journal.limited) Text("Достигнут лимит журнала. Часть наблюдений отсутствует; запись партии продолжается.")
                    if (sessions.journal.issues.isNotEmpty()) {
                        TextButton(onClick = { showJournal = !showJournal }) { Text("Спорных: ${sessions.journal.issues.count { dev.chessvision.app.journal.blocksProtocol(it.state) }} · восстановлено: ${sessions.journal.issues.count { it.state == "RESOLVED" }} · подготовка: ${sessions.journal.issues.count { it.state == "PRE_START" }}") }
                        if (showJournal) sessions.journal.issues.takeLast(20).forEach { issue ->
                            val time = java.time.Instant.ofEpochMilli(issue.startedAtMs).atZone(java.time.ZoneId.systemDefault())
                                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
                            val reason = when (issue.reason) {
                                "NO_GEOMETRY" -> "доска потеряна"
                                "NO_OBSERVATION" -> "недостаточно наблюдений"
                                "UNALIGNED", "CONFLICT" -> "позиция не согласуется с историей"
                                "FRAME_GAP", "QUEUE_OVERFLOW" -> "пропуск кадров"
                                "CAMERA_ERROR" -> "камера недоступна"
                                "ANALYSIS_ERROR" -> "ошибка анализа кадра"
                                "PROCESS_INTERRUPTED" -> "процесс приложения прерван"
                                "REVIEW_TAIL" -> "ожидается проверка продолжения после восстановления"
                                "CAPTURE_PAUSED" -> "перерыв в работе камеры"
                                "EVIDENCE_LIMIT" -> "ограничение хранения наблюдений"
                                "JOURNAL_WRITE_FAILED" -> "ошибка записи наблюдений"
                                else -> "ошибка анализа"
                            }
                            Text("$time · $reason · ${when (issue.state) { "PRE_START" -> "подготовка до начала протокола"; "OPEN" -> "наблюдения продолжаются"; "RESOLVED" -> "восстановлен по наблюдениям"; else -> "ходы участка ещё не восстановлены" }}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Button(onClick=onNew,enabled=sessions.loaded) { Text("Новая партия") }
                if(current!=null) {
                    Text("Партия ${java.time.Instant.ofEpochMilli(current.createdAtMs).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm"))} · ${current.moves.size} полуходов")
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        if(editable) Button(onClick=if(active) onPause else onResume) {
                            Text(if(active) "Пауза" else "Продолжить")
                        }
                        if(editable) Button(onClick={onPause();finishing=current}) { Text("Завершить") }
                    }
                    if(current.status==SessionStatus.FINISHED) Text("Результат: ${current.result}")
                }
                if(active) AndroidView(
                    factory = { previewView },
                    modifier = Modifier.fillMaxWidth().height(280.dp).clipToBounds(),
                )
                if (state.inferences > 0) {
                    Text("Кадров проанализировано: ${state.inferences} · последний инференс: %.0f мс"
                        .format(state.inferenceMs))
                }
                if(current!=null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onPause(); editing = current }, enabled = current.moves.isNotEmpty()) { Text("Исправить ход") }
                    Button(onClick = { exportRequested = true; onPause() }) { Text("Экспорт") }
                }
                Text("Сохранённая позиция", style = MaterialTheme.typography.titleMedium)
                BoardGrid(squaresFromFen(state.game.fen))
                Text("Распознанные ходы (проверьте): ${state.game.moves.ifEmpty { "—" }}")
                state.game.provisionalSan?.takeIf { !active || state.aligned }?.let { Text(if(active && state.aligned)
                    "Предварительный ход (не подтверждён): $it" else "Сохранённый кандидат, требует проверки: $it") }
                Text("FEN: ${state.game.fen}", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = editedMoves,
                    onValueChange = { editedMoves = it },
                    label = { Text("Исправить ходы (SAN)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = editable,
                )
                Button(onClick = { onCorrect(editedMoves) },enabled=editable) { Text("Сохранить исправление") }
                if(active && !state.aligned) Text("Позиция пока не согласована с историей. Наблюдения продолжают сохраняться, спорные участки отмечаются; новые ходы пока не подтверждаются.")
                if(active) Text(
                    if (state.position == null) "Ищем доску…" else "Доска найдена; проверяем ходы",
                    style = MaterialTheme.typography.bodyMedium,
                )
                state.position?.let {
                    Text("Прогноз модели: ${it.piecePlacement}", style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    onClick = if (state.recording) onStop else onRecord,
                    enabled = state.ready && active,
                ) {
                    Text(if (state.recording) "Остановить видео" else "Начать запись видео")
                }
                state.savedFile?.let { Text("Видео сохранено: $it") }
                current.videos.forEach { clip ->
                    Text("${clip.fileName}: ${when(clip.status) {
                        dev.chessvision.app.session.VideoStatus.RECORDING -> "запись"
                        dev.chessvision.app.session.VideoStatus.READY -> "сохранено"
                        dev.chessvision.app.session.VideoStatus.INTERRUPTED -> "прервано"
                        dev.chessvision.app.session.VideoStatus.FAILED -> "ошибка записи"
                    }}",style=MaterialTheme.typography.bodySmall)
                }
                }
                HorizontalDivider()
                Text("Сохранённые партии",style=MaterialTheme.typography.titleMedium)
                sessions.games.forEach { game ->
                    val date=java.time.Instant.ofEpochMilli(game.createdAtMs).atZone(java.time.ZoneId.systemDefault())
                        .format(java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm"))
                    TextButton(onClick={onOpen(game.id)},enabled=game.id!=current?.id) {
                        Text("$date · ${game.moves.size} полуходов · ${if(game.status==SessionStatus.FINISHED) game.result else "пауза / продолжить"}")
                    }
                }
            }
            editing?.let { game -> MoveHistoryDialog(game, onDismiss = { editing = null },
                onApply = { edit, discard -> editing = null; onEdit(edit, discard) }) }
            finishing?.let { game -> FinishGameDialog(game, onDismiss = { finishing = null },
                onFinish = { result, decision, basis -> finishing = null; onFinish(result, decision, basis) }) }
            exporting?.let { game -> ExportDialog(game, onDismiss = { exporting = null },
                onExport = { saved, format, share -> exporting = null; onExport(saved, format, share) }) }
        }
    }
}

@Composable
private fun BoardGrid(squares: String) {
    val pieces = mapOf(
        'K' to "♔", 'Q' to "♕", 'R' to "♖", 'B' to "♗", 'N' to "♘", 'P' to "♙",
        'k' to "♚", 'q' to "♛", 'r' to "♜", 'b' to "♝", 'n' to "♞", 'p' to "♟",
    )
    Column(modifier = Modifier.fillMaxWidth().height(300.dp)) {
        for (rank in 0 until 8) {
            Row(modifier = Modifier.fillMaxWidth().weight(1f)) {
                for (file in 0 until 8) {
                    val piece = squares[rank * 8 + file]
                    Box(
                        modifier = Modifier.weight(1f).fillMaxHeight()
                            .background(if ((rank + file) % 2 == 0) Color(0xFFF0D9B5) else Color(0xFFB58863)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(pieces[piece] ?: "", fontSize = 28.sp, color = Color.Black)
                    }
                }
            }
        }
    }
}

private fun squaresFromFen(fen: String): String = buildString {
    for (symbol in fen.substringBefore(' ')) {
        when {
            symbol == '/' -> Unit
            symbol in '1'..'8' -> repeat(symbol.digitToInt()) { append('.') }
            else -> append(symbol)
        }
    }
}
