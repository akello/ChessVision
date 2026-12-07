package dev.chessvision.app.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.content.Intent
import android.content.Context
import android.os.SystemClock
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import androidx.test.platform.app.InstrumentationRegistry
import dev.chessvision.app.camera.BoardSetupCheck
import dev.chessvision.app.camera.FrameArchive
import dev.chessvision.app.camera.SetupHarnessActivity
import dev.chessvision.app.session.VideoStatus
import org.json.JSONArray
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.exp

/** Opt-in, read-only paired candidate probe. Model is supplied in files/diagnostic, never shipped in APK. */
class ChessCamCandidateDeviceTest {
    @Test fun compareModelsOnSavedLiveCrops() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("compareLiveCrops") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.filesDir, "diagnostic")
        val fits = JSONArray(File(directory, "live-fits.json").readText())
        val modelFile = File(directory, "chesscam-mobilenetv4-320-v3-fp16.tflite")
        val archive = File(context.filesDir,
            "frame-archives/c1ab44ce-8cc7-4dc5-95bf-89453965df27/chessvision-c0001fd8-f849-4c27-9895-f734bd474fb5")
        val output = File(directory, "live-crop-models.tsv")
        output.writeText("sequence\tinput\tmodel\tms\tf5Empty\tf5White\tf5Black\tf5Type\tcolors\n")
        val model = FileInputStream(modelFile).channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
        Interpreter(model, Interpreter.Options().setNumThreads(1)).use { mobile ->
            val indices = (0 until mobile.outputTensorCount).associateBy { mobile.getOutputTensor(it).shape().last() }
            check(indices.keys == setOf(13, 3, 2))
            NanoFullProbe(context).use { nano ->
                for (i in 0 until fits.length()) {
                    val item = fits.getJSONObject(i)
                    val source = checkNotNull(BitmapFactory.decodeFile(File(archive,item.getString("name")).absolutePath))
                    val upright = if(item.getInt("rotation")==0) source else Bitmap.createBitmap(source,0,0,
                        source.width,source.height,Matrix().apply { postRotate(item.getInt("rotation").toFloat()) },true)
                    try {
                        check(upright.width==item.getInt("width") && upright.height==item.getInt("height"))
                        val corners=item.getJSONArray("corners")
                        val fit=BoardFit((0 until 4).map { j -> val xy=corners.getJSONArray(j)
                            Point(xy.getDouble(0),xy.getDouble(1)) },item.getInt("inliers"),item.getDouble("sigma"))
                        check(BoardGeometry.goodFit(fit))
                        val primary=checkNotNull(PieceCrop.create(upright,fit))
                        val compact=checkNotNull(PieceCrop.create(upright,fit,.05))
                        val turned=Bitmap.createBitmap(compact,0,0,compact.width,compact.height,
                            Matrix().apply { postRotate(90f) },true)
                        try {
                            for ((name,image) in listOf("board-crop" to primary,"compact-crop-90" to turned)) {
                                File(directory,"live-${item.getInt("sequence")}-${name}.png").outputStream().use {
                                    check(image.compress(Bitmap.CompressFormat.PNG,100,it))
                                }
                                for ((modelName,result) in listOf("Nano-V6" to nano.run(image),
                                    "MobileNetV4-v3" to runCandidate(mobile,indices,image))) {
                                    val p=result.second;val start=((8-5)*8+5)*13
                                    val f5=p.sliceArray(start until start+13)
                                    val total=f5.sum();val label=(0 until 13).maxBy { f5[it] }
                                    val colors=String((0 until 64).map { square ->
                                        when((0 until 13).maxBy { p[square*13+it] }) { 0 -> '.'; in 1..6 -> 'W'; else -> 'B' }
                                    }.toCharArray())
                                    output.appendText("${item.getInt("sequence")}\t$name\t$modelName\t${result.first}\t"+
                                        "${f5[0]/total}\t${f5.sliceArray(1..6).sum()/total}\t"+
                                        "${f5.sliceArray(7..12).sum()/total}\t${".PNBRQKpnbrqk"[label]}\t$colors\n")
                                }
                            }
                        } finally { primary.recycle();compact.recycle();turned.recycle() }
                    } finally { if(upright!==source)upright.recycle();source.recycle() }
                }
            }
        }
        check(fits.length()>0)
    }

    @Test fun compareBothModelsOnFreshCameraPhotos() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("compareFreshModels") == "true")
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val modelFile = File(context.filesDir, "diagnostic/chesscam-mobilenetv4-320-v3-fp16.tflite")
        check(modelFile.isFile)
        val activity = instrument.startActivitySync(Intent(context, SetupHarnessActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SetupHarnessActivity
        fun await(timeoutMs: Long = 25_000, ready: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (!ready() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
            check(ready()) { "Fresh camera capture timed out" }
        }
        val outputDir = File(context.filesDir, "diagnostic/fresh-models-${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            await { activity.checkState.stage == BoardSetupCheck.Stage.AWAIT_OCCLUSION }
            instrument.runOnMainSync { activity.camera.checkPreparedOcclusion() }
            await { activity.checkState.stage == BoardSetupCheck.Stage.COVER }
            activity.covered = true
            await { activity.checkState.stage == BoardSetupCheck.Stage.UNCOVER }
            activity.covered = false
            await { activity.checkState.stage == BoardSetupCheck.Stage.READY }
            instrument.runOnMainSync { activity.activate() }
            await { activity.clips.any { it.status == VideoStatus.RECORDING } }
            Thread.sleep(8_000)
            instrument.runOnMainSync { activity.camera.stopRecording() }
            await { activity.clips.any { it.status == VideoStatus.READY } }
            val clip = activity.clips.last { it.status == VideoStatus.READY }
            val rows = FrameArchive.scan(context, "setup-harness", clip.fileName).rows
            check(rows.isNotEmpty()) { "No fresh camera photos were archived" }
            val chosen = rows.filterIndexed { index, _ -> index % maxOf(1, rows.size / 5) == 0 }.take(5)
            val output = File(outputDir, "paired.tsv").apply {
                writeText("sequence\telapsedMs\tphotoWidth\tphotoHeight\trotation\tmodel\tinput\tinferenceMs\tmeanConfidence\tcolors\ttypes\n")
            }
            val model = FileInputStream(modelFile).channel.use {
                it.map(FileChannel.MapMode.READ_ONLY, 0, it.size())
            }
            Interpreter(model, Interpreter.Options().setNumThreads(1)).use { candidate ->
                val indices = (0 until candidate.outputTensorCount)
                    .associateBy { candidate.getOutputTensor(it).shape().last() }
                check(indices.keys == setOf(13, 3, 2))
                NanoChessQEngine(context).use { nano ->
                  NanoFullProbe(context).use { fullNano ->
                    for (row in chosen) {
                        val photo = File(outputDir, row.file.name)
                        row.file.copyTo(photo)
                        val image = checkNotNull(BitmapFactory.decodeFile(photo.absolutePath))
                        val prefix = "${row.sequence}\t${row.elapsedMs}\t${image.width}\t${image.height}\t${row.rotation}\t"
                        try {
                            val observed = nano.classify(image, row.rotation, null)
                            val fit = observed.effectiveFit
                            if (!BoardGeometry.goodFit(fit) || observed.classes.any { !it.isFinite() }) {
                                output.appendText(prefix + "Nano-V6\tNO_GEOMETRY source=${observed.geometrySource} sigma=${observed.localizerSigma}\n")
                            } else {
                                output.appendText(prefix + line(row.elapsedMs, "Nano-V6", "board-crop",
                                    observed.inferenceMs, observed.classes).substringAfter('\t'))
                            }
                            val upright = if (row.rotation == 0) image else Bitmap.createBitmap(image,
                                0, 0, image.width, image.height,
                                Matrix().apply { postRotate(row.rotation.toFloat()) }, true)
                            try {
                                val nanoFull = fullNano.run(upright)
                                output.appendText(prefix + line(row.elapsedMs, "Nano-V6", "full",
                                    nanoFull.first, nanoFull.second).substringAfter('\t'))
                                val full = runCandidate(candidate, indices, upright)
                                output.appendText(prefix + line(row.elapsedMs, "MobileNetV4-v3", "full",
                                    full.first, full.second).substringAfter('\t'))
                                if (BoardGeometry.goodFit(fit)) {
                                    val crop = PieceCrop.create(upright, requireNotNull(fit))
                                    if (crop != null) try {
                                        val result = runCandidate(candidate, indices, crop)
                                        output.appendText(prefix + line(row.elapsedMs, "MobileNetV4-v3", "board-crop",
                                            result.first, result.second).substringAfter('\t'))
                                    } finally { crop.recycle() }
                                }
                            } finally { if (upright !== image) upright.recycle() }
                        } finally { image.recycle() }
                    }
                  }
                }
            }
            if (chosen.size >= 2) {
                val first = checkNotNull(BitmapFactory.decodeFile(File(outputDir, chosen[0].file.name).absolutePath))
                val second = checkNotNull(BitmapFactory.decodeFile(File(outputDir, chosen[1].file.name).absolutePath))
                try {
                    NanoChessQEngine(context).use { detector ->
                        val fit = checkNotNull(detector.classify(first, chosen[0].rotation, null).effectiveFit)
                        val upright = if (chosen[0].rotation == 0) first else Bitmap.createBitmap(first,
                            0, 0, first.width, first.height,
                            Matrix().apply { postRotate(chosen[0].rotation.toFloat()) }, true)
                        try {
                            NanoChessQEngine(context).use { historical ->
                                check(historical.seedArchivedAnchor(upright, fit))
                                val next = historical.locate(second, chosen[1].rotation)
                                check(BoardGeometry.goodFit(next.effectiveFit))
                                File(outputDir, "archive-anchor.txt").writeText(
                                    "seed=model-anchor next=${next.geometrySource} " +
                                        "size=${next.frameWidth}x${next.frameHeight}\n")
                            }
                        } finally { if (upright !== first) upright.recycle() }
                    }
                } finally { first.recycle(); second.recycle() }
            }
        } finally {
            instrument.runOnMainSync { activity.finish() }
            activity.clips.map { it.fileName }.distinct().forEach { name ->
                File(context.filesDir, "recordings/$name").delete()
                File(context.filesDir, "frame-archives/setup-harness/${name.removeSuffix(".mp4")}").deleteRecursively()
            }
        }
    }

    /** Diagnostic only: bypass board localization to compare both models on identical full-frame pixels. */
    private class NanoFullProbe(context: Context) : AutoCloseable {
        private val environment = OrtEnvironment.getEnvironment()
        private val session = OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            options.setInterOpNumThreads(1)
            environment.createSession(context.assets.open("chessq-nano-v6.onnx").use { it.readBytes() }, options)
        }
        fun run(image: Bitmap): Pair<Double, FloatArray> {
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            val prepared = NanoInput.prepare(pixels, image.width, image.height)
            val started = System.nanoTime()
            val logits = OnnxTensor.createTensor(environment, FloatBuffer.wrap(prepared),
                longArrayOf(1, 3, 384, 384)).use { tensor ->
                session.run(mapOf("image" to tensor)).use { result ->
                    FloatArray(832).also { (result.get("logits").get() as OnnxTensor).floatBuffer.get(it) }
                }
            }
            val ms = (System.nanoTime() - started) / 1e6
            val probabilities = FloatArray(832)
            for (square in 0 until 64) {
                val base = square * 13
                val largest = (0 until 13).maxOf { logits[base + it] }
                var total = 0.0
                for (label in 0 until 13) {
                    probabilities[base + label] = exp((logits[base + label] - largest).toDouble()).toFloat()
                    total += probabilities[base + label]
                }
                for (label in 0 until 13) probabilities[base + label] = (probabilities[base + label] / total).toFloat()
            }
            return ms to probabilities
        }
        override fun close() { session.close() }
    }

    @Test fun compareNanoAndMobileNetOnRecordedFrames() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("compareNanoMobileNet") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val modelFile = File(context.filesDir, "diagnostic/chesscam-mobilenetv4-320-v3-fp16.tflite")
        check(modelFile.isFile)
        val args = InstrumentationRegistry.getArguments()
        val game = args.getString("candidateGameId") ?: "fd573fa9-7296-429d-915f-f99d57f5a482"
        val clip = args.getString("candidateClip") ?: "chessvision-0e0496d7-432b-4dff-8071-3d71cfc4695a.mp4"
        val scan = FrameArchive.scan(context, game, clip)
        val anchor = checkNotNull(FrameArchive.anchor(context, game, clip))
        check(scan.rows.isNotEmpty())
        val targets = if (args.getString("candidateDense") == "true") {
            val start = args.getString("candidateStartMs")?.toLongOrNull() ?: 0L
            val end = args.getString("candidateEndMs")?.toLongOrNull() ?: scan.rows.last().elapsedMs
            val step = args.getString("candidateStepMs")?.toLongOrNull() ?: 5_000L
            require(start >= 0 && end >= start && step in 1L..60_000L)
            (start..end step step).toList()
        }
        else listOf(2_000L, 20_000L, 40_000L, 60_000L, 80_000L,
            100_000L, 120_000L, 140_000L, 160_000L, 180_000L, 200_000L)
        val chosen = targets.map { target -> scan.rows.minBy { abs(it.elapsedMs - target) } }
            .distinctBy { it.sequence }
        val output = File(context.filesDir, "diagnostic/nano-mobilenet-paired-$game.tsv").apply {
            parentFile!!.mkdirs()
            writeText("elapsedMs\tmodel\tinput\tinferenceMs\tmeanConfidence\tcolors\ttypes\n")
        }
        val model = FileInputStream(modelFile).channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
        Interpreter(model, Interpreter.Options().setNumThreads(1)).use { candidate ->
            val input = candidate.getInputTensor(0)
            check(input.dataType() == DataType.UINT8 && input.shape().contentEquals(intArrayOf(1, 320, 320, 4)))
            val indices = (0 until candidate.outputTensorCount).associateBy { candidate.getOutputTensor(it).shape().last() }
            check(indices.keys == setOf(13, 3, 2))
            NanoChessQEngine(context).use { nano ->
                val anchorImage = checkNotNull(BitmapFactory.decodeFile(anchor.image.absolutePath))
                try { check(nano.seedArchivedAnchor(anchorImage, anchor.fit)) }
                finally { anchorImage.recycle() }
                for (row in chosen) {
                    val image = checkNotNull(BitmapFactory.decodeFile(row.file.absolutePath))
                    val upright = if (row.rotation == 0) image else Bitmap.createBitmap(image, 0, 0,
                        image.width, image.height, Matrix().apply { postRotate(row.rotation.toFloat()) }, true)
                    try {
                        val observed = nano.classify(image, row.rotation, null)
                        val fit = observed.effectiveFit
                        if (!BoardGeometry.goodFit(fit) || observed.classes.any { !it.isFinite() }) {
                            output.appendText("${row.elapsedMs}\tNO_GEOMETRY\n")
                            continue
                        }
                        output.appendText(line(row.elapsedMs, "Nano-V6", "board-crop", observed.inferenceMs,
                            observed.classes))
                        val crop = checkNotNull(PieceCrop.create(upright, requireNotNull(fit)))
                        try {
                            for ((name, bitmap) in listOf("full" to upright, "crop" to crop)) {
                                val fast = runCandidate(candidate, indices, bitmap)
                                output.appendText(line(row.elapsedMs, "MobileNetV4-v3", name, fast.first, fast.second))
                            }
                        } finally { crop.recycle() }
                    } finally { if (upright !== image) upright.recycle(); image.recycle() }
                }
            }
        }
        check(chosen.isNotEmpty())
    }

    @Test fun candidateFullArchive() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("chessCamFullArchive") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val modelFile = File(context.filesDir, "diagnostic/chesscam-mobilenetv4-320-v3-fp16.tflite")
        check(modelFile.isFile)
        val game = "a010cab3-3680-4a6c-935f-f4885afb65c2"
        val clip = "chessvision-0e264f05-319b-4df2-ab10-ab73bb9b4768.mp4"
        val rows = FrameArchive.scan(context, game, clip).rows
        val selected = buildList {
            var previous = Long.MIN_VALUE / 2
            for (row in rows) if (row.elapsedMs - previous >= 1_000) {
                add(row)
                previous = row.elapsedMs
            }
        }
        val output = File(context.filesDir, "diagnostic/chesscam-full-archive.tsv")
        output.writeText("elapsedMs\tmodel\tinput\tinferenceMs\tmeanConfidence\tcolors\ttypes\n")
        val model = FileInputStream(modelFile).channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
        Interpreter(model, Interpreter.Options().setNumThreads(1)).use { candidate ->
            val input = candidate.getInputTensor(0)
            check(input.dataType() == DataType.UINT8 && input.shape().contentEquals(intArrayOf(1, 320, 320, 4)))
            val indices = (0 until candidate.outputTensorCount).associateBy { candidate.getOutputTensor(it).shape().last() }
            check(indices.keys == setOf(13, 3, 2))
            for (row in selected) {
                val image = checkNotNull(BitmapFactory.decodeFile(row.file.absolutePath))
                val upright = if (row.rotation == 0) image else Bitmap.createBitmap(image, 0, 0,
                    image.width, image.height, Matrix().apply { postRotate(row.rotation.toFloat()) }, true)
                try {
                    val result = runCandidate(candidate, indices, upright)
                    output.appendText(line(row.elapsedMs, "MobileNetV4-v3", "full", result.first, result.second))
                } finally { if (upright !== image) upright.recycle(); image.recycle() }
            }
        }
        check(selected.isNotEmpty())
    }

    @Test fun compareSavedFrames() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("chessCamCandidate") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val modelFile = File(context.filesDir, "diagnostic/chesscam-mobilenetv4-320-v3-fp16.tflite")
        check(modelFile.isFile)
        val game = "a010cab3-3680-4a6c-935f-f4885afb65c2"
        val clip = "chessvision-0e264f05-319b-4df2-ab10-ab73bb9b4768.mp4"
        val scan = FrameArchive.scan(context, game, clip)
        val anchor = checkNotNull(FrameArchive.anchor(context, game, clip))
        val targets = listOf(1_000L, 60_000L, 179_289L, 179_990L, 183_024L,
            184_862L, 300_000L, 409_000L, 410_000L, 418_000L, 438_000L, 500_000L)
        val chosen = targets.map { target -> scan.rows.minBy { abs(it.elapsedMs - target) } }.distinctBy { it.sequence }
        val output = File(context.filesDir, "diagnostic/chesscam-candidate.tsv").apply {
            parentFile!!.mkdirs()
            writeText("elapsedMs\tmodel\tinput\tinferenceMs\tmeanConfidence\tcolors\ttypes\n")
        }
        val model = FileInputStream(modelFile).channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
        Interpreter(model, Interpreter.Options().setNumThreads(1)).use { candidate ->
            val inputTensor = candidate.getInputTensor(0)
            check(inputTensor.dataType() == DataType.UINT8 &&
                inputTensor.shape().contentEquals(intArrayOf(1, 320, 320, 4)))
            val indices = (0 until candidate.outputTensorCount).associateBy { candidate.getOutputTensor(it).shape().last() }
            check(indices.keys == setOf(13, 3, 2))
            NanoChessQEngine(context).use { geometry ->
                val anchorImage = checkNotNull(BitmapFactory.decodeFile(anchor.image.absolutePath))
                try { check(geometry.seedArchivedAnchor(anchorImage, anchor.fit)) }
                finally { anchorImage.recycle() }
                LiteReviewEngine(context).use { lite ->
                    for (row in chosen) {
                        val image = checkNotNull(BitmapFactory.decodeFile(row.file.absolutePath))
                        val upright = if (row.rotation == 0) image else Bitmap.createBitmap(image, 0, 0,
                            image.width, image.height, Matrix().apply { postRotate(row.rotation.toFloat()) }, true)
                        try {
                            val observed = geometry.locate(image, row.rotation)
                            val fit = observed.effectiveFit
                            if (!BoardGeometry.goodFit(fit)) {
                                output.appendText("${row.elapsedMs}\tNO_GEOMETRY\n")
                                continue
                            }
                            val crop = checkNotNull(PieceCrop.create(upright, requireNotNull(fit)))
                            try {
                                for ((name, bitmap) in listOf("full" to upright, "crop" to crop)) {
                                    val fast = runCandidate(candidate, indices, bitmap)
                                    output.appendText(line(row.elapsedMs, "MobileNetV4-v3", name, fast.first, fast.second))
                                    val started = System.nanoTime()
                                    val heavy = lite.classify(bitmap)
                                    val liteMs = (System.nanoTime() - started) / 1e6
                                    output.appendText(line(row.elapsedMs, "Lite-V6", name, liteMs, heavy))
                                }
                            } finally { crop.recycle() }
                        } finally { if (upright !== image) upright.recycle(); image.recycle() }
                    }
                }
            }
        }
    }

    private fun runCandidate(model: Interpreter, indices: Map<Int, Int>, image: Bitmap): Pair<Double, FloatArray> {
        val scaled = Bitmap.createScaledBitmap(image, 320, 320, true)
        try {
            val pixels = IntArray(320 * 320)
            scaled.getPixels(pixels, 0, 320, 0, 0, 320, 320)
            val input = ByteBuffer.allocateDirect(320 * 320 * 4).order(ByteOrder.nativeOrder())
            for (pixel in pixels) {
                input.put((pixel shr 16).toByte())
                input.put((pixel shr 8).toByte())
                input.put(pixel.toByte())
                input.put((pixel ushr 24).toByte())
            }
            input.rewind()
            val outputs = indices.mapValues { (_, index) ->
                ByteBuffer.allocateDirect(model.getOutputTensor(index).numBytes()).order(ByteOrder.nativeOrder())
            }
            val byIndex = indices.map { (width, index) -> index to outputs.getValue(width) }.toMap()
            val started = System.nanoTime()
            model.runForMultipleInputsOutputs(arrayOf(input), byIndex)
            val ms = (System.nanoTime() - started) / 1e6
            val classes = FloatArray(64 * 13)
            outputs.getValue(13).rewind()
            outputs.getValue(13).asFloatBuffer().get(classes)
            return ms to classes
        } finally { if (scaled !== image) scaled.recycle() }
    }

    private fun line(time: Long, model: String, input: String, ms: Double, probabilities: FloatArray): String {
        val labels = ".PNBRQKpnbrqk"
        val types = StringBuilder(64)
        val colors = StringBuilder(64)
        var total = 0.0
        for (square in 0 until 64) {
            val best = (0 until 13).maxBy { probabilities[square * 13 + it] }
            types.append(labels[best])
            colors.append(if (best == 0) '.' else if (best <= 6) 'W' else 'B')
            total += probabilities[square * 13 + best]
        }
        return "$time\t$model\t$input\t$ms\t${total / 64}\t$colors\t$types\n"
    }
}
