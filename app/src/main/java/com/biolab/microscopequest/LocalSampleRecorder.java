package com.biolab.microscopequest;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Opt-in, local-only capture of the exact JPEG frames consumed by inference. */
final class LocalSampleRecorder {
    interface Finished { void done(String fileName, int frames, String error); }
    private static final long FRAME_INTERVAL_MS = 180;
    private static final long DEFAULT_MAX_DURATION_MS = 20000;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final long maxDurationMs;
    private Context context;
    private Uri uri;
    private ZipOutputStream zip;
    private String fileName;
    private String label;
    private String actionId;
    private int step;
    private long startedAt;
    private long startedAtElapsed;
    private volatile long lastFrameAt;
    private volatile boolean active;
    private volatile boolean failed;
    private volatile int generation;
    private int frames;
    private JSONArray frameTimes = new JSONArray();
    private JSONArray frameSteps = new JSONArray();
    private Finished finished;

    LocalSampleRecorder() { this(DEFAULT_MAX_DURATION_MS); }

    LocalSampleRecorder(long maxDurationMs) { this.maxDurationMs = maxDurationMs; }

    synchronized boolean isRecording() { return active; }

    synchronized void start(Context source, int stepIndex, String selectedActionId, String intendedLabel,
                            Finished callback) throws Exception {
        if (active || zip != null) throw new IllegalStateException("正在录制或保存");
        context = source.getApplicationContext();
        step = stepIndex;
        label = intendedLabel;
        actionId = selectedActionId;
        finished = callback;
        startedAt = System.currentTimeMillis();
        startedAtElapsed = SystemClock.elapsedRealtime();
        lastFrameAt = -1;
        failed = false;
        frames = 0;
        frameTimes = new JSONArray();
        frameSteps = new JSONArray();
        generation++;
        fileName = String.format(java.util.Locale.US, "BioLab_%s_%d.zip", actionId, startedAt);
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/BioLabMicroscope");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        ContentResolver resolver = context.getContentResolver();
        uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IllegalStateException("无法创建本地样本文件");
        try {
            OutputStream output = resolver.openOutputStream(uri, "w");
            if (output == null) throw new IllegalStateException("无法写入本地样本文件");
            zip = new ZipOutputStream(new BufferedOutputStream(output, 65536));
            if (maxDurationMs > DEFAULT_MAX_DURATION_MS) zip.setLevel(0);
        } catch (Exception error) {
            resolver.delete(uri, null, null);
            uri = null;
            throw error;
        }
        active = true;
    }

    void offer(byte[] jpeg, long timeMs) { offer(jpeg, timeMs, step); }

    void offer(byte[] jpeg, long timeMs, int currentStep) {
        synchronized (this) {
            if (!active || timeMs - lastFrameAt < FRAME_INTERVAL_MS) return;
            lastFrameAt = timeMs;
            if (System.currentTimeMillis() - startedAt > maxDurationMs) {
                stop(); return;
            }
            long relative = timeMs - startedAtElapsed;
            int recordingId = generation;
            writer.execute(() -> {
                if (failed || recordingId != generation) return;
                try {
                    String entry = String.format(java.util.Locale.US, "frames/%05d.jpg", frames);
                    zip.putNextEntry(new ZipEntry(entry));
                    zip.write(jpeg);
                    zip.closeEntry();
                    frameTimes.put(relative);
                    frameSteps.put(currentStep);
                    frames++;
                } catch (Exception error) { finishWithError(error.toString()); }
            });
        }
    }

    synchronized void stop() {
        if (!active) return;
        active = false;
        int recordingId = generation;
        writer.execute(() -> {
            if (failed || recordingId != generation) return;
            try {
                JSONObject manifest = new JSONObject();
                manifest.put("schema_version", 1);
                manifest.put("camera_view", "quest3_passthrough_left_raw_jpeg");
                manifest.put("intended_action", label);
                manifest.put("selected_action_id", actionId);
                manifest.put("selected_action_name", label);
                manifest.put("step_index", step);
                manifest.put("started_at_epoch_ms", startedAt);
                manifest.put("frame_times_ms", frameTimes);
                manifest.put("frame_step_indices", frameSteps);
                manifest.put("frames", frames);
                manifest.put("label_status", "diagnostic".equals(actionId)
                        ? "unlabeled_runtime_diagnostic"
                        : "intended_step_not_reviewed_ground_truth");
                zip.putNextEntry(new ZipEntry("manifest.json"));
                zip.write(manifest.toString().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.close();
                zip = null;
                ContentValues complete = new ContentValues();
                complete.put(MediaStore.MediaColumns.IS_PENDING, 0);
                context.getContentResolver().update(uri, complete, null, null);
                Finished callback = finished;
                finished = null;
                if (callback != null) callback.done(fileName, frames, null);
            } catch (Exception error) { finishWithError(error.toString()); }
        });
    }

    private void finishWithError(String message) {
        if (failed) return;
        failed = true;
        active = false;
        try { if (zip != null) zip.close(); } catch (Exception ignored) { }
        zip = null;
        try { if (uri != null) context.getContentResolver().delete(uri, null, null); }
        catch (Exception ignored) { }
        Finished callback = finished;
        finished = null;
        if (callback != null) callback.done(fileName, frames, message);
    }

    void shutdown() { stop(); writer.shutdown(); }
}
