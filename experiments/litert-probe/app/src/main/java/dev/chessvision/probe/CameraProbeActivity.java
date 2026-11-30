package dev.chessvision.probe;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.FileOutputOptions;
import androidx.camera.video.Quality;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import org.tensorflow.lite.Interpreter;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Timed CameraX + LiteRT + local MP4 compatibility probe; no audio or uploads. */
public final class CameraProbeActivity extends ComponentActivity {
    private static final String TAG = "ChessVisionCameraProbe";
    private static final int DEFAULT_DURATION_SECONDS = 30;
    private static final int MAX_DURATION_SECONDS = 1800;
    private static final long ANALYSIS_INTERVAL_MS = 250;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private Interpreter interpreter;
    private Recording recording;
    private TextView status;
    private volatile long lastAnalyzedAt;
    private volatile int frames;
    private volatile int inferences;
    private volatile int errors;
    private volatile long totalInferenceNs;
    private volatile long maxInferenceNs;
    private volatile int lastRotation;
    private volatile int lastWidth;
    private volatile int lastHeight;
    private boolean noInference;
    private int durationSeconds;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root = new FrameLayout(this);
        PreviewView previewView = new PreviewView(this);
        status = new TextView(this);
        status.setText("CameraX probe: preparing");
        root.addView(previewView);
        root.addView(status);
        setContentView(root);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
            return;
        }
        noInference = getIntent().getBooleanExtra("no_inference", false);
        durationSeconds = Math.max(1, Math.min(MAX_DURATION_SECONDS,
                getIntent().getIntExtra("duration_seconds", DEFAULT_DURATION_SECONDS)));
        if (!noInference) {
            try {
                interpreter = makeInterpreter();
            } catch (Exception e) {
                fail("model load", e);
                return;
            }
        }
        var future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                ProcessCameraProvider provider = future.get();
                Preview preview = new Preview.Builder().build();
                preview.setSurfaceProvider(previewView.getSurfaceProvider());
                ImageAnalysis analysis = new ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .build();
                analysis.setAnalyzer(executor, this::analyze);
                Recorder recorder = new Recorder.Builder()
                        .setQualitySelector(QualitySelector.from(Quality.HD)).build();
                VideoCapture<Recorder> capture = VideoCapture.withOutput(recorder);
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis, capture);
                Log.i(TAG, "BOUND preview+analysis+video mode=" + (noInference ? "camera-only" : "with-litert"));
                status.setText("CameraX probe: recording " + durationSeconds + " s");
                File video = new File(getFilesDir(), "camera-probe.mp4");
                if (video.exists() && !video.delete()) throw new IllegalStateException("Could not clear old MP4");
                recording = recorder.prepareRecording(this, new FileOutputOptions.Builder(video).build())
                        .start(ContextCompat.getMainExecutor(this), event -> {
                            if (event instanceof VideoRecordEvent.Start) Log.i(TAG, "VIDEO_STARTED");
                            if (event instanceof VideoRecordEvent.Finalize) {
                                VideoRecordEvent.Finalize done = (VideoRecordEvent.Finalize) event;
                                String summary = "VIDEO_FINALIZED error=" + done.getError()
                                        + " bytes=" + video.length() + " frames=" + frames
                                        + " inferences=" + inferences + " analysis_errors=" + errors
                                        + " avg_inference_ms=" + (inferences == 0 ? 0 : totalInferenceNs / inferences / 1e6)
                                        + " max_inference_ms=" + maxInferenceNs / 1e6
                                        + " frame=" + lastWidth + "x" + lastHeight
                                        + " rotation=" + lastRotation;
                                Log.i(TAG, summary);
                                status.setText(summary);
                                analysis.clearAnalyzer();
                                provider.unbindAll();
                            }
                        });
                main.postDelayed(() -> {
                    Recording active = recording;
                    recording = null;
                    if (active != null) active.stop();
                }, durationSeconds * 1000L);
            } catch (Exception e) { fail("bind or record", e); }
        }, ContextCompat.getMainExecutor(this));
    }

    private Interpreter makeInterpreter() throws Exception {
        File model = new File(getFilesDir(), "chessq-v2.tflite");
        try (var source = getAssets().open("chessq-v2.tflite"); var target = new FileOutputStream(model)) {
            byte[] chunk = new byte[8192];
            int count;
            while ((count = source.read(chunk)) != -1) target.write(chunk, 0, count);
        }
        try (var source = new FileInputStream(model); FileChannel channel = source.getChannel()) {
            return new Interpreter(channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size()),
                    new Interpreter.Options().setNumThreads(1));
        }
    }

    private void analyze(ImageProxy image) {
        frames++;
        try {
            long now = SystemClock.elapsedRealtime();
            if (now - lastAnalyzedAt < ANALYSIS_INTERVAL_MS) return;
            lastAnalyzedAt = now;
            lastWidth = image.getWidth();
            lastHeight = image.getHeight();
            lastRotation = image.getImageInfo().getRotationDegrees();
            if (noInference) {
                if (frames <= 2 || frames % 100 == 0)
                    Log.i(TAG, "FRAME count=" + frames + " size=" + lastWidth + "x" + lastHeight);
                return;
            }
            Bitmap bitmap = image.toBitmap();
            Bitmap upright = bitmap;
            if (lastRotation != 0) {
                Matrix matrix = new Matrix();
                matrix.postRotate(lastRotation);
                upright = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
            }
            Bitmap scaled = Bitmap.createScaledBitmap(upright, 320, 320, true);
            int[] colors = new int[320 * 320];
            scaled.getPixels(colors, 0, 320, 0, 0, 320, 320);
            ByteBuffer pixels = ByteBuffer.allocateDirect(320 * 320 * 4).order(ByteOrder.nativeOrder());
            for (int color : colors) pixels.put((byte)(color >> 16)).put((byte)(color >> 8))
                    .put((byte)color).put((byte)(color >>> 24));
            pixels.rewind();
            Map<Integer, Object> outputs = new HashMap<>();
            for (int i = 0; i < interpreter.getOutputTensorCount(); i++)
                outputs.put(i, ByteBuffer.allocateDirect(interpreter.getOutputTensor(i).numBytes()).order(ByteOrder.nativeOrder()));
            long started = System.nanoTime();
            interpreter.runForMultipleInputsOutputs(new Object[]{pixels}, outputs);
            long elapsed = System.nanoTime() - started;
            totalInferenceNs += elapsed;
            maxInferenceNs = Math.max(maxInferenceNs, elapsed);
            inferences++;
            if (inferences <= 2 || inferences % 20 == 0)
                Log.i(TAG, "INFERENCE count=" + inferences + " ms=" + elapsed / 1e6 + " frame="
                        + lastWidth + "x" + lastHeight + " rotation=" + lastRotation);
            if (scaled != upright) scaled.recycle();
            if (upright != bitmap) upright.recycle();
            bitmap.recycle();
        } catch (Throwable e) {
            errors++;
            Log.e(TAG, "ANALYSIS_ERROR", e);
        } finally {
            image.close();
        }
    }

    private void fail(String step, Exception e) {
        Log.e(TAG, "FAILED " + step, e);
        status.setText("FAILED " + step + ": " + e);
    }

    @Override protected void onDestroy() {
        if (recording != null) {
            recording.stop();
            recording = null;
        }
        executor.shutdown();
        if (interpreter != null) interpreter.close();
        super.onDestroy();
    }
}
