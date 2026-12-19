package dev.chessvision.app.ui

import android.widget.VideoView
import dev.chessvision.app.recovery.WorkingHint
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import dev.chessvision.app.session.*
import kotlinx.coroutines.delay
import java.io.File
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import dev.chessvision.app.video.MovePhoto
import dev.chessvision.app.video.MovePhotos
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import androidx.compose.foundation.text.selection.SelectionContainer

@Composable
fun AnalysisLogDialog(game:SavedGame,sessions:SessionState,analyzing:Boolean,onClose:()->Unit,
    onVideo:(String,Long)->Unit,onHelp:(ReviewMoment)->Unit) {
    val clip=game.videos.singleOrNull()?.takeIf { it.status==VideoStatus.READY }
    AlertDialog(onDismissRequest=onClose,title={Text("Журнал разбора")},text={
        Column(Modifier.heightIn(max=520.dp).verticalScroll(rememberScrollState()),
            verticalArrangement=Arrangement.spacedBy(8.dp)) {
            sessions.analysisProgress?.let { Text(analysisLabel(it)) }
            if(!analyzing) sessions.reviewMoments.firstOrNull()?.let { first ->
                Text("Первый открытый вопрос · "+issueReason(first.issue.reason),style=MaterialTheme.typography.titleSmall)
                first.videoFile?.let { file ->
                    TextButton(onClick={onVideo(file,((first.offsetMs ?: 0)-3000).coerceAtLeast(0))}) {
                        Text("Посмотреть момент · "+videoTime(first.offsetMs ?: 0))
                    }
                }
                OutlinedButton(onClick={onHelp(first)}) { Text(if(first.videoFile!=null) "Сверить ход с видео" else "Проверить ход") }
            }
            if(sessions.analysisEvents.isEmpty()) Text(if(analyzing) "Ожидаем первые события."
                else "Для этого разбора подробный журнал не сохранён. В старых версиях события не записывались.")
            else Text("Последние события сверху",style=MaterialTheme.typography.labelMedium)
            sessions.analysisEvents.asReversed().forEach { event ->
                HorizontalDivider()
                SelectionContainer { Text(event.text) }
                event.offsetMs?.let { time ->
                    if(clip!=null) TextButton(onClick={onVideo(clip.fileName,(time-3000).coerceAtLeast(0))}) {
                        Text("Видео · "+videoTime(time))
                    } else Text(videoTime(time))
                }
            }
        }
    },confirmButton={TextButton(onClick=onClose) { Text("Закрыть") }})
}

@Composable
fun ReviewMomentDialog(game: SavedGame,moment: ReviewMoment,revisions: Long,onDismiss: ()->Unit,
    onVideo: (String,Long)->Unit,working:String?=null,onHint:(WorkingHint)->Unit) {
    // Freeze the reviewed basis; a concurrent automatic correction must reject this edit.
    val basis=remember { HistoryBasis.of(game) }
    val anchor=remember { GameHistory.sans(moment.issue.anchorMoves) }
    val line=remember { GameHistory.sans(working.orEmpty()).takeIf {
        it.take(basis.sans.size)==basis.sans
    } ?: basis.sans }
    var ply by remember { mutableIntStateOf(if(line.take(anchor.size)==anchor) anchor.size else 0) }
    val fen=remember(ply) { GameHistory.replay(game.startFen,line.take(ply).joinToString(" ")).fen }
    AlertDialog(onDismissRequest=onDismiss,title={Text("Разбор спорного участка")},text={
        Column(Modifier.heightIn(max=500.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(issueReason(moment.issue.reason))
            Text("Найдите позицию перед ошибкой и покажите правильные ходы на доске.")
            BoardGrid(squaresFromFen(fen))
            if(line.size>0) {
                Slider(value=ply.toFloat(),onValueChange={ply=it.toInt().coerceIn(0,line.size)},
                    valueRange=0f..line.size.toFloat())
                Row {
                    TextButton(onClick={ply--},enabled=ply>0) { Text("← Назад") }
                    TextButton(onClick={ply++},enabled=ply<line.size) { Text("Далее →") }
                }
            }
            line.getOrNull(ply)?.let { Text("Сейчас в записи — ${HistoryEditing.label(game.startFen,ply)} $it") }
            if(game.videos.singleOrNull()?.status==VideoStatus.READY) key(ply) {
                HintPicker(game,revisions,line.take(ply),fen,onHint)
            } else Text("Для пересчёта нужна одна сохранённая видеозапись.")
            moment.videoFile?.let { file -> TextButton(onClick={onVideo(file,((moment.offsetMs ?: 0)-3000).coerceAtLeast(0))}) {
                Text("Посмотреть с трёх секунд до момента · "+videoTime(moment.offsetMs ?: 0))
            } }
        }
    },confirmButton={},
        dismissButton={TextButton(onClick=onDismiss) {Text("Разобрать позже")}})
}

@Composable
fun LocalVideoDialog(game: SavedGame,name: String,offsetMs: Long,onDismiss: ()->Unit) {
    val context=LocalContext.current
    val file=remember(name) { File(context.filesDir,"recordings/$name") }
    val allowed=game.videos.any { it.fileName==name && it.status in setOf(VideoStatus.READY,VideoStatus.INTERRUPTED) } &&
        File(name).name==name && file.isFile
    var error by remember(name) { mutableStateOf<String?>(null) }
    var prepared by remember(name) { mutableStateOf(false) }
    var time by remember(name) { mutableLongStateOf(0) }
    val player=remember(name) { VideoView(context) }
    DisposableEffect(player) { onDispose { player.stopPlayback() } }
    LaunchedEffect(player) { while(true) { if(prepared) time=player.currentPosition.toLong();delay(500) } }
    Dialog(onDismissRequest=onDismiss) {
        Surface(shape=MaterialTheme.shapes.large) {
            Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text("Видео партии",style=MaterialTheme.typography.titleLarge)
                Text("Ближайшая сохранённая точка: ${videoTime(offsetMs)}")
                if(allowed) AndroidView(factory={player.apply {
                    setOnPreparedListener { media ->
                        prepared=true
                        seekTo(offsetMs.coerceIn(0,(media.duration-1).coerceAtLeast(0).toLong()).toInt())
                        start()
                    }
                    setOnErrorListener { _,_,_->error="Не удалось открыть этот видеофрагмент";true }
                    setVideoPath(file.absolutePath)
                }},modifier=Modifier.fillMaxWidth().height(260.dp))
                else Text("Видео отсутствует на этом телефоне")
                error?.let {Text(it,color=MaterialTheme.colorScheme.error)}
                if(prepared) {
                    Text("${videoTime(time)} / ${videoTime(player.duration.toLong())}")
                    Slider(value=time.toFloat().coerceIn(0f,player.duration.coerceAtLeast(1).toFloat()),
                        onValueChange={time=it.toLong();player.seekTo(it.toInt())},valueRange=0f..player.duration.coerceAtLeast(1).toFloat())
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick={player.seekTo((player.currentPosition-10000).coerceAtLeast(0))}) {Text("−10 с")}
                        TextButton(onClick={if(player.isPlaying) player.pause() else player.start()}) {Text("Пуск / пауза")}
                        TextButton(onClick={player.seekTo((player.currentPosition+10000).coerceAtMost(player.duration))}) {Text("+10 с")}
                    }
                }
                TextButton(onClick=onDismiss) {Text("Закрыть видео")}
            }
        }
    }
}

@Composable
internal fun HintPicker(game:SavedGame,revisions:Long,prefix:List<String>,fen:String,onHint:(WorkingHint)->Unit,reviewFen:String?=null) {
    var editing by remember { mutableStateOf(false) }
    val start=reviewFen ?: game.startFen
    val label=HistoryEditing.label(start,prefix.size)
    OutlinedButton(onClick={editing=true},modifier=Modifier.fillMaxWidth()) {
        Text("Исправить на доске · $label")
    }
    if(!editing) return
    val basis=remember { HistoryBasis.of(game) }
    val revision=remember { revisions }
    var moves by remember { mutableStateOf(emptyList<String>()) }
    val position=remember(moves) { GameHistory.replay(fen,moves.joinToString(" ")).fen }
    val legal=remember(position) { HistoryEditing.destinations(position) }
    var selected by remember(position) { mutableStateOf<Int?>(null) }
    var promotions by remember(position) { mutableStateOf(emptyList<HistoryEditing.Destination>()) }
    val targets=legal.filter { it.from==selected }
    Dialog(onDismissRequest={editing=false}) {
        Surface(shape=MaterialTheme.shapes.large,modifier=Modifier.fillMaxWidth()) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("Исправление ходов",style=MaterialTheme.typography.titleLarge)
                val side=if(position.substringAfter(' ').startsWith("w")) "белых" else "чёрных"
                Text(if(legal.isEmpty()) "Нет легальных ходов" else "Ход $side · Нажмите на фигуру и поле назначения или перетащите её.")
                BoardGrid(squaresFromFen(position),selected=selected,targets=targets.map { it.to }.toSet(),
                    canDrag={ square -> legal.any { it.from==square } }) { square ->
                    val options=legal.filter { it.from==selected && it.to==square }
                    promotions=emptyList()
                    when {
                        options.size==1 -> moves=moves+options.single().san
                        options.size>1 -> promotions=options
                        else -> selected=square.takeIf { it!=selected && legal.any { m -> m.from==square } }
                    }
                }
                if(promotions.isNotEmpty()) {
                    Text("Выберите фигуру для превращения")
                    promotions.forEach { option ->
                        TextButton(onClick={moves=moves+option.san}) { Text(option.san) }
                    }
                }
                if(moves.isNotEmpty()) {
                    Text(moves.mapIndexed { i,san -> "${HistoryEditing.label(start,prefix.size+i)} $san" }.joinToString("  "))
                    Text("Можно сделать ещё ход. Приложение пересчитает продолжение по видео и сохранит отдельный вариант.",
                        style=MaterialTheme.typography.bodySmall)
                    Button(onClick={onHint(WorkingHint(basis,revision,prefix,moves.first(),start,moves.drop(1)))},
                        enabled=promotions.isEmpty(),modifier=Modifier.fillMaxWidth()) { Text("Пересчитать продолжение") }
                }
                Row {
                    TextButton(onClick={moves=moves.dropLast(1)},enabled=moves.isNotEmpty()) { Text("Отменить ход") }
                    TextButton(onClick={editing=false}) { Text("Закрыть") }
                }
            }
        }
    }
}

@Composable
internal fun PhotoAfterMove(game:SavedGame,candidate:WorkingPgnCandidate,ply:Int) {
    val app=LocalContext.current.applicationContext
    var frames by remember { mutableStateOf<Map<Int,MovePhoto>?>(null) }
    var reviewed by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(game.id,candidate) {
        try {
            reviewed=withContext(Dispatchers.IO) { MovePhotos.audit(app,game,candidate) { ensureActive() } }
        } catch(e:kotlinx.coroutines.CancellationException) { throw e }
        catch(_:Exception) { /* Missing audit data must never block the working board. */ }
    }
    var failed by remember { mutableStateOf(false) }
    var show by remember(ply) { mutableStateOf(false) }
    LaunchedEffect(game.id,candidate) {
        try {
            frames=withContext(Dispatchers.IO) { MovePhotos.find(app,game,candidate) { ensureActive() } }
        } catch(e:kotlinx.coroutines.CancellationException) { throw e }
        catch(_:Exception) { failed=true }
    }
    frames?.let { matches ->
        Text("Есть кадр после ${matches.keys.count { it>0 }} из ${candidate.sans.size} полуходов.",
            style=MaterialTheme.typography.bodySmall)
    }
    reviewed?.let { count ->
        Text("Отдельная строгая сверка по Lite совпала с началом варианта на $count полуходов. Основная запись не менялась.",
            style=MaterialTheme.typography.bodySmall)
    }
    val photo=frames?.get(ply)
    val label=if(ply==0) "Начальная позиция" else
        "После ${HistoryEditing.label(candidate.reviewFen ?: game.startFen,ply-1)} ${candidate.sans[ply-1]}"
    when {
        failed -> Text("Не удалось прочитать архив снимков.")
        frames==null -> Text("Сопоставляем ходы со снимками…")
        photo==null -> Text("Для этой позиции нет совпавшего кадра.",style=MaterialTheme.typography.bodySmall)
        else -> {
            OutlinedButton(onClick={show=true},modifier=Modifier.fillMaxWidth()) {
                Text("${if(photo.jpeg!=null) "Фото" else "Кадр видео"} · $label · ${videoTime(photo.ptsUs/1000)}")
            }
            if(show) Dialog(onDismissRequest={show=false}) {
                var image by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
                var done by remember { mutableStateOf(false) }
                LaunchedEffect(photo) {
                    image=withContext(Dispatchers.IO) { runCatching { photo.load(app) }.getOrNull() }
                    done=true
                }
                Surface(shape=MaterialTheme.shapes.large) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                        Text("$label · ${videoTime(photo.ptsUs/1000)}",style=MaterialTheme.typography.titleMedium)
                        image?.let { Image(it.asImageBitmap(),label,Modifier.fillMaxWidth().heightIn(max=480.dp)) }
                            ?: if(done) Text("Кадр недоступен.") else LinearProgressIndicator()
                        Text("Кадр подобран по цвету фигур и занятости полей. Проверьте сами фигуры.",
                            style=MaterialTheme.typography.bodySmall)
                        TextButton(onClick={show=false}) { Text("Закрыть") }
                    }
                }
            }
        }
    }
}
