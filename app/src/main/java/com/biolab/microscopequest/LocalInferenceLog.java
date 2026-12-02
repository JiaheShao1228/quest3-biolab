package com.biolab.microscopequest;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Local numerical diagnostics; never stores camera frames, audio, or network data. */
final class LocalInferenceLog {
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private Context context;
    private Uri uri;
    private BufferedWriter output;

    void start(Context source, String backend) {
        writer.execute(() -> {
            closeCurrent();
            try {
                context = source.getApplicationContext();
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME,
                        "BioLab_inference_" + System.currentTimeMillis() + ".jsonl");
                values.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/BioLabMicroscope");
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                ContentResolver resolver = context.getContentResolver();
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new IllegalStateException("Cannot create diagnostic file");
                OutputStream stream = resolver.openOutputStream(uri, "w");
                if (stream == null) throw new IllegalStateException("Cannot open diagnostic file");
                output = new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8));
                JSONObject header = new JSONObject();
                header.put("type", "session");
                header.put("schema_version", 1);
                header.put("backend", backend);
                header.put("model_version", context.getPackageManager()
                        .getPackageInfo(context.getPackageName(), 0).versionName);
                header.put("started_epoch_ms", System.currentTimeMillis());
                output.write(header.toString());
                output.newLine();
                output.flush();
            } catch (Exception error) {
                Log.w("BioLabInference", "Local diagnostic start failed", error);
                deleteCurrent();
            }
        });
    }

    void append(int stepBefore, int stepAfter, OfflineModel.Prediction prediction,
                long inferenceMs, long displayLagMs) {
        writer.execute(() -> {
            if (output == null) return;
            try {
                JSONObject row = new JSONObject();
                row.put("type", "prediction");
                row.put("time_epoch_ms", System.currentTimeMillis());
                row.put("step_before", stepBefore);
                row.put("step_after", stepAfter);
                row.put("candidate", prediction.candidate);
                row.put("candidate_index", prediction.candidateIndex);
                row.put("accepted", prediction.action);
                row.put("score", prediction.score);
                row.put("margin", prediction.margin);
                row.put("window_span_ms", prediction.windowSpanMs);
                row.put("inference_ms", inferenceMs);
                row.put("display_lag_ms", displayLagMs);
                output.write(row.toString());
                output.newLine();
                output.flush();
            } catch (Exception error) {
                Log.w("BioLabInference", "Local diagnostic write failed", error);
                closeCurrent();
            }
        });
    }

    void stop() { writer.execute(this::closeCurrent); }

    void shutdown() {
        stop();
        writer.shutdown();
    }

    private void closeCurrent() {
        if (output != null) {
            try { output.close(); } catch (Exception error) {
                Log.w("BioLabInference", "Local diagnostic close failed", error);
            }
            output = null;
        }
        if (uri != null && context != null) {
            try {
                ContentValues ready = new ContentValues();
                ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
                context.getContentResolver().update(uri, ready, null, null);
            } catch (Exception error) {
                Log.w("BioLabInference", "Local diagnostic publish failed", error);
            }
            uri = null;
        }
    }

    private void deleteCurrent() {
        if (output != null) {
            try { output.close(); } catch (Exception ignored) { }
            output = null;
        }
        if (uri != null && context != null) {
            try { context.getContentResolver().delete(uri, null, null); }
            catch (Exception ignored) { }
            uri = null;
        }
    }
}
