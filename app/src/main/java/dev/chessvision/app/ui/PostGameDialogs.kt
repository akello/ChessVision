package dev.chessvision.app.ui

import android.widget.VideoView
import dev.chessvision.app.recovery.WorkingHint
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import dev.chessvision.app.session.*
import kotlinx.coroutines.delay
import java.io.File
import androidx.compose.foundation.text.selection.SelectionContainer

@Composable
fun AnalysisLogDialog(game:SavedGame,sessions:SessionState,analyzing:Boolean,onClose:()->Unit,
    onVideo:(String,Long)->Unit,onHelp:(ReviewMoment)->Unit) {
    val clip=game.videos.singleOrNull()?.takeIf { it.status==VideoStatus.READY }
    AlertDialog(onDismissRequest=onClose,title={Text("Журнал разбора")},text={
        Column(Modifier.heightIn(max=520.dp).verticalScroll(rememberScrollState()),
            verticalArrangement=Arrangement.spacedBy(8.dp)) {
            sessions.analysisProgress?.let { Text(analysisLabel(it)) }
            sessions.reviewMoments.firstOrNull()?.let { first ->
                Text("Первый открытый вопрос · "+issueReason(first.issue.reason),style=MaterialTheme.typography.titleSmall)
                first.videoFile?.let { file ->
                    TextButton(onClick={onVideo(file,((first.offsetMs ?: 0)-3000).coerceAtLeast(0))}) {
                        Text("Посмотреть момент · "+videoTime(first.offsetMs ?: 0))
                    }
                }
                if(analyzing) Text("Можно продолжать без ответа. Чтобы исправить ходы, дождитесь конца разбора или остановите его.")
                else OutlinedButton(onClick={onHelp(first)}) { Text(if(first.videoFile!=null) "Сверить ход с видео" else "Проверить ход") }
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
    onApply: (ManualReview)->Unit,onVideo: (String,Long)->Unit,working:String?=null,onHint:(WorkingHint)->Unit) {
    // Freeze the reviewed basis; a concurrent automatic correction must reject this edit.
    val basis=remember { HistoryBasis.of(game) }
    val anchor=remember { GameHistory.sans(moment.issue.anchorMoves) }
    val draft=remember { GameHistory.sans(working.orEmpty()).takeIf {
        it.size>anchor.size && it.take(anchor.size)==anchor && it.take(basis.sans.size)==basis.sans
    } ?: basis.sans.takeIf { it.size>anchor.size && it.take(anchor.size)==anchor } }
    var choosing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    val choices=remember { HistoryEditing.choices(moment.issue.anchorFen) }
    var choiceError by remember { mutableStateOf<String?>(null) }
    var text by remember { mutableStateOf(game.snapshot().moves) }
    var checked by remember { mutableStateOf<String?>(null) }
    var acknowledged by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest=onDismiss,title={Text("Разбор спорного участка")},text={
        Column(Modifier.heightIn(max=500.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(issueReason(moment.issue.reason))
            Text("Опора до спора: ${moment.issue.anchorMoves.ifBlank { "Начальная позиция" }}")
            val turn=if(moment.issue.anchorFen.split(' ').getOrNull(1)=="b") "чёрных" else "белых"
            Text("Какой ход был у $turn после этой позиции?",style=MaterialTheme.typography.titleMedium)
            BoardGrid(squaresFromFen(moment.issue.anchorFen))
            moment.videoFile?.let { file -> TextButton(onClick={onVideo(file,((moment.offsetMs ?: 0)-3000).coerceAtLeast(0))}) {
                Text("Посмотреть с трёх секунд до момента · "+videoTime(moment.offsetMs ?: 0))
            } }
            if(game.videos.singleOrNull()?.status==VideoStatus.READY && anchor.take(basis.sans.size)==basis.sans) {
                HintPicker(game,revisions,anchor,moment.issue.anchorFen,onHint)
                HorizontalDivider()
                Text("Или исправить весь протокол вручную",style=MaterialTheme.typography.titleSmall)
            } else Text("Чтобы пересчитать продолжение, откройте рабочую доску и перейдите к позиции после сохранённых ходов.")
            if(draft!=null) {
                Text("Рабочий вариант — ${draft[anchor.size]}. Можно взять его за основу и проверить продолжение.")
                OutlinedButton(onClick={
                    text=draft.joinToString(" ");selected=draft[anchor.size];checked=null;acknowledged=false;error=null;choiceError=null
                }) { Text("Да, взять этот вариант") }
            }
            if(draft==null && anchor!=basis.sans) {
                Text("Опора спора отличается от сохранённой истории. Сверьте полный протокол вручную.")
            } else Box {
                TextButton(onClick={choosing=true}) { Text(if(draft!=null) "Был другой ход" else "Выбрать ход") }
                DropdownMenu(expanded=choosing,onDismissRequest={choosing=false}) {
                    choices.forEach { san ->
                        DropdownMenuItem(text={Text(san)},onClick={
                            choosing=false;acknowledged=false;checked=null;error=null;choiceError=null
                            runCatching {
                                if(draft!=null) HistoryEditing.suggest(game,draft,anchor.size,san)
                                else (anchor+san).joinToString(" ")
                            }.onSuccess { text=it;selected=san }.onFailure { selected=null;choiceError=it.message }
                        })
                    }
                }
            }
            selected?.let { Text("В черновике выбран ход $it. Проверьте продолжение ниже.") }
            choiceError?.let { Text(it,color=MaterialTheme.colorScheme.error) }
            Text("Если не помните, выберите «Разобрать позже». Изменения сохраняются только после проверки всей записи.")
            Text("Сверьте порядок ходов по видео или своим записям. Укажите полный протокол партии в SAN; если ходов не было, оставьте запись без изменений.")
            OutlinedTextField(value=text,onValueChange={text=it;selected=null;checked=null;acknowledged=false;error=null;choiceError=null},
                keyboardOptions=KeyboardOptions(capitalization=KeyboardCapitalization.None,autoCorrectEnabled=false,keyboardType=KeyboardType.Ascii),
                label={Text("Полный протокол SAN")},modifier=Modifier.fillMaxWidth(),minLines=3,maxLines=6)
            TextButton(onClick={
                error=null;acknowledged=false
                checked=try { GameHistory.replay(game.startFen,text).moves } catch(_:Exception) {error="Есть нелегальный ход или ошибка SAN. Проверьте протокол.";null}
            },enabled=choiceError==null) { Text("Проверить протокол") }
            error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
            checked?.let { san ->
                Text("Будет сохранено: ${san.ifBlank { "без ходов" }}")
                val after=GameHistory.sans(san)
                val shared=basis.sans.zip(after).takeWhile { it.first==it.second }.size
                Text("Изменится прежних полуходов: ${basis.sans.size-shared}. Кандидат будет снят, результат сброшен. Остальные споры останутся для отдельной проверки.")
                Row {
                    Checkbox(checked=acknowledged,onCheckedChange={acknowledged=it})
                    Text("Я сверил всю указанную последовательность. Подтверждаю правку и разрешение этого участка вручную.")
                }
            }
        }
    },confirmButton={TextButton(onClick={onApply(ManualReview(basis,revisions,moment.issue,checked!!,acknowledged))},
        enabled=checked!=null && acknowledged) {Text("Сохранить разбор")}},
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
internal fun HintPicker(game:SavedGame,revisions:Long,prefix:List<String>,fen:String,onHint:(WorkingHint)->Unit) {
    val basis=remember { HistoryBasis.of(game) }
    val revision=remember { revisions }
    var expanded by remember { mutableStateOf(false) }
    var choice by remember { mutableStateOf<String?>(null) }
    val label=HistoryEditing.label(game.startFen,prefix.size)
    Box {
        OutlinedButton(onClick={expanded=true}) { Text("Подсказать следующий ход · $label ${choice.orEmpty()}") }
        DropdownMenu(expanded=expanded,onDismissRequest={expanded=false}) {
            remember(fen) { HistoryEditing.choices(fen) }.forEach { san ->
                DropdownMenuItem(text={Text("$label $san")},onClick={choice=san;expanded=false})
            }
        }
    }
    choice?.let { san ->
        Text("Оставим начало до этой позиции и ход $label $san. Остальные ходы заново найдём по кадрам. Подтверждённый протокол и результат останутся прежними.")
        Button(onClick={onHint(WorkingHint(basis,revision,prefix,san))}) { Text("Пересчитать продолжение") }
    }
}
