package dev.chessvision.probe;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

import org.tensorflow.lite.Interpreter;
import org.tensorflow.lite.Tensor;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** One-shot, offline model compatibility probe; no camera or app state. */
public final class ProbeActivity extends Activity {
    private static final String TAG = "ChessVisionProbe";
    private static final int INPUT_BYTES = 320 * 320 * 4;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView view = new TextView(this);
        view.setText("Running LiteRT probe…");
        setContentView(view);
        new Thread(() -> {
            try {
                String result = runProbe();
                Log.i(TAG, result);
                runOnUiThread(() -> view.setText(result));
            } catch (Throwable error) {
                Log.e(TAG, "Probe failed", error);
                runOnUiThread(() -> view.setText("FAILED: " + error));
            }
        }).start();
    }

    private String runProbe() throws Exception {
        File model = new File(getFilesDir(), "chessq-v2.tflite");
        try (var source = getAssets().open("chessq-v2.tflite");
             var target = new FileOutputStream(model)) {
            byte[] chunk = new byte[8192];
            int count;
            while ((count = source.read(chunk)) != -1) target.write(chunk, 0, count);
        }
        ByteBuffer mapped;
        try (var input = new FileInputStream(model); FileChannel channel = input.getChannel()) {
            mapped = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size());
        }
        Interpreter.Options options = new Interpreter.Options().setNumThreads(1);
        try (Interpreter interpreter = new Interpreter(mapped, options)) {
            interpreter.allocateTensors();
            if (interpreter.getInputTensorCount() != 1 || interpreter.getOutputTensorCount() != 3)
                throw new IllegalStateException("Unexpected tensor count");
            Tensor inputTensor = interpreter.getInputTensor(0);
            if (!Arrays.equals(inputTensor.shape(), new int[]{1, 320, 320, 4}) ||
                    inputTensor.numBytes() != INPUT_BYTES)
                throw new IllegalStateException("Unexpected input: " + Arrays.toString(inputTensor.shape()));
            StringBuilder result = new StringBuilder("LiteRT 2.4.0 CPU OK");
            for (int i = 0; i < 3; i++) {
                Tensor tensor = interpreter.getOutputTensor(i);
                int[] shape = tensor.shape();
                if (shape.length != 3 || shape[0] != 1 || shape[1] != 64 ||
                        (shape[2] != 13 && shape[2] != 2 && shape[2] != 3))
                    throw new IllegalStateException("Unexpected output: " + Arrays.toString(shape));
                result.append("; output").append(i).append('=').append(Arrays.toString(shape));
            }
            // Blank is ChessCamRecorder's warm-up input; board is a deterministic nontrivial RGBA frame.
            if (getIntent().getBooleanExtra("real_input", false)) {
                runOne(interpreter, "real", false, result);
            } else {
                runOne(interpreter, "blank", false, result);
                runOne(interpreter, "board", true, result);
            }
            return result.toString();
        }
    }

    private void runOne(Interpreter interpreter, String fixture, boolean board, StringBuilder result) throws Exception {
        ByteBuffer pixels = ByteBuffer.allocateDirect(INPUT_BYTES).order(ByteOrder.nativeOrder());
        if (fixture.equals("real")) {
            byte[] bytes = java.nio.file.Files.readAllBytes(new File(getFilesDir(), "input.rgba").toPath());
            if (bytes.length != INPUT_BYTES) throw new IllegalArgumentException("Expected 409600 RGBA bytes");
            pixels.put(bytes).rewind();
            result.append("; input_sha256=");
            for (byte part : MessageDigest.getInstance("SHA-256").digest(bytes))
                result.append(String.format("%02x", part & 0xff));
        }
        if (board) {
            for (int y = 0; y < 320; y++) for (int x = 0; x < 320; x++) {
                int shade = ((x / 40 + y / 40) & 1) == 0 ? 220 : 80;
                pixels.put((byte) shade).put((byte) shade).put((byte) shade).put((byte) 255);
            }
            pixels.rewind();
        }
        Map<Integer, Object> outputs = new HashMap<>();
        for (int i = 0; i < 3; i++) {
            outputs.put(i, ByteBuffer.allocateDirect(interpreter.getOutputTensor(i).numBytes()).order(ByteOrder.nativeOrder()));
        }
        long started = System.nanoTime();
        interpreter.runForMultipleInputsOutputs(new Object[]{pixels}, outputs);
        result.append("; ").append(fixture).append("_ms=").append((System.nanoTime() - started) / 1_000_000.0);
        for (int i = 0; i < 3; i++) {
            ByteBuffer buffer = (ByteBuffer) outputs.get(i);
            buffer.rewind();
            byte[] bytes = new byte[buffer.capacity()];
            buffer.get(bytes);
            String name = fixture + "-" + interpreter.getOutputTensor(i).shape()[2] + ".bin";
            try (FileOutputStream stream = new FileOutputStream(new File(getFilesDir(), name))) { stream.write(bytes); }
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            result.append("; ").append(name).append("_sha256=");
            for (byte part : digest) result.append(String.format("%02x", part & 0xff));
        }
    }
}
