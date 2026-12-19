package dev.chessvision.app.ui

import androidx.camera.view.PreviewView
import androidx.activity.compose.BackHandler
import dev.chessvision.app.recovery.WorkingHint
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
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
    onDeep: () -> Unit,
    onHint:(WorkingHint)->Unit,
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
    var showLog by remember(current?.id) { mutableStateOf(false) }
    var clock by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(active,preparing) {
        while(active || preparing) { clock=android.os.SystemClock.elapsedRealtime(); delay(500) }
    }
    // A new frame may arrive between timer ticks. Compare against the actual
    // monotonic clock, otherwise fresh frames briefly appear to be in the future.
    val observedNow=android.os.SystemClock.elapsedRealtime()
    val visible=state.position!=null && observedNow-state.lastFrameAtMs in 0..3000
    val pending=current?.uncertainties?.size ?: 0
    val analyzing=sessions.postGameAnalysis=="RUNNING" || sessions.postGameAnalysis=="VIDEO_RUNNING"
    val blockingAnalysis=sessions.postGameAnalysis=="RUNNING"
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    val gamesScroll=androidx.compose.foundation.lazy.rememberLazyListState()
    var origin by rememberSaveable { mutableStateOf(Page.HOME) }
    var previous by rememberSaveable { mutableStateOf(Page.HOME) }
    var opening by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    var oldId by remember { mutableStateOf<String?>(null) }
    var showIssues by remember(current?.id) { mutableStateOf(false) }
    fun newGame() { previous=page;page=Page.NEW }
    fun back() {
        when {
            preparing -> onCancelPreparation()
            page==Page.NEW -> page=previous
            page==Page.GAME -> page=origin
            else -> page=Page.HOME
        }
    }
    BackHandler(enabled=!active && (preparing || page!=Page.HOME)) { if(!creating) back() }
    LaunchedEffect(current?.id,active,preparing,sessions.error,opening,creating) {
        if(active || preparing) page=Page.GAME
        if(sessions.error!=null) { creating=false;opening=null }
        if(current!=null && current.id==opening) { opening=null;page=Page.GAME }
        if(creating && current!=null && current.id!=oldId) {
            creating=false;page=Page.GAME;onPrepare()
        }
        if(sessions.loaded && current==null && page==Page.GAME) page=Page.HOME
    }
    MaterialTheme(colorScheme=ChessColors) {
        Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) {
            if(!active && !preparing && (page==Page.HOME || page==Page.LIBRARY)) {
                Library(page,sessions,analyzing,gamesScroll,{ if(it==Page.NEW) newGame() else page=it },onStorage) { id ->
                    origin=page
                    if(id==current?.id) page=Page.GAME
                    else { opening=id;onOpen(id) }
                }
            } else if(!active && !preparing && page==Page.NEW) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    GameBar("Новая партия",{ if(!creating) back() })
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement=Arrangement.spacedBy(18.dp)) {
                        BoardGrid(squaresFromFen(BayesianMoveTracker.START_FEN))
                        Text("Перед записью",style=MaterialTheme.typography.headlineSmall)
                        Text("Расставьте фигуры в начальную позицию. Закрепите телефон так, чтобы в кадре были все четыре угла доски.")
                        Text("После проверки ракурса вы сможете включить видео и начать запись.")
                        if(analyzing) Text("Идёт разбор другой партии. При переходе к камере он остановится. Сохранённые данные останутся.",color=MaterialTheme.colorScheme.error)
                        sessions.error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                        Button(onClick={
                            if(previous!=Page.GAME) origin=previous
                            if(analyzing) onStopAnalysis()
                            if(current!=null && current.emptyDraft() &&
                                sessions.journal.frames==0L &&
                                current.startFen==BayesianMoveTracker.START_FEN &&
                                sessions.journal.revisions==0L && current.uncertainties.isEmpty()) {
                                page=Page.GAME;onPrepare()
                            } else { oldId=current?.id;creating=true;onNew() }
                        },enabled=!creating && sessions.loaded,modifier=Modifier.fillMaxWidth().heightIn(min=54.dp)) {
                            Text(if(analyzing) "Остановить разбор и открыть камеру" else "Подготовить камеру")
                        }
                    }
                }
            } else {
                key(current?.id,previewView) {
                    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                        if(!active && !preparing) GameBar("Партия",::back,if(!exportingFile && !loadingWorking) ::newGame else null)
                        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                            verticalArrangement=Arrangement.spacedBy(12.dp)) {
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
                                    val lite=sessions.liveLite
                                    if(lite!=null && (sessions.workingConflict || lite.reviewFen!=current?.startFen)) {
                                        val draft=lite.sans.joinToString(" ")
                                        val sec=lite.analyzedThroughMs/1000
                                        Text("Рабочая версия Lite · снимки до %d:%02d".format(sec/60,sec%60))
                                        Text(draft,style=MaterialTheme.typography.titleMedium)
                                        remember(lite.reviewFen,draft) {
                                            runCatching { GameHistory.replay(requireNotNull(lite.reviewFen),draft) }
                                        }.onSuccess { BoardGrid(squaresFromFen(it.fen)) }
                                    } else if(sessions.workingConflict) Text("Позиция расходится с протоколом. Продолжаем запись и поиск вариантов.",color=MaterialTheme.colorScheme.error)
                                    else sessions.workingTranscript?.takeIf(String::isNotBlank)?.let { draft ->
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
                                    if(current?.moves.isNullOrEmpty() && current?.startFen==BayesianMoveTracker.START_FEN)
                                        Text("Проверьте первый и восьмой ряды. Кони на b и g, слоны на c и f. Камера может их перепутать.",
                                            style=MaterialTheme.typography.bodySmall)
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
                                    Text(if(sessions.journal.frames==0L && current.moves.isEmpty()) "Готовимся к партии" else gameDate(current.createdAtMs),
                                        style=MaterialTheme.typography.titleLarge)
                                    Text(current.resultLabel(),color=MaterialTheme.colorScheme.onSurfaceVariant)
                                    sessions.setupWarning?.let { message ->
                                        Surface(color=Color(0xFFFFEAC2),shape=RoundedCornerShape(12.dp)) {
                                            Text(message,Modifier.padding(12.dp),color=Color(0xFF60400C))
                                        }
                                    }
                                    if(!current.emptyDraft() || sessions.journal.frames>0L) {
                                        Button(onClick={
                                            loadingWorking=true;workingError=null
                                            onLoadWorking(current) { result ->
                                                loadingWorking=false
                                                result.onSuccess { workingReview=it }.onFailure { workingError=it.message ?: "Не удалось прочитать рабочий протокол" }
                                            }
                                        },enabled=!loadingWorking,modifier=Modifier.fillMaxWidth()) { Text("Рабочий протокол и доска") }
                                        if(loadingWorking) LinearProgressIndicator(Modifier.fillMaxWidth())
                                        workingError?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                                        if(exportingFile) {
                                            LinearProgressIndicator(Modifier.fillMaxWidth())
                                            Text("Готовим файл протокола из сохранённых наблюдений…")
                                        }
                                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                            FilledTonalButton(onClick={exporting=current},modifier=Modifier.weight(1f),enabled=!blockingAnalysis && !exportingFile) { Text("Экспорт") }
                                            if(current.status!=SessionStatus.FINISHED) OutlinedButton(onClick={finishing=current},modifier=Modifier.weight(1.4f),contentPadding=PaddingValues(horizontal=6.dp),enabled=!blockingAnalysis) { Text("Завершить партию") }
                                        }
                                    }
                                    sessions.inferredFromPly?.let { from ->
                                        Text("После полухода $from история восстановлена по видео и может содержать ошибки.",
                                            color=MaterialTheme.colorScheme.error)
                                    }
                                    if(current.status!=SessionStatus.FINISHED) OutlinedButton(onClick=onPrepare,enabled=!analyzing,modifier=Modifier.fillMaxWidth()) {
                                        Text(if(sessions.journal.frames==0L) "Подготовить камеру" else "Продолжить запись")
                                    }
                                    if(!current.emptyDraft() || sessions.journal.frames>0L || analyzing || pending>0) {
                                        Surface(shape=RoundedCornerShape(18.dp),modifier=Modifier.fillMaxWidth()) {
                                            Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                                Text("Разбор партии",style=MaterialTheme.typography.titleMedium)
                                                if(analyzing) {
                                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                                    Text(sessions.analysisProgress?.let(::analysisLabel)
                                                        ?: "Проверяем сохранённые наблюдения…")
                                                    OutlinedButton(onClick=onStopAnalysis,modifier=Modifier.fillMaxWidth()) { Text("Остановить анализ") }
                                                }
                                                else if(sessions.postGameAnalysis=="STOPPED_BY_USER") {
                                                    Text("Анализ остановлен. Партия, видео и уже найденные варианты сохранены.")
                                                    TextButton(onClick=onResumeAnalysis) { Text("Продолжить анализ") }
                                                }
                                                else if(sessions.postGameAnalysis?.startsWith("WORKING_REPLAY_DONE:")==true) {
                                                    Text(replayLabel(sessions.postGameAnalysis))
                                                }
                                                else if(sessions.postGameAnalysis=="VIDEO_ERROR") Text("Разбор прервался из-за ошибки. Новый протокол не сохранён.")
                                                else if(sessions.postGameAnalysis=="VIDEO_CHANGED") Text("Данные партии изменились. Результат разбора не применён.")
                                                else Text(if(pending==0) "Неразрешённых спорных участков нет" else "Осталось разобрать: $pending. Сессия уже сохранена; разбор можно отложить.")
                                                if(!analyzing && current.videos.singleOrNull()?.status==VideoStatus.READY) {
                                                    OutlinedButton(onClick=onDeep,modifier=Modifier.fillMaxWidth()) { Text("Разобрать видео с начала") }
                                                    Text("Создаст отдельный рабочий вариант, даже если прежние ходы уже подтверждены.",style=MaterialTheme.typography.bodySmall)
                                                }
                                                if(analyzing || sessions.journal.frames>0L || sessions.analysisEvents.isNotEmpty() || sessions.reviewMoments.isNotEmpty()) {
                                                    OutlinedButton(onClick={showLog=true},modifier=Modifier.fillMaxWidth()) { Text("Журнал разбора") }
                                                }
                                                val restored=sessions.journal.issues.count { it.state=="RESOLVED" }
                                                val manual=sessions.journal.issues.count { it.state=="RESOLVED_MANUAL" }
                                                if(restored+manual>0) Text("Восстановлено автоматически: $restored · проверено вручную: $manual")
                                                Text("Подтверждено полуходов: ${GameExport.verifiedPrefixCount(current)}",style=MaterialTheme.typography.bodySmall)
                                            }
                                        }
                                    }
                                    if(!analyzing && sessions.reviewMoments.isNotEmpty()) OutlinedButton(onClick={showIssues=!showIssues},modifier=Modifier.fillMaxWidth()) {
                                        Text(if(showIssues) "Скрыть спорные моменты" else "Спорные моменты (${sessions.reviewMoments.size})")
                                    }
                                    if(!analyzing && showIssues) sessions.reviewMoments.forEachIndexed { index,moment ->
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
                                    TextButton(onClick={details=!details}) { Text(if(details) "Скрыть протокол" else "Подтверждённый протокол и доска") }
                                    if(details) {
                                        BoardGrid(squaresFromFen(current.snapshot().fen))
                                        Text(current.snapshot().moves.ifEmpty { "Ходов пока нет" })
                                        TextButton(onClick={editing=current},enabled=current.moves.isNotEmpty() && !blockingAnalysis) { Text("Исправить отдельный ход") }
                                        Text("FEN: ${current.snapshot().fen}",style=MaterialTheme.typography.bodySmall)
                                    }
                                    sessions.error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                    }
                }
            }
            if(!active && !preparing && page==Page.GAME) {
                editing?.let { game -> MoveHistoryDialog(game,{editing=null}) { edit,discard -> editing=null;onEdit(edit,discard) } }
                finishing?.let { game -> FinishGameDialog(game,{finishing=null}) { r,d,b -> finishing=null;onFinish(r,d,b) } }
                exporting?.let { game -> ExportDialog(game,{exporting=null}) { g,f,s -> exporting=null;onExport(g,f,s) } }
                if(showLog && current!=null && !active && !preparing) {
                    AnalysisLogDialog(current,sessions,analyzing,{showLog=false},
                        {file,time->playing=file to time},{reviewing=it to sessions.journal.revisions})
                }
                reviewing?.let { (moment,revisions) -> current?.let { game ->
                    ReviewMomentDialog(game,moment,revisions,{reviewing=null},
                        {file,offset->playing=file to offset},
                        sessions.workingTranscript) { reviewing=null;showLog=false;onHint(it) }
                } }
                playing?.let { (file,offset) -> current?.let { LocalVideoDialog(it,file,offset) { playing=null } } }
                workingReview?.let { candidates -> current?.let { game ->
                    WorkingHistoryDialog(game,candidates,sessions.inferredFromPly,sessions.journal.revisions,
                        !analyzing,{ workingReview=null;onHint(it) }) { workingReview=null }
                } }
            }
        }
    }
}

@Composable
private fun WorkingHistoryDialog(game:SavedGame,candidates:List<WorkingPgnCandidate>,
    inferredFromPly:Int?,revisions:Long,canHint:Boolean,onHint:(WorkingHint)->Unit,onClose:()->Unit) {
    var variant by remember(game.id,candidates) { mutableIntStateOf(0) }
    var ply by remember(game.id,candidates,variant) { mutableIntStateOf(0) }
    val candidate=candidates.getOrNull(variant)
    val verified=if(candidate?.reviewFen!=null) 0 else minOf(GameExport.verifiedPrefixCount(game),inferredFromPly ?: Int.MAX_VALUE)
    val position=remember(game.startFen,candidate,ply) {
        runCatching { GameHistory.replay(candidate?.reviewFen ?: game.startFen,candidate?.sans?.take(ply)?.joinToString(" ").orEmpty()) }
    }
    Dialog(onDismissRequest=onClose) {
        Surface(shape=MaterialTheme.shapes.large,modifier=Modifier.fillMaxWidth().heightIn(max=700.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("Рабочий протокол",style=MaterialTheme.typography.titleLarge)
                Text("Это варианты из сохранённых наблюдений. Ходы после подтверждённого префикса могут быть ошибочными.",
                    style=MaterialTheme.typography.bodySmall)
                if(candidate==null) Text("Сохранённых рабочих продолжений пока нет.") else {
                    Text(if(candidates.size==1) "Полуходов в записи: ${candidate.sans.size}" else "Вариант ${variant+1} из ${candidates.size} · ${candidate.sans.size} полуходов")
                    if(candidates.size>1) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick={variant--},enabled=variant>0) { Text("← Предыдущий") }
                        TextButton(onClick={variant++},enabled=variant<candidates.lastIndex) { Text("Следующий →") }
                    }
                    val source=when {
                        candidate.source=="live-lite" -> "Lite во время игры · снимки до %d:%02d".format(
                            candidate.analyzedThroughMs/60000,candidate.analyzedThroughMs/1000%60)
                        candidate.source=="live-independent" -> "Независимая запись во время игры"
                        candidate.source.startsWith("deep-correction-") -> "После правки на доске"
                        candidate.reviewFen!=null -> if(candidate.reviewFen==game.startFen) "Независимый разбор видео"
                            else "По видео · изменена стартовая расстановка, проверьте доску"
                        candidate.source.startsWith("hint-") -> "Подсказка на полуходе ${candidate.source.removePrefix("hint-")}"
                        candidate.source=="before-hint" -> "До подсказки"
                        candidate.source=="replay" -> "После разбора"
                        candidate.source=="previous-replay" -> "Предыдущий разбор"
                        candidate.source=="saved" -> "Основная запись"
                        candidate.source=="live" -> "Во время игры"
                        else -> "По видео"
                    }
                    dev.chessvision.app.recovery.VideoLineSearch.setupWarning(game.startFen,candidate.reviewFen)?.let {
                        Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                    }
                    Text("$source · подтверждено полуходов: $verified",style=MaterialTheme.typography.bodySmall)
                    Text(if(ply==0) "Начальная позиция" else "После полухода $ply: ${candidate.sans[ply-1]} · ${if(ply<=verified) "подтверждено" else "предположение"}")
                    position.onSuccess { BoardGrid(squaresFromFen(it.fen)) }
                        .onFailure { Text("Не удалось построить доску: ${it.message}",color=MaterialTheme.colorScheme.error) }
                    Slider(value=ply.toFloat(),onValueChange={ply=it.toInt().coerceIn(0,candidate.sans.size)},
                        valueRange=0f..candidate.sans.size.toFloat())
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick={ply--},enabled=ply>0) { Text("← Назад") }
                        Button(onClick={ply++},enabled=ply<candidate.sans.size) { Text("Далее →") }
                    }
                    if(game.videos.any { it.status==VideoStatus.READY }) key(candidate) {
                        PhotoAfterMove(game,candidate,ply)
                    }
                    if(canHint && game.videos.singleOrNull()?.status==VideoStatus.READY) {
                        if(position.isSuccess) key(variant,ply) {
                            HintPicker(game,revisions,candidate.sans.take(ply),position.getOrThrow().fen,onHint,candidate.reviewFen)
                        }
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

internal fun boardIndex(p:Offset,width:Int,margin:Float):Int? {
    val cell=(width-2*margin)/8
    if(cell<=0 || p.x<margin || p.y<margin || p.x>=width-margin || p.y>=width-margin) return null
    return ((p.y-margin)/cell).toInt()*8+((p.x-margin)/cell).toInt()
}

@Composable
internal fun BoardGrid(squares: String,compact:Boolean=false,selected:Int?=null,targets:Set<Int> = emptySet(),
    canDrag:(Int)->Boolean={false},onSquare:((Int)->Unit)?=null) {
    val currentSelected by rememberUpdatedState(selected)
    val draggable by rememberUpdatedState(canDrag)
    val currentTap by rememberUpdatedState(onSquare)
    var drag by remember(squares) { mutableStateOf<Offset?>(null) }
    val touch=if(onSquare==null) Modifier else Modifier.pointerInput(squares,compact) {
        val margin=if(compact) 0f else 12.dp.toPx()
        detectTapGestures { p -> boardIndex(p,size.width,margin)?.let { currentTap?.invoke(it) } }
    }.pointerInput(squares,compact) {
        val margin=if(compact) 0f else 12.dp.toPx()
        var origin:Int?=null
        detectDragGestures(onDragStart={ p ->
            origin=boardIndex(p,size.width,margin)?.takeIf(draggable)
            origin?.let { if(it!=currentSelected) currentTap?.invoke(it) }
            drag=p
        },onDragCancel={drag=null},onDragEnd={
            val destination=drag?.let { boardIndex(it,size.width,margin) }
            drag=null
            if(origin!=null && destination!=null && destination!=origin) currentTap?.invoke(destination)
        }) { change,_ -> change.consume();drag=change.position }
    }
    val pieces=remember { mapOf('k' to "♚",'q' to "♛",'r' to "♜",'b' to "♝",'n' to "♞",'p' to "♟\uFE0E") }
    val paint=remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textAlign=android.graphics.Paint.Align.CENTER
        typeface=android.graphics.Typeface.create("sans-serif",android.graphics.Typeface.NORMAL)
        strokeJoin=android.graphics.Paint.Join.ROUND
    } }
    Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
        Surface(Modifier.widthIn(max=280.dp).fillMaxWidth().aspectRatio(1f),
            shape=RoundedCornerShape(10.dp),color=Color(0xFF344A40),shadowElevation=2.dp) {
            Canvas(Modifier.fillMaxSize().then(touch).semantics { contentDescription="Шахматная доска, белые снизу" }) {
                val margin=if(compact) 0f else 12.dp.toPx()
                val cell=(size.minDimension-2*margin)/8
                for(rank in 0 until 8) for(file in 0 until 8) {
                    val x=margin+file*cell;val y=margin+rank*cell
                    drawRect(if((rank+file)%2==0) Color(0xFFF2EBDD) else Color(0xFF93A58E),
                        topLeft=Offset(x,y),size=Size(cell,cell))
                    val index=rank*8+file
                    if(index==selected || index in targets)
                        drawRect(if(index==selected) Color(0xFFE8B856) else Color(0x9955C696),
                            topLeft=Offset(x,y),size=Size(cell,cell))
                    if(index in targets) drawCircle(Color(0xBB184B3D),cell*.12f,Offset(x+cell/2,y+cell/2))
                    val piece=squares.getOrNull(index) ?: '.'
                    val glyph=pieces[piece.lowercaseChar()] ?: continue
                    paint.textSize=cell*.83f
                    val baseline=y+cell/2-(paint.ascent()+paint.descent())/2
                    // Solid glyph for both sides: white pieces have an opaque
                    // white body, rather than the hollow Unicode white symbols.
                    paint.style=android.graphics.Paint.Style.STROKE
                    paint.strokeWidth=if(compact) .4.dp.toPx() else if(piece.isUpperCase()) 1.1.dp.toPx() else .55.dp.toPx()
                    paint.color=if(piece.isUpperCase()) 0xFF344039.toInt() else 0xFFE8E5D9.toInt()
                    drawContext.canvas.nativeCanvas.drawText(glyph,x+cell/2,baseline,paint)
                    paint.style=android.graphics.Paint.Style.FILL
                    paint.color=if(piece.isUpperCase()) 0xFFFFFEF7.toInt() else 0xFF252D29.toInt()
                    drawContext.canvas.nativeCanvas.drawText(glyph,x+cell/2,baseline,paint)
                }
                drag?.let { p ->
                    selected?.let { index ->
                        drawLine(Color(0xCC235949),Offset(margin+(index%8+.5f)*cell,margin+(index/8+.5f)*cell),p,4.dp.toPx())
                        drawCircle(Color(0xFF235949),cell*.25f,p)
                    }
                }
                paint.style=android.graphics.Paint.Style.FILL
                if(compact) return@Canvas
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

internal fun squaresFromFen(fen: String): String = buildString {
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
