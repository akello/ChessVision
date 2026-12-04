package dev.chessvision.app.ui

import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
import kotlinx.coroutines.delay

data class CameraUiState(
    val status: String = "Подготовка камеры…", val ready: Boolean = false,
    val aligned: Boolean = false, val recording: Boolean = false,
    val inferences: Int = 0, val inferenceMs: Double = 0.0, val savedFile: String? = null,
    val position: PositionCandidate? = null, val lastFrameAtMs: Long = 0,
    val startedAtMs: Long = 0, val videoExpected: Boolean = true,
    val game: BayesianMoveTracker.Snapshot = BayesianMoveTracker.Snapshot(BayesianMoveTracker.START_FEN, "", null),
)

@Composable
fun ChessVisionScreen(
    previewView: PreviewView, state: CameraUiState, sessions: SessionState, preparing: Boolean,
    onNew: () -> Unit, onOpen: (String) -> Unit, onPrepare: () -> Unit,
    onCancelPreparation: () -> Unit, onStart: (Boolean) -> Unit, onPause: () -> Unit,
    onFinish: (String, CandidateDecision?, HistoryBasis) -> Unit,
    onEdit: (HistoryEdit, Boolean) -> Unit, onExport: (SavedGame, ExportFormat, Boolean) -> Unit,
    onReview: (ManualReview) -> Unit,
) {
    val current=sessions.current
    val active=sessions.runToken!=null
    var withVideo by rememberSaveable(current?.id) { mutableStateOf(true) }
    var finishing by remember(current?.id) { mutableStateOf<SavedGame?>(null) }
    var editing by remember(current?.id) { mutableStateOf<SavedGame?>(null) }
    var exporting by remember(current?.id) { mutableStateOf<SavedGame?>(null) }
    var reviewing by remember(current?.id) { mutableStateOf<Pair<ReviewMoment,Long>?>(null) }
    var playing by remember(current?.id) { mutableStateOf<Pair<String,Long>?>(null) }
    var details by remember(current?.id) { mutableStateOf(false) }
    var clock by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(active,preparing) {
        while(active || preparing) { clock=android.os.SystemClock.elapsedRealtime(); delay(500) }
    }
    val visible=state.position!=null && clock-state.lastFrameAtMs in 0..3000
    val pending=current?.uncertainties?.size ?: 0
    val analyzing=sessions.postGameAnalysis=="RUNNING"
    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            key(current?.id,active,preparing,previewView) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                    .verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Text("ChessVision",style=MaterialTheme.typography.headlineMedium)
                    when {
                        active -> {
                            Text("Запись идёт · ${videoTime(clock-state.startedAtMs)}",style=MaterialTheme.typography.titleLarge)
                            Text("Можно играть. Спорные моменты сохраняются и проверяются автоматически.")
                            Button(onClick=onPause,modifier=Modifier.fillMaxWidth()) { Text("Остановить и посмотреть итоги") }
                            Text(when {
                                state.recording -> "Видео записывается · без звука"
                                !state.videoExpected -> "Запись протокола · видео выключено"
                                current?.videos?.lastOrNull()?.status==VideoStatus.FAILED -> "Видео недоступно · протокол продолжает сохраняться"
                                current?.videos?.lastOrNull()?.status==VideoStatus.INTERRUPTED -> "Видео прервалось · протокол продолжает сохраняться"
                                else -> "Видео запускается…"
                            })
                            AndroidView(factory={previewView},modifier=Modifier.fillMaxWidth().height(200.dp).clipToBounds())
                            Text(if(visible) "Доска в кадре" else "Доска временно не видна · ждём новые наблюдения")
                            Text("Сохранено полуходов: ${current?.moves?.size ?: 0} · спорных участков: $pending")
                            state.game.provisionalSan?.let { Text("Предварительно: $it") }
                            Text(state.game.moves.ifEmpty { "Ожидаем первые ходы" })
                            sessions.journalWarning?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                            Text("Оставьте приложение открытым. Экран не погаснет сам.",style=MaterialTheme.typography.bodySmall)
                        }
                        preparing -> {
                            Text("Подготовка",style=MaterialTheme.typography.titleLarge)
                            Text("Вся доска должна быть в кадре. Закрепите телефон и пока не делайте ходов.")
                            AndroidView(factory={previewView},modifier=Modifier.fillMaxWidth().height(200.dp).clipToBounds())
                            Text(if(visible) "Доска найдена" else "Ищем доску…")
                            Text(if(state.aligned) "Позиция сверена" else "Позицию проверим во время записи",style=MaterialTheme.typography.bodySmall)
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Switch(checked=withVideo,onCheckedChange={withVideo=it})
                                Text("Сохранять видео без звука",Modifier.padding(start=8.dp))
                            }
                            Text("Не закрывайте приложение во время игры. Всё сохраняется на телефоне.",style=MaterialTheme.typography.bodySmall)
                            Button(onClick={onStart(withVideo)},enabled=state.ready && visible,
                                modifier=Modifier.fillMaxWidth()) { Text("Начать запись партии") }
                            TextButton(onClick=onCancelPreparation) { Text("Назад без записи") }
                            Text(state.status,style=MaterialTheme.typography.bodySmall)
                        }
                        current==null -> {
                            Text("Запишите партию с реальной доски",style=MaterialTheme.typography.titleLarge)
                            Text("Установите телефон, начните запись и играйте. После партии сможете разобрать спорные моменты и сохранить PGN.")
                            Button(onClick=onNew,enabled=sessions.loaded) { Text("Новая партия") }
                        }
                        else -> {
                            Text(if(sessions.journal.frames==0L && current.moves.isEmpty()) "Готовимся к партии" else "Итоги записи",
                                style=MaterialTheme.typography.titleLarge)
                            Text("Сохранено полуходов: ${current.moves.size} · результат: ${current.result}")
                            if(current.status!=SessionStatus.FINISHED) Button(onClick=onPrepare,modifier=Modifier.fillMaxWidth()) {
                                Text(if(sessions.journal.frames==0L) "Подготовить камеру" else "Продолжить запись")
                            }
                            if(analyzing) { LinearProgressIndicator(Modifier.fillMaxWidth());Text("Проверяем сохранённые наблюдения…") }
                            else Text(if(pending==0) "Неразрешённых спорных участков нет" else "Осталось разобрать: $pending. Сессия уже сохранена; разбор можно отложить.")
                            val restored=sessions.journal.issues.count { it.state=="RESOLVED" }
                            val manual=sessions.journal.issues.count { it.state=="RESOLVED_MANUAL" }
                            if(restored+manual>0) Text("Восстановлено автоматически: $restored · проверено вручную: $manual")
                            if(pending>0) Text("В PGN пока войдут ${GameExport.verifiedPrefixCount(current)} полуходов до первого спора.")
                            sessions.reviewMoments.forEachIndexed { index,moment ->
                                Card(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                        Text(issueReason(moment.issue.reason),style=MaterialTheme.typography.titleMedium)
                                        Text("${wallTime(moment.issue.startedAtMs)} · после ${GameHistory.sans(moment.issue.anchorMoves).size} полуходов")
                                        moment.videoFile?.let { file -> TextButton(onClick={playing=file to (moment.offsetMs ?: 0)}) {
                                            Text("Видео рядом с моментом · ${videoTime(moment.offsetMs ?: 0)}")
                                        } } ?: Text("Связанного видео нет",style=MaterialTheme.typography.bodySmall)
                                        TextButton(onClick={reviewing=moment to sessions.journal.revisions},enabled=index==0 && !analyzing) { Text("Разобрать участок") }
                                        if(index>0) Text("Сначала разберите более ранний участок",style=MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            current.provisionalSan?.let { Text("Последний кандидат: $it. В PGN не входит; его можно проверить при завершении партии.") }
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                Button(onClick={exporting=current},enabled=!analyzing) { Text("Экспорт") }
                                if(current.status!=SessionStatus.FINISHED) OutlinedButton(onClick={finishing=current},enabled=!analyzing) { Text("Завершить партию") }
                            }
                            if(current.videos.isNotEmpty()) Text("Видео партии",style=MaterialTheme.typography.titleMedium)
                            current.videos.forEachIndexed { index,clip ->
                                TextButton(onClick={playing=clip.fileName to 0L},enabled=clip.status in setOf(VideoStatus.READY,VideoStatus.INTERRUPTED)) {
                                    Text("Видео ${index+1} · ${when(clip.status) {
                                        VideoStatus.RECORDING -> "сохраняется…"
                                        VideoStatus.READY -> "смотреть"
                                        VideoStatus.INTERRUPTED -> "сохранённый фрагмент"
                                        VideoStatus.FAILED -> "не удалось записать"
                                    }}")
                                }
                                clip.error?.let { Text(it,style=MaterialTheme.typography.bodySmall) }
                            }
                            TextButton(onClick={details=!details}) { Text(if(details) "Скрыть протокол" else "Показать протокол и доску") }
                            if(details) {
                                BoardGrid(squaresFromFen(current.snapshot().fen))
                                Text(current.snapshot().moves.ifEmpty { "Ходов пока нет" })
                                TextButton(onClick={editing=current},enabled=current.moves.isNotEmpty() && !analyzing) { Text("Исправить отдельный ход") }
                                Text("FEN: ${current.snapshot().fen}",style=MaterialTheme.typography.bodySmall)
                            }
                            sessions.error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                            HorizontalDivider()
                            Button(onClick=onNew) { Text("Новая партия") }
                        }
                    }
                    if(!active && !preparing && sessions.games.size>1) {
                        Text("Сохранённые партии",style=MaterialTheme.typography.titleMedium)
                        sessions.games.forEach { game -> TextButton(onClick={onOpen(game.id)},enabled=game.id!=current?.id) {
                            Text("${wallTime(game.createdAtMs)} · ${game.moves.size} полуходов · ${game.result}")
                        } }
                    }
                }
            }
            if(!active && !preparing) {
                editing?.let { game -> MoveHistoryDialog(game,{editing=null}) { edit,discard -> editing=null;onEdit(edit,discard) } }
                finishing?.let { game -> FinishGameDialog(game,{finishing=null}) { r,d,b -> finishing=null;onFinish(r,d,b) } }
                exporting?.let { game -> ExportDialog(game,{exporting=null}) { g,f,s -> exporting=null;onExport(g,f,s) } }
                reviewing?.let { (moment,revisions) -> current?.let { game ->
                    ReviewMomentDialog(game,moment,revisions,{reviewing=null},
                        { review -> reviewing=null;onReview(review) },{file,offset->playing=file to offset})
                } }
                playing?.let { (file,offset) -> current?.let { LocalVideoDialog(it,file,offset) { playing=null } } }
            }
        }
    }
}

internal fun wallTime(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault())
    .format(java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm"))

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
