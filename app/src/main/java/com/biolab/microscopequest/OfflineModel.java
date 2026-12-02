package com.biolab.microscopequest;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Experimental local V9 appearance pathway; no PC, Wi-Fi, or internet. */
final class OfflineModel implements AutoCloseable {
    static final String[] ACTIONS = {"切换物镜", "载物台前后移动操作", "载物台升降操作",
            "摘下目镜动作完成", "载玻片移动左右操作", ""};
    private static final int STEPS = 8;
    private static final long WINDOW_MS = 1600;
    private static final long MIN_SPAN_MS = 1150;
    private static final float THRESHOLD = .55f;
    private static final float MARGIN = .10f;
    private final OrtEnvironment environment;
    private final OrtSession session;
    private final OrtSession legacyTransitionSession;
    private final OrtSession objectiveUpperSession;
    private final OrtSession.SessionOptions sessionOptions;
    private final String backendName;
    private final boolean experimental;
    private final ArrayDeque<Frame> ring = new ArrayDeque<>();
    private float[] previousProbabilities;
    private long generation;

    static final class Prediction {
        final String action;
        final String candidate;
        final int candidateIndex;
        final float score;
        final float margin;
        final long windowEndMs;
        final long windowSpanMs;

        Prediction(String action, String candidate, int candidateIndex,
                   float score, float margin, long windowEndMs, long windowSpanMs) {
            this.action = action; this.candidate = candidate;
            this.candidateIndex = candidateIndex;
            this.score = score; this.margin = margin;
            this.windowEndMs = windowEndMs; this.windowSpanMs = windowSpanMs;
        }

        static Prediction empty() { return new Prediction("", "", -1, 0f, 0f, 0L, 0L); }
    }

    private static final class Frame {
        final long time;
        final float[] regional;
        final float[] global;
        Frame(long time, float[] regional, float[] global) {
            this.time = time; this.regional = regional; this.global = global;
        }
    }

    OfflineModel(Context context) throws Exception {
        experimental = "experiment".equals(context.getString(R.string.app_mode));
        environment = OrtEnvironment.getEnvironment();
        byte[] bytes = readAsset(context,
                experimental ? "action_v3_candidate.onnx" : "action_offline.onnx");
        OrtSession.SessionOptions selected = new OrtSession.SessionOptions();
        OrtSession loaded;
        String backend;
        try {
            // XNNPACK handles MobileNet convolutions; ORT CPU handles the
            // remaining graph. Its thread pool is separate from ORT's.
            selected.setIntraOpNumThreads(1);
            selected.addConfigEntry("session.intra_op.allow_spinning", "0");
            Map<String, String> provider = new HashMap<>();
            provider.put("intra_op_num_threads", "3");
            selected.addXnnpack(provider);
            loaded = environment.createSession(bytes, selected);
            backend = "XNNPACK";
        } catch (OrtException unsupported) {
            selected.close();
            selected = new OrtSession.SessionOptions();
            selected.setIntraOpNumThreads(3);
            loaded = environment.createSession(bytes, selected);
            backend = "CPU";
        }
        sessionOptions = selected;
        session = loaded;
        legacyTransitionSession = experimental
                ? environment.createSession(readAsset(context, "action_offline.onnx"), selected)
                : null;
        objectiveUpperSession = experimental
                ? environment.createSession(readAsset(context, "action_v3_objective_upper.onnx"), selected)
                : null;
        backendName = backend;
    }

    private static byte[] readAsset(Context context, String name) throws Exception {
        try (InputStream stream = context.getAssets().open(name);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] block = new byte[32768]; int count;
            while ((count = stream.read(block)) != -1) output.write(block, 0, count);
            return output.toByteArray();
        }
    }

    String backendName() { return backendName; }

    synchronized boolean offer(byte[] jpeg, long timeMs, int currentStep) {
        Bitmap raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (raw == null) return false;
        boolean needGlobal = !experimental || currentStep == 0 || currentStep == 3;
        try {
            ring.addLast(new Frame(timeMs, letterbox(raw, 320),
                    needGlobal ? letterbox(raw, 224) : null));
        } finally { raw.recycle(); }
        while (!ring.isEmpty() && ring.peekFirst().time < timeMs - WINDOW_MS - 350) ring.removeFirst();
        return ring.size() >= STEPS && timeMs - ring.peekFirst().time >= MIN_SPAN_MS;
    }

    private static float[] letterbox(Bitmap source, int size) {
        Bitmap target = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(target);
        canvas.drawColor(Color.rgb(124, 116, 104));
        int width = source.getWidth(), height = source.getHeight();
        float scale = Math.min((float) size / width, (float) size / height);
        int rw = Math.max(1, Math.round(width * scale));
        int rh = Math.max(1, Math.round(height * scale));
        int x = (size - rw) / 2, y = (size - rh) / 2;
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        canvas.drawBitmap(source, new Rect(0, 0, width, height),
                new RectF(x, y, x + rw, y + rh), paint);
        int[] pixels = new int[size * size];
        target.getPixels(pixels, 0, size, 0, 0, size, size);
        target.recycle();
        int area = size * size;
        float[] chw = new float[area * 3];
        for (int i = 0; i < area; i++) {
            int pixel = pixels[i];
            chw[i] = Color.red(pixel) / 255f;
            chw[area + i] = Color.green(pixel) / 255f;
            chw[2 * area + i] = Color.blue(pixel) / 255f;
        }
        return chw;
    }

    synchronized void reset() {
        generation++;
        ring.clear();
        previousProbabilities = null;
    }

    /** Returns one confirmed action or an empty string. Uses past frames only. */
    Prediction predict(int currentStep) throws OrtException {
        boolean useLegacy = experimental && (currentStep == 0 || currentStep == 3);
        boolean useUpperObjective = experimental && currentStep == 4;
        List<Frame> available;
        long capturedGeneration;
        synchronized (this) {
            available = new ArrayList<>(ring);
            capturedGeneration = generation;
        }
        if (available.size() < STEPS) return Prediction.empty();
        long newest = available.get(available.size() - 1).time;
        available.removeIf(frame -> frame.time < newest - WINDOW_MS);
        if (available.size() < STEPS || newest - available.get(0).time < MIN_SPAN_MS)
            return Prediction.empty();
        long spanMs = newest - available.get(0).time;
        float[] regional = new float[STEPS * 3 * 320 * 320];
        float[] global = experimental && !useLegacy
                ? null : new float[STEPS * 3 * 224 * 224];
        for (int i = 0; i < STEPS; i++) {
            Frame frame = available.get(i * (available.size() - 1) / (STEPS - 1));
            System.arraycopy(frame.regional, 0, regional, i * frame.regional.length, frame.regional.length);
            if (global != null)
                System.arraycopy(frame.global, 0, global, i * frame.global.length, frame.global.length);
        }
        try (OnnxTensor a = OnnxTensor.createTensor(environment, FloatBuffer.wrap(regional),
                new long[]{1, STEPS, 3, 320, 320});
             OnnxTensor b = global == null ? null : OnnxTensor.createTensor(environment, FloatBuffer.wrap(global),
                     new long[]{1, STEPS, 3, 224, 224})) {
            Map<String, OnnxTensor> inputs = new HashMap<>();
            inputs.put("regional", a);
            if (global != null) inputs.put("global_view", b);
            OrtSession activeSession = useLegacy ? legacyTransitionSession
                    : useUpperObjective ? objectiveUpperSession : session;
            try (OrtSession.Result result = activeSession.run(inputs)) {
                if (useUpperObjective) {
                    float rawScore = ((float[][]) result.get(0).getValue())[0][0];
                    synchronized (this) {
                        if (generation != capturedGeneration) return Prediction.empty();
                        boolean objective = Float.isFinite(rawScore) && rawScore > 0f;
                        float confidence = (float) (1.0 / (1.0 + Math.exp(-2.0 * rawScore)));
                        return new Prediction(objective ? ACTIONS[0] : "",
                                objective ? ACTIONS[0] : "", objective ? 0 : -1,
                                confidence, Math.abs(rawScore), newest, spanMs);
                    }
                }
                float[] logits = ((float[][]) result.get(0).getValue())[0];
                float max = Float.NEGATIVE_INFINITY;
                for (float value : logits) max = Math.max(max, value);
                float[] probabilities = new float[logits.length];
                float sum = 0f;
                for (int i = 0; i < logits.length; i++) {
                    probabilities[i] = (float) Math.exp(logits[i] - max);
                    sum += probabilities[i];
                }
                for (int i = 0; i < probabilities.length; i++) probabilities[i] /= sum;
                synchronized (this) {
                    if (generation != capturedGeneration) return Prediction.empty();
                    float[] smoothed = new float[probabilities.length];
                    for (int i = 0; i < probabilities.length; i++)
                        smoothed[i] = previousProbabilities == null ? probabilities[i]
                                : (probabilities[i] + previousProbabilities[i]) / 2;
                    previousProbabilities = probabilities;
                    int best = -1; float first = -1, second = -1;
                    for (int i = 0; i < smoothed.length; i++) {
                        float value = smoothed[i];
                        if (value > first) { second = first; first = value; best = i; }
                        else if (value > second) second = value;
                    }
                    float separation = first - second;
                    String candidate = best >= 0 ? ACTIONS[best] : "";
                    float threshold = THRESHOLD;
                    String accepted = best >= 0 && first >= threshold
                            && separation >= MARGIN ? candidate : "";
                    return new Prediction(accepted, candidate, best, first, separation,
                            newest, spanMs);
                }
            }
        }
    }

    @Override public void close() throws Exception {
        if (objectiveUpperSession != null) objectiveUpperSession.close();
        if (legacyTransitionSession != null) legacyTransitionSession.close();
        session.close();
        sessionOptions.close();
    }
}
