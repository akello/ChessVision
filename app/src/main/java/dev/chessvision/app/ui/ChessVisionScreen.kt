package dev.chessvision.app.ui

import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import dev.chessvision.app.vision.PositionCandidate
import dev.chessvision.app.game.BayesianMoveTracker
import dev.chessvision.app.session.*
import kotlinx.coroutines.delay
import dev.chessvision.app.camera.BoardSetupCheck

data class CameraUiState(
    val status: String = "Подготовка камеры…", val ready: Boolean = false,
    val aligned: Boolean = false, val recording: Boolean = false,
    val inferences: Int = 0, val inferenceMs: Double = 0.0, val savedFile: String? = null,
    val position: PositionCandidate? = null, val lastFrameAtMs: Long = 0,
    val setup: BoardSetupCheck.State = BoardSetupCheck.State(),
    val startedAtMs: Long = 0, val videoExpected: Boolean = true,
    val game: BayesianMoveTracker.Snapshot = BayesianMoveTracker.Snapshot(BayesianMoveTracker.START_FEN, "", null),
)

@Composable
fun ChessVisionScreen(
    previewView: PreviewView, state: CameraUiState, sessions: SessionState, preparing: Boolean,
    exportingFile: Boolean = false,
    onStorage: () -> Unit = {},
    onNew: () -> Unit, onOpen: (String) -> Unit, onPrepare: () -> Unit,
    onCancelPreparation: () -> Unit, onStart: (Boolean) -> Unit, onPause: () -> Unit,
    onCheckOcclusion: () -> Unit,
    onStopAnalysis: () -> Unit = {}, onResumeAnalysis: () -> Unit = {},
    onLoadWorking: (SavedGame, (Result<List<WorkingPgnCandidate>>) -> Unit) -> Unit = { _, callback -> callback(Result.success(emptyList())) },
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
    var workingReview by remember(current?.id) { mutableStateOf<List<WorkingPgnCandidate>?>(null) }
    var loadingWorking by remember(current?.id) { mutableStateOf(false) }
    var workingError by remember(current?.id) { mutableStateOf<String?>(null) }
    var details by remember(current?.id) { mutableStateOf(false) }
    var clock by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(active,preparing) {
        while(active || preparing) { clock=android.os.SystemClock.elapsedRealtime(); delay(500) }
    }
    // A new frame may arrive between timer ticks. Compare against the actual
    // monotonic clock, otherwise fresh frames briefly appear to be in the future.
    val observedNow=android.os.SystemClock.elapsedRealtime()
    val visible=state.position!=null && observedNow-state.lastFrameAtMs in 0..3000
    val pending=current?.uncertainties?.size ?: 0
    val analyzing=sessions.postGameAnalysis=="RUNNING" || sessions.postGameAnalysis?.startsWith("VIDEO_RUNNING:")==true
    val blockingAnalysis=sessions.postGameAnalysis=="RUNNING"
    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            key(current?.id,previewView) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                    .verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
                        Text("ChessVision",style=MaterialTheme.typography.headlineMedium)
                        TextButton(onClick=onStorage,enabled=!active && !preparing && !exportingFile && !loadingWorking) { Text("Хранилище") }
                    }
                    if (active || preparing) {
                        AndroidView(factory={previewView},modifier=Modifier.fillMaxWidth().height(200.dp).clipToBounds())
                    }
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
                                current?.videos?.lastOrNull()?.status==VideoStatus.READY -> "Видео сохранено · протокол продолжает записываться"
                                else -> "Видео запускается…"
                            })
                            Text(if(visible) "Доска в кадре" else "Доска временно не видна · ждём новые наблюдения")
                            Text("Подтверждено полуходов: ${current?.moves?.size ?: 0} · спорных участков: $pending")
                            sessions.inferredFromPly?.let { from ->
                                Text("Ходы после полухода $from восстановлены по видео и могут быть неточными.",
                                    color=MaterialTheme.colorScheme.error)
                            }
                            sessions.workingTranscript?.takeIf(String::isNotBlank)?.let { draft ->
                                Text("Рабочий протокол · предположение (${sessions.workingAlternatives} вариантов): $draft",
                                    style=MaterialTheme.typography.titleMedium)
                                remember(current?.id,draft) { runCatching { GameHistory.replay(requireNotNull(current).startFen,draft) } }
                                    .onSuccess { BoardGrid(squaresFromFen(it.fen)) }
                            }
                            state.game.provisionalSan?.let { Text("Предварительно: $it") }
                            Text("Строго подтверждено: ${state.game.moves.ifEmpty { "пока нет ходов" }}",
                                style=MaterialTheme.typography.bodySmall)
                            sessions.journalWarning?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                            Text("Оставьте приложение открытым. Экран не погаснет сам.",style=MaterialTheme.typography.bodySmall)
                        }
                        preparing -> {
                            Text("Подготовка",style=MaterialTheme.typography.titleLarge)
                            Text("Вся доска должна быть в кадре. Закрепите телефон и пока не делайте ходов.")
                            Text(if(visible) "Доска найдена" else "Ищем доску…")
                            SetupStatus(state.setup, observedNow)
                            if (state.setup.stage == BoardSetupCheck.Stage.AWAIT_OCCLUSION) {
                                OutlinedButton(onClick=onCheckOcclusion,
                                    enabled=observedNow-state.setup.observedAtMs in 0..BoardSetupCheck.MAX_GAP_MS,
                                    modifier=Modifier.fillMaxWidth()) { Text("Проверить перекрытие") }
                            }
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                Switch(checked=withVideo,onCheckedChange={withVideo=it})
                                Text("Сохранять видео без звука",Modifier.padding(start=8.dp))
                            }
                            Text("Не закрывайте приложение во время игры. Всё сохраняется на телефоне.",style=MaterialTheme.typography.bodySmall)
                            Button(onClick={onStart(withVideo)},enabled=state.ready && visible && state.setup.canStart(observedNow),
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
                            sessions.inferredFromPly?.let { from ->
                                Text("После полухода $from история восстановлена по видео и может содержать ошибки.",
                                    color=MaterialTheme.colorScheme.error)
                            }
                            if(current.status!=SessionStatus.FINISHED) Button(onClick=onPrepare,modifier=Modifier.fillMaxWidth()) {
                                Text(if(sessions.journal.frames==0L) "Подготовить камеру" else "Продолжить запись")
                            }
                            if(analyzing) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                val videoMs=sessions.postGameAnalysis?.takeIf { it.startsWith("VIDEO_RUNNING:") }?.split(':')?.getOrNull(1)?.toLongOrNull()
                                Text(if(videoMs!=null) "Проверяем видео · ${videoTime(videoMs)}" else "Проверяем сохранённые наблюдения…")
                                OutlinedButton(onClick=onStopAnalysis,modifier=Modifier.fillMaxWidth()) { Text("Остановить анализ") }
                                Button(onClick={onStopAnalysis();onNew()},modifier=Modifier.fillMaxWidth()) {
                                    Text("Остановить анализ и начать новую партию")
                                }
                            }
                            else if(sessions.postGameAnalysis=="STOPPED_BY_USER") {
                                Text("Анализ остановлен. Партия, видео и уже найденные варианты сохранены.")
                                TextButton(onClick=onResumeAnalysis) { Text("Продолжить анализ") }
                            }
                            else if(sessions.postGameAnalysis?.startsWith("WORKING_REPLAY_DONE:")==true) {
                                Text("Рабочий протокол пересчитан: ${sessions.postGameAnalysis.substringAfter(':')} полуходов. Он остаётся проверяемой версией и может содержать ошибки.")
                            }
                            else Text(if(pending==0) "Неразрешённых спорных участков нет" else "Осталось разобрать: $pending. Сессия уже сохранена; разбор можно отложить.")
                            val restored=sessions.journal.issues.count { it.state=="RESOLVED" }
                            val manual=sessions.journal.issues.count { it.state=="RESOLVED_MANUAL" }
                            if(restored+manual>0) Text("Восстановлено автоматически: $restored · проверено вручную: $manual")
                            if(pending>0) Text("Подтверждено ${GameExport.verifiedPrefixCount(current)} полуходов. Экспорт PGN добавит восстановленный протокол по видео, если он есть, с пометкой о споре.")
                            OutlinedButton(onClick={
                                loadingWorking=true;workingError=null
                                onLoadWorking(current) { result ->
                                    loadingWorking=false
                                    result.onSuccess { workingReview=it }.onFailure { workingError=it.message ?: "Не удалось прочитать рабочий протокол" }
                                }
                            },enabled=!loadingWorking,modifier=Modifier.fillMaxWidth()) { Text("Просмотреть рабочий протокол и доску") }
                            if(loadingWorking) LinearProgressIndicator(Modifier.fillMaxWidth())
                            workingError?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                            sessions.reviewMoments.forEachIndexed { index,moment ->
                                Card(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                        Text(issueReason(moment.issue.reason),style=MaterialTheme.typography.titleMedium)
                                        Text("${wallTime(moment.issue.startedAtMs)} · после ${GameHistory.sans(moment.issue.anchorMoves).size} полуходов")
                                        moment.videoFile?.let { file -> TextButton(onClick={playing=file to (moment.offsetMs ?: 0)}) {
                                            Text("Видео рядом с моментом · ${videoTime(moment.offsetMs ?: 0)}")
                                        } } ?: Text("Связанного видео нет",style=MaterialTheme.typography.bodySmall)
                                        TextButton(onClick={reviewing=moment to sessions.journal.revisions},enabled=index==0 && !blockingAnalysis) { Text("Разобрать участок") }
                                        if(index>0) Text("Сначала разберите более ранний участок",style=MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            current.provisionalSan?.let { Text("Последний кандидат: $it. В PGN не входит; его можно проверить при завершении партии.") }
                            if(exportingFile) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text("Готовим файл протокола из сохранённых наблюдений…")
                            }
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                Button(onClick={exporting=current},enabled=!blockingAnalysis && !exportingFile) { Text("Экспорт") }
                                if(current.status!=SessionStatus.FINISHED) OutlinedButton(onClick={finishing=current},enabled=!blockingAnalysis) { Text("Завершить партию") }
                            }
                            if(current.videos.isNotEmpty()) Text("Видео партии",style=MaterialTheme.typography.titleMedium)
                            current.videos.forEachIndexed { index,clip ->
                                TextButton(onClick={playing=clip.fileName to 0L},enabled=clip.status in setOf(VideoStatus.READY,VideoStatus.INTERRUPTED)) {
                                    Text("Видео ${index+1} · ${when(clip.status) {
                                        VideoStatus.RECORDING -> "сохраняется…"
                                        VideoStatus.READY -> "смотреть"
                                        VideoStatus.INTERRUPTED -> "сохранённый фрагмент"
                                        VideoStatus.FAILED -> "не удалось записать"
                                        VideoStatus.DELETED -> "удалено · протокол сохранён"
                                    }}")
                                }
                                clip.error?.let { Text(it,style=MaterialTheme.typography.bodySmall) }
                            }
                            TextButton(onClick={details=!details}) { Text(if(details) "Скрыть протокол" else "Показать протокол и доску") }
                            if(details) {
                                BoardGrid(squaresFromFen(current.snapshot().fen))
                                Text(current.snapshot().moves.ifEmpty { "Ходов пока нет" })
                                TextButton(onClick={editing=current},enabled=current.moves.isNotEmpty() && !blockingAnalysis) { Text("Исправить отдельный ход") }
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
                workingReview?.let { candidates -> current?.let { game ->
                    WorkingHistoryDialog(game,candidates,sessions.inferredFromPly) { workingReview=null }
                } }
            }
        }
    }
}

@Composable
private fun WorkingHistoryDialog(game:SavedGame,candidates:List<WorkingPgnCandidate>,
    inferredFromPly:Int?,onClose:()->Unit) {
    var variant by remember(game.id,candidates) { mutableIntStateOf(0) }
    var ply by remember(game.id,candidates,variant) { mutableIntStateOf(0) }
    val candidate=candidates.getOrNull(variant)
    val verified=minOf(GameExport.verifiedPrefixCount(game),inferredFromPly ?: Int.MAX_VALUE)
    val position=remember(game.startFen,candidate?.sans,ply) {
        runCatching { GameHistory.replay(game.startFen,candidate?.sans?.take(ply)?.joinToString(" ").orEmpty()) }
    }
    Dialog(onDismissRequest=onClose) {
        Surface(shape=MaterialTheme.shapes.large,modifier=Modifier.fillMaxWidth().heightIn(max=700.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("Рабочий протокол",style=MaterialTheme.typography.titleLarge)
                Text("Это варианты из сохранённых наблюдений. Ходы после подтверждённого префикса могут быть ошибочными.",
                    style=MaterialTheme.typography.bodySmall)
                if(candidate==null) Text("Сохранённых рабочих продолжений пока нет.") else {
                    Text("Вариант ${variant+1} из ${candidates.size} · ${candidate.sans.size} полуходов")
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick={variant--},enabled=variant>0) { Text("Предыдущий вариант") }
                        TextButton(onClick={variant++},enabled=variant<candidates.lastIndex) { Text("Следующий вариант") }
                    }
                    Text("Подтверждено: $verified · видеочекпоинт: ${candidate.checkpointPlies} · альтернатив: ${candidate.alternatives}",
                        style=MaterialTheme.typography.bodySmall)
                    Text("Источник: ${candidate.source}",style=MaterialTheme.typography.bodySmall)
                    Text(if(ply==0) "Начальная позиция" else "После полухода $ply: ${candidate.sans[ply-1]} · ${if(ply<=verified) "подтверждено" else "предположение"}")
                    position.onSuccess { BoardGrid(squaresFromFen(it.fen)) }
                        .onFailure { Text("Не удалось построить доску: ${it.message}",color=MaterialTheme.colorScheme.error) }
                    Slider(value=ply.toFloat(),onValueChange={ply=it.toInt().coerceIn(0,candidate.sans.size)},
                        valueRange=0f..candidate.sans.size.toFloat())
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick={ply--},enabled=ply>0) { Text("← Назад") }
                        Button(onClick={ply++},enabled=ply<candidate.sans.size) { Text("Далее →") }
                    }
                    val line=candidate.sans.mapIndexed { index,san ->
                        val move=if(index%2==0) "${index/2+1}. $san" else san
                        if(index+1==ply) "【$move】" else move
                    }.joinToString(" ")
                    Text(line)
                }
                TextButton(onClick=onClose,modifier=Modifier.align(Alignment.End)) { Text("Закрыть") }
            }
        }
    }
}

internal fun wallTime(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault())
    .format(java.time.format.DateTimeFormatter.ofPattern("dd.MM HH:mm"))

@Composable
private fun BoardGrid(squares: String) {
    val pieces=remember { mapOf('k' to "♚",'q' to "♛",'r' to "♜",'b' to "♝",'n' to "♞",'p' to "♟\uFE0E") }
    val paint=remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textAlign=android.graphics.Paint.Align.CENTER
        typeface=android.graphics.Typeface.create("sans-serif",android.graphics.Typeface.NORMAL)
        strokeJoin=android.graphics.Paint.Join.ROUND
    } }
    Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
        Surface(Modifier.widthIn(max=280.dp).fillMaxWidth().aspectRatio(1f),
            shape=RoundedCornerShape(10.dp),color=Color(0xFF344A40),shadowElevation=2.dp) {
            Canvas(Modifier.fillMaxSize().semantics { contentDescription="Шахматная доска, белые снизу" }) {
                val margin=12.dp.toPx()
                val cell=(size.minDimension-2*margin)/8
                for(rank in 0 until 8) for(file in 0 until 8) {
                    val x=margin+file*cell;val y=margin+rank*cell
                    drawRect(if((rank+file)%2==0) Color(0xFFF2EBDD) else Color(0xFF93A58E),
                        topLeft=Offset(x,y),size=Size(cell,cell))
                    val piece=squares.getOrNull(rank*8+file) ?: '.'
                    val glyph=pieces[piece.lowercaseChar()] ?: continue
                    paint.textSize=cell*.83f
                    val baseline=y+cell/2-(paint.ascent()+paint.descent())/2
                    // Solid glyph for both sides: white pieces have an opaque
                    // white body, rather than the hollow Unicode white symbols.
                    paint.style=android.graphics.Paint.Style.STROKE
                    paint.strokeWidth=if(piece.isUpperCase()) 1.1.dp.toPx() else .55.dp.toPx()
                    paint.color=if(piece.isUpperCase()) 0xFF344039.toInt() else 0xFFE8E5D9.toInt()
                    drawContext.canvas.nativeCanvas.drawText(glyph,x+cell/2,baseline,paint)
                    paint.style=android.graphics.Paint.Style.FILL
                    paint.color=if(piece.isUpperCase()) 0xFFFFFEF7.toInt() else 0xFF252D29.toInt()
                    drawContext.canvas.nativeCanvas.drawText(glyph,x+cell/2,baseline,paint)
                }
                paint.style=android.graphics.Paint.Style.FILL
                paint.color=0xFFD9E2D7.toInt();paint.textSize=8.dp.toPx()
                for(index in 0 until 8) {
                    drawContext.canvas.nativeCanvas.drawText(('a'+index).toString(),margin+(index+.5f)*cell,
                        size.height-3.dp.toPx(),paint)
                    val y=margin+(index+.5f)*cell-(paint.ascent()+paint.descent())/2
                    drawContext.canvas.nativeCanvas.drawText((8-index).toString(),margin/2,y,paint)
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

@Composable
private fun SetupStatus(check: BoardSetupCheck.State, nowMs: Long) {
    val fresh = nowMs - check.observedAtMs in 0..BoardSetupCheck.MAX_GAP_MS
    val message = when {
        !fresh -> "Ждём свежие кадры · проверка ещё не пройдена"
        check.problem != null -> when (check.problem) {
            BoardSetupCheck.Problem.NO_BOARD -> "Не удаётся удержать доску. Покажите все клетки, проверьте свет и уберите руки."
            BoardSetupCheck.Problem.EDGE -> "Край доски слишком близко к краю кадра. Оставьте небольшой запас со всех сторон."
            BoardSetupCheck.Problem.TOO_SMALL -> "Доска слишком мала в кадре. Приблизьте телефон, сохранив все углы."
            BoardSetupCheck.Problem.PERSPECTIVE -> "Слишком косой ракурс. Поднимите камеру ближе к виду сверху."
            BoardSetupCheck.Problem.POSITION -> "Расстановка не согласуется с этой партией. Сверьте фигуры; проверьте свет и ракурс."
            BoardSetupCheck.Problem.MOVING -> "Телефон или границы доски сместились. Закрепите телефон — проверка начнётся заново."
            BoardSetupCheck.Problem.FRAME_GAP -> "Кадры поступают с перебоями. Ждём непрерывное наблюдение."
        }
        else -> when (check.stage) {
            BoardSetupCheck.Stage.STABILIZING -> "1/2 · проверяем неподвижную доску: ${check.seconds}/10 с · кадров: ${check.frames}"
            BoardSetupCheck.Stage.AWAIT_OCCLUSION -> "Доска удерживается. Нажмите «Проверить перекрытие», затем закройте объектив на 2 секунды."
            BoardSetupCheck.Stage.COVER -> "Закройте объектив непрозрачной карточкой на 2 секунды, не сдвигая телефон. Фигуры не трогайте."
            BoardSetupCheck.Stage.UNCOVER -> "Перекрытие замечено. Уберите карточку и руки — проверим восстановление доски."
            BoardSetupCheck.Stage.RECOVERING -> "2/2 · доска найдена снова: ${check.seconds}/10 с · кадров: ${check.frames}"
            BoardSetupCheck.Stage.READY -> "Проверка пройдена: доска удерживается, позиция согласована, после перекрытия восстановлена."
        }
    }
    Text(message, color=if (check.problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    if (check.losses > 0) Text("Сбросов проверки: ${check.losses}",style=MaterialTheme.typography.bodySmall)
    if (check.canStart(nowMs)) Text("Результат относится к текущему ракурсу. Не сдвигайте телефон во время игры.",style=MaterialTheme.typography.bodySmall)
}
