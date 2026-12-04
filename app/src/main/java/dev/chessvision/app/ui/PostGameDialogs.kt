package dev.chessvision.app.ui

import android.widget.VideoView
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

@Composable
fun ReviewMomentDialog(game: SavedGame,moment: ReviewMoment,revisions: Long,onDismiss: ()->Unit,
    onApply: (ManualReview)->Unit,onVideo: (String,Long)->Unit) {
    // Freeze the reviewed basis; a concurrent automatic correction must reject this edit.
    val basis=remember { HistoryBasis.of(game) }
    var text by remember { mutableStateOf(game.snapshot().moves) }
    var checked by remember { mutableStateOf<String?>(null) }
    var acknowledged by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest=onDismiss,title={Text("Разбор спорного участка")},text={
        Column(Modifier.heightIn(max=500.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(issueReason(moment.issue.reason))
            Text("Опора до спора: ${moment.issue.anchorMoves.ifBlank { "Начальная позиция" }}")
            moment.videoFile?.let { file -> TextButton(onClick={onVideo(file,moment.offsetMs ?: 0)}) { Text("Посмотреть видео момента") } }
            Text("Сверьте порядок ходов по видео или своим записям. Укажите полный протокол партии в SAN; если ходов не было, оставьте запись без изменений.")
            OutlinedTextField(value=text,onValueChange={text=it;checked=null;acknowledged=false;error=null},
                keyboardOptions=KeyboardOptions(capitalization=KeyboardCapitalization.None,autoCorrectEnabled=false,keyboardType=KeyboardType.Ascii),
                label={Text("Полный протокол SAN")},modifier=Modifier.fillMaxWidth(),minLines=3,maxLines=6)
            TextButton(onClick={
                error=null;acknowledged=false
                checked=try { GameHistory.replay(game.startFen,text).moves } catch(_:Exception) {error="Есть нелегальный ход или ошибка SAN. Проверьте протокол.";null}
            }) { Text("Проверить протокол") }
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
