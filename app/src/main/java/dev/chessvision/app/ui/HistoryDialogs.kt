package dev.chessvision.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.chessvision.app.session.*

@Composable
fun MoveHistoryDialog(game: SavedGame, onDismiss: () -> Unit, onApply: (HistoryEdit, Boolean) -> Unit) {
    var selected by remember { mutableStateOf<Int?>(null) }
    var san by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<HistoryEdit?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    fun review(replacement: String?) {
        error = null
        discard = false
        preview = try { HistoryEditing.preview(game, requireNotNull(selected), replacement) }
        catch (e: Exception) { error = "Ход не подходит для этой позиции. Проверьте SAN."; null }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Исправить отдельный ход") },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (game.status == SessionStatus.FINISHED) Text("После правки партия откроется на паузе, результат будет сброшен.")
                if (selected == null) {
                    Text("Выберите ход. Его продолжение будет проверено заново.")
                    LazyColumn(Modifier.height(260.dp)) {
                        itemsIndexed(game.moves) { index, move ->
                            TextButton(onClick = { selected = index; san = move.san }) {
                                Text("${HistoryEditing.label(game.startFen, index)} ${move.san}")
                            }
                        }
                    }
                } else {
                    Text("Выбран: ${HistoryEditing.label(game.startFen, selected!!)} ${game.moves[selected!!].san}")
                    OutlinedTextField(value = san, onValueChange = { san = it; preview = null; error = null },
                        label = { Text("Новый ход (SAN)") }, singleLine = true)
                    TextButton(onClick = { review(san) }) { Text("Проверить замену") }
                    TextButton(onClick = { review(null) }) { Text("Отменить этот ход и последующие") }
                    TextButton(onClick = { selected = null; preview = null; error = null }) { Text("Выбрать другой ход") }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                preview?.let { plan ->
                    plan.firstInvalidPly?.let { index ->
                        Text("Продолжение несовместимо начиная с ${HistoryEditing.label(game.startFen, index)} ${game.moves[index].san}.")
                    }
                    Text(if (plan.requiresDiscard) "Будет удалено полуходов: ${plan.removedCount}." else "Все последующие ходы остаются легальными.")
                    Text("После правки: ${GameHistory.replay(game.startFen, plan.sans.joinToString(" ")).moves.ifEmpty { "Начальная позиция" }}")
                    Text("Предварительный ход будет снят. Перед продолжением камера заново сверит доску.")
                    if (plan.requiresDiscard) Row {
                        Checkbox(checked = discard, onCheckedChange = { discard = it })
                        Text("Подтверждаю удаление указанного продолжения")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { preview?.let { onApply(it, discard) } },
                enabled = preview != null && (!preview!!.requiresDiscard || discard)) { Text("Применить") }
        }, dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } })
}

@Composable
fun FinishGameDialog(game: SavedGame, onDismiss: () -> Unit,
    onFinish: (String, CandidateDecision?, HistoryBasis) -> Unit) {
    var decision by remember { mutableStateOf<CandidateDecision?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Завершить партию") }, text = {
        Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
            if (game.provisionalSan != null) {
                Text("Последний предварительный ход: ${game.provisionalSan}. Он действительно сыгран?")
                Row { RadioButton(decision == CandidateDecision.ACCEPT, { decision = CandidateDecision.ACCEPT }); Text("Принять ход") }
                Row { RadioButton(decision == CandidateDecision.REJECT, { decision = CandidateDecision.REJECT }); Text("Отклонить ход") }
            } else Text("Все ходы в сохранённой истории подтверждены.")
            Text("Выберите результат:")
            listOf("1-0" to "Победа белых", "0-1" to "Победа чёрных", "1/2-1/2" to "Ничья", "*" to "Без результата").forEach { (result,label) ->
                TextButton(onClick = { onFinish(result, decision, HistoryBasis.of(game)) },
                    enabled = game.provisionalSan == null || decision != null) { Text(label) }
            }
        }
    }, confirmButton = {}, dismissButton = { TextButton(onClick = onDismiss) { Text("Назад") } })
}

@Composable
fun ExportDialog(game: SavedGame, onDismiss: () -> Unit, onExport: (SavedGame, ExportFormat, Boolean) -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Экспорт партии") }, text = {
        Column {
            Text("Подтверждено полуходов: ${game.moves.size}. Результат: ${game.result}.")
            if (game.provisionalSan != null) Text("Предварительный ${game.provisionalSan} в экспорт не входит.")
            Text(if (game.uncertainties.isEmpty()) "PGN — подтверждённая история. FEN — текущая подтверждённая позиция." else
                "Спорных участков: ${game.uncertainties.size}. Обычный PGN содержит проверенный префикс; при сохранённом доказательстве по видео добавит его как отдельный черновик. FEN — последняя сохранённая позиция.")
            Text("Рабочий PGN содержит лучший легальный вариант каждого сохранённого анализа, включая недоказанные. Первым идёт последний независимый разбор видео, если он есть. Непроверенные ходы отмечены как предположение.")
            for (format in listOf(ExportFormat.PGN,ExportFormat.FEN)) {
                TextButton(onClick = { onExport(game, format, false) }) { Text("Сохранить ${format.name}") }
                TextButton(onClick = { onExport(game, format, true) }) { Text("Поделиться ${format.name}") }
            }
            TextButton(onClick = { onExport(game, ExportFormat.WORKING_PGN, false) }) { Text("Сохранить рабочий PGN") }
            TextButton(onClick = { onExport(game, ExportFormat.WORKING_PGN, true) }) { Text("Поделиться рабочим PGN") }
        }
    }, confirmButton = {}, dismissButton = { TextButton(onClick = onDismiss) { Text("Назад") } })
}
