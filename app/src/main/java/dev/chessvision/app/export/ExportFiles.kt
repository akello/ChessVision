package dev.chessvision.app.export

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import dev.chessvision.app.session.*
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/** Snapshot is frozen before opening another Activity; all file IO stays off the UI thread. */
object ExportFiles {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    fun prepare(context: Context, game: SavedGame, format: ExportFormat, callback: (Result<Pair<ExportPayload, File>>) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val result = runCatching {
                val payload = GameExport.create(game, format)
                val directory = File(app.filesDir, "pending-exports").apply { mkdirs() }
                val file = File(directory, "${UUID.randomUUID()}.txt")
                file.writeText(payload.text, Charsets.UTF_8)
                payload to file
            }
            main.post { callback(result) }
        }
    }
    fun pending(context: Context, name: String?): File? = name?.takeIf { it == File(it).name }
        ?.let { File(context.filesDir, "pending-exports/$it") }?.takeIf { it.isFile }
    fun write(context: Context, source: File, uri: Uri, callback: (Result<Unit>) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val result = runCatching {
                val stream = requireNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "Не удалось открыть файл" }
                stream.use { output -> source.inputStream().use { it.copyTo(output) } }
                Unit
            }
            if (result.isSuccess) source.delete()
            main.post { callback(result) }
        }
    }
}
