package dev.chessvision.app.ui

import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

data class CameraUiState(
    val status: String = "Подготовка камеры…",
    val ready: Boolean = false,
    val recording: Boolean = false,
    val inferences: Int = 0,
    val inferenceMs: Double = 0.0,
    val savedFile: String? = null,
)

@Composable
fun ChessVisionScreen(
    previewView: PreviewView,
    state: CameraUiState,
    onRecord: () -> Unit,
    onStop: () -> Unit,
) {
    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("ChessVision", style = MaterialTheme.typography.headlineMedium)
                AndroidView(
                    factory = { previewView },
                    modifier = Modifier.fillMaxWidth().height(430.dp),
                )
                Text(state.status)
                if (state.inferences > 0) {
                    Text("Кадров проанализировано: ${state.inferences} · последний инференс: %.0f мс"
                        .format(state.inferenceMs))
                }
                Text("Позиция: пока не определена", style = MaterialTheme.typography.bodyMedium)
                Button(
                    onClick = if (state.recording) onStop else onRecord,
                    enabled = state.ready,
                ) {
                    Text(if (state.recording) "Остановить видео" else "Начать запись видео")
                }
                state.savedFile?.let { Text("Видео сохранено: $it") }
            }
        }
    }
}
