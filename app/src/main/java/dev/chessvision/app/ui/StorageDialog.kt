package dev.chessvision.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.chessvision.app.storage.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun bytes(n:Long):String=when {
    n>=StoragePolicy.GIB -> String.format(Locale.getDefault(),"%.2f ГиБ",n.toDouble()/StoragePolicy.GIB)
    n>=StoragePolicy.MIB -> String.format(Locale.getDefault(),"%.1f МиБ",n.toDouble()/StoragePolicy.MIB)
    else -> String.format(Locale.getDefault(),"%.1f КиБ",n.toDouble()/1024)
}
@Composable fun StorageDialog(onClose:()->Unit,
    onLoad:((Result<StorageSnapshot>)->Unit)->Unit,
    onLimits:(StoragePolicy.Limits,(Result<Unit>)->Unit)->Unit,
    onDelete:(String,DeleteMode,(Result<Unit>)->Unit)->Unit) {
    var data by remember { mutableStateOf<StorageSnapshot?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmation by remember { mutableStateOf<Pair<GameSpace,DeleteMode>?>(null) }
    fun refresh() { busy=true;onLoad { r -> data=r.getOrNull();error=r.exceptionOrNull()?.message;busy=false } }
    fun limits(value:StoragePolicy.Limits) { busy=true;onLimits(value) { r ->
        if(r.isSuccess) refresh() else { busy=false;error=r.exceptionOrNull()?.message }
    } }
    LaunchedEffect(Unit) { refresh() }
    Dialog(onDismissRequest={if(!busy || data==null) onClose()},properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    Text("Хранилище",style=MaterialTheme.typography.headlineSmall)
                    TextButton(onClick=onClose,enabled=!busy || data==null) { Text("Закрыть") }
                }
                if(busy) { LinearProgressIndicator(Modifier.fillMaxWidth());Text("Подождите · проверяем файлы или завершаем текущий анализ") }
                error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                message?.let { Text(it) }
                data?.let { d ->
                    Text("Приложение: ≈ ${bytes(d.total)}",style=MaterialTheme.typography.titleLarge)
                    Text("Данные: ${bytes(d.privateBytes)} · APK и библиотеки: ${bytes(d.installBytes)}")
                    Text("Общая база: ${bytes(d.databaseBytes)} · временные файлы: ${bytes(d.cacheBytes)}")
                    Text("Свободно на телефоне: ${bytes(d.freeBytes)}")
                    OutlinedButton(onClick={refresh()},enabled=!busy) { Text("Обновить объём") }
                    HorizontalDivider()
                    Text("Лимиты новых записей",style=MaterialTheme.typography.titleMedium)
                    Text("JPEG-архив одной записи")
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        listOf(1,2,4,8).forEach { value -> FilterChip(selected=d.limits.imagesGiB==value,
                            onClick={limits(d.limits.copy(imagesGiB=value))},enabled=!busy,label={Text("$value ГиБ")}) }
                    }
                    Text("При заполнении старые кадры прореживаются: остаётся покрытие всей записи и более плотный недавний участок. Видео автоматически не удаляется.")
                    Text("Лимит одного видео")
                    Column {
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            listOf(0,2,4).forEach { value -> FilterChip(selected=d.limits.videoGiB==value,
                                onClick={limits(d.limits.copy(videoGiB=value))},enabled=!busy,label={Text(if(value==0) "Без лимита" else "$value ГиБ")}) }
                        }
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            listOf(8,16).forEach { value -> FilterChip(selected=d.limits.videoGiB==value,
                                onClick={limits(d.limits.copy(videoGiB=value))},enabled=!busy,label={Text("$value ГиБ")}) }
                        }
                    }
                    Text("При лимите видео или остатке менее 512 МиБ видео завершается с сохранением фрагмента. Протокол продолжает записываться, пока есть место. Лимита по минутам нет.")
                    Text("Вычисляемый кэш: до 128 МиБ, не старше 7 дней. Копии экспорта: 24 часа. Очистка при запуске и экспорте. Журналы наблюдений: до 64 МиБ на партию и 256 МиБ суммарно; при заполнении новые измерения перестают сохраняться.",style=MaterialTheme.typography.bodySmall)
                    HorizontalDivider()
                    Text("Партии",style=MaterialTheme.typography.titleLarge)
                    Text("Объём партии приблизительный: видео + изображения + содержимое записей. Общие страницы SQLite учитываются отдельно выше. Экспортированные файлы в «Загрузках» сюда не входят.",style=MaterialTheme.typography.bodySmall)
                    d.games.forEach { game ->
                        Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            Text(Instant.ofEpochMilli(game.createdAtMs).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm")),style=MaterialTheme.typography.titleMedium)
                            Text("≈ ${bytes(game.total)} · подтверждено ${game.plies} полуходов")
                            Text("Видео ${bytes(game.video)} · кадры ${bytes(game.images)} · протоколы и анализ ≈ ${bytes(game.records)}")
                            OutlinedButton(onClick={confirmation=game to DeleteMode.MEDIA},enabled=!busy && game.video+game.images>0) { Text("Удалить видео и изображения") }
                            TextButton(onClick={confirmation=game to DeleteMode.ALL},enabled=!busy) { Text("Удалить всю партию",color=MaterialTheme.colorScheme.error) }
                        } }
                    }
                    if(d.games.isEmpty()) Text("Сохранённых партий нет")
                }
            }
        }
    }
    confirmation?.let { (game,mode) -> AlertDialog(onDismissRequest={confirmation=null},
        title={Text(if(mode==DeleteMode.ALL) "Удалить всю партию?" else "Удалить видео и изображения?")},
        text={Text(if(mode==DeleteMode.ALL) "Будут удалены протоколы, варианты, видео, изображения и журналы этой партии. Восстановить их нельзя. Экспортированные копии вне приложения останутся."
            else "Подтверждённый и все доступные рабочие протоколы останутся для просмотра и экспорта. Видео и JPEG-кадры будут удалены; повторное распознавание по ним станет невозможно. Журнал измерений останется.")},
        confirmButton={TextButton(onClick={
            confirmation=null;busy=true;error=null;message=null
            onDelete(game.id,mode) { result ->
                if(result.isSuccess) { message=if(mode==DeleteMode.ALL) "Партия удалена" else "Медиа удалены · протоколы сохранены";refresh() }
                else { busy=false;error=result.exceptionOrNull()?.message }
            }
        }) { Text("Удалить") }},dismissButton={TextButton(onClick={confirmation=null}) { Text("Отмена") }}) }
}
