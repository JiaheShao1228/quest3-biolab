package com.biolab.microscopequest;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Size;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Quest camera capture and experimental ONNX inference entirely on the headset. */
public final class MainActivity extends Activity {
    private static final String HEADSET_CAMERA = "horizonos.permission.HEADSET_CAMERA";
    private static final int PERMISSIONS_REQUEST = 7;
    private static final int BURGUNDY = 0xff8e2635;
    private static final int GOLD = 0xffe8c681;
    private static final String PREFS_NAME = "microscope_session_v11";
    private static final String[] STEP_ACTIONS = {
            "摘下目镜动作完成", "载玻片移动左右操作", "载物台前后移动操作",
            "载物台升降操作", "切换物镜"};
    private static final String[] STEP_TITLES = {
            "摘下一只目镜", "载玻片夹持机构左右移动", "载物台前后移动",
            "载物台升降", "切换物镜"};
    private static final String[] CAPTURE_IDS = {
            "eye_remove", "slide_lateral", "stage_fore_aft", "stage_vertical", "objective_switch"};

    private TextView statusText;
    private TextView setupStatusText;
    private TextView stepCounter;
    private TextView stepTitle;
    private final TextView[] progressRows = new TextView[STEP_ACTIONS.length];
    private final int[] stepResults = new int[STEP_ACTIONS.length];
    private volatile int currentStep = 0;
    private final ActionConfirmation confirmation = new ActionConfirmation();
    private boolean sessionActive = false;
    private boolean activityVisible = false;
    private boolean modelLoading = false;
    private volatile boolean collectionMode = false;
    private boolean captureOnly;
    private int recordStepIndex = 0;
    private Button toggleButton;
    private Button previewToggle;
    private Button diagnosticButton;
    private Button recordButton;
    private Button captureActionButton;
    private Button resumeDemoButton;
    private ImageView preview;
    private ScrollView scrollRoot;
    private LinearLayout setupPanel;
    private LinearLayout livePanel;
    private LinearLayout progressPanel;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private final Handler ui = new Handler();
    private final ExecutorService inference = Executors.newSingleThreadExecutor();
    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private final LocalSampleRecorder sampleRecorder = new LocalSampleRecorder();
    private final LocalSampleRecorder diagnosticRecorder = new LocalSampleRecorder(120000);
    private final LocalInferenceLog inferenceLog = new LocalInferenceLog();
    private volatile OfflineModel offlineModel;
    private CameraDevice camera;
    private CameraCaptureSession capture;
    private ImageReader reader;
    private volatile boolean running = false;
    private long lastSentMs = 0;
    private long lastPreviewMs = 0;
    private long lastInferenceMs = 0;
    private volatile String streamId;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        captureOnly = "capture".equals(getString(R.string.app_mode));
        restoreSession();
        makeUi();
        if (sessionActive) setMonitoringUi(true);
    }

    private void restoreSession() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        sessionActive = prefs.getBoolean("active", false);
        currentStep = Math.max(0, Math.min(STEP_ACTIONS.length, prefs.getInt("step", 0)));
        recordStepIndex = Math.max(0, Math.min(STEP_ACTIONS.length - 1,
                prefs.getInt("record_step", 0)));
        collectionMode = captureOnly;
        Arrays.fill(stepResults, 0);
        for (int i = 0; i < currentStep; i++) stepResults[i] = 1;
    }

    private void saveSession() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean("active", sessionActive)
                .putInt("step", currentStep)
                .putInt("record_step", recordStepIndex)
                .commit();
    }

    @Override protected void onStart() {
        super.onStart();
        activityVisible = true;
    }

    @Override protected void onResume() {
        super.onResume();
        activityVisible = true;
        if (sessionActive && (captureOnly || currentStep < STEP_ACTIONS.length))
            ui.post(this::begin);
    }

    @Override protected void onPause() {
        activityVisible = false;
        confirmation.reset();
        saveSession();
        stopCamera(false);
        super.onPause();
    }

    private int dp(int n) { return (int) (getResources().getDisplayMetrics().density * n + 0.5f); }

    private GradientDrawable surface(int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(16));
        shape.setStroke(dp(1), 0xff4a3b3e);
        return shape;
    }

    private LinearLayout stack() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        return panel;
    }

    private TextView text(String value, int size, int color) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        return label;
    }

    private Button button(String value, int fill) {
        Button result = new Button(this);
        result.setText(value);
        result.setAllCaps(false);
        result.setTextColor(0xffffffff);
        result.setBackground(surface(fill));
        result.setMinHeight(dp(52));
        return result;
    }

    private void gap(LinearLayout root, int height) {
        root.addView(new View(this), new LinearLayout.LayoutParams(1, dp(height)));
    }

    private void makeUi() {
        scrollRoot = new ScrollView(this);
        scrollRoot.setFillViewport(true);
        scrollRoot.setBackgroundColor(0xff15191f);
        LinearLayout root = stack();
        root.setPadding(dp(20), dp(16), dp(20), dp(18));
        scrollRoot.addView(root);

        setupPanel = stack();
        livePanel = stack();
        root.addView(setupPanel, new LinearLayout.LayoutParams(-1, -2));
        root.addView(livePanel, new LinearLayout.LayoutParams(-1, -2));

        setupPanel.addView(text("生物实验室", 26, GOLD));
        gap(setupPanel, 5);
        boolean experimentalUi = "experiment".equals(getString(R.string.app_mode));
        String versionLabel = "v1.2";
        if (experimentalUi) {
            String installedVersion = "";
            try {
                installedVersion = getPackageManager()
                        .getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception ignored) { }
            String shortVersion = installedVersion == null ? "" : installedVersion.split("-", 2)[0];
            versionLabel = "V3模型实验" + (shortVersion.isEmpty() ? "" : " v" + shortVersion);
        }
        setupPanel.addView(text(captureOnly ? "显微镜动作数据采集 · " + versionLabel : "显微镜五步操作流程 · " + versionLabel,
                18, 0xfff4f0e9));
        gap(setupPanel, 20);
        toggleButton = button(captureOnly ? "开启眼镜摄像头并开始采集"
                : "开启眼镜摄像头并开始流程", BURGUNDY);
        toggleButton.setOnClickListener(v -> begin());
        setupPanel.addView(toggleButton, new LinearLayout.LayoutParams(-1, dp(56)));
        setupStatusText = text("", 15, 0xffb7bec9);
        setupStatusText.setPadding(0, dp(12), 0, 0);
        setupPanel.addView(setupStatusText);

        livePanel.addView(text("生物实验室", 24, GOLD));
        gap(livePanel, 2);
        livePanel.addView(text(captureOnly ? "动作数据采集 · " + versionLabel : "五步操作实验 · " + versionLabel,
                17, 0xfff4f0e9));
        gap(livePanel, 10);

        LinearLayout stepCard = stack();
        stepCard.setPadding(dp(18), dp(10), dp(18), dp(12));
        stepCard.setBackground(surface(0xff30252b));
        stepCounter = text("", 14, GOLD);
        stepCard.addView(stepCounter);
        gap(stepCard, 2);
        stepTitle = text("", 22, 0xffffffff);
        stepTitle.setGravity(Gravity.CENTER_VERTICAL);
        stepCard.addView(stepTitle);
        livePanel.addView(stepCard, new LinearLayout.LayoutParams(-1, -2));
        gap(livePanel, 9);

        preview = new ImageView(this);
        preview.setAdjustViewBounds(true);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setBackground(surface(0xff232a33));
        livePanel.addView(preview, new LinearLayout.LayoutParams(-1, dp(experimentalUi ? 320 : 220)));
        gap(livePanel, 9);

        statusText = text(captureOnly ? "摄像头运行中" : "识别中", 16, 0xffb7bec9);
        statusText.setPadding(dp(14), dp(9), dp(14), dp(9));
        statusText.setBackground(surface(0xff232a33));
        livePanel.addView(statusText, new LinearLayout.LayoutParams(-1, -2));
        gap(livePanel, 10);
        captureActionButton = button("选择采集动作", 0xff323b46);
        captureActionButton.setOnClickListener(v -> chooseCaptureAction());
        livePanel.addView(captureActionButton, new LinearLayout.LayoutParams(-1, dp(48)));
        gap(livePanel, 8);
        recordButton = button("录制所选动作", BURGUNDY);
        recordButton.setOnClickListener(v -> toggleRecording());
        livePanel.addView(recordButton, new LinearLayout.LayoutParams(-1, dp(48)));
        gap(livePanel, 8);
        resumeDemoButton = button("返回五步演示", 0xff323b46);
        resumeDemoButton.setOnClickListener(v -> resumeDemo());
        livePanel.addView(resumeDemoButton, new LinearLayout.LayoutParams(-1, dp(48)));
        progressPanel = stack();
        progressPanel.setPadding(dp(16), dp(10), dp(16), dp(10));
        progressPanel.setBackground(surface(0xff232a33));
        for (int i = 0; i < progressRows.length; i++) {
            progressRows[i] = text("", 14, 0xffb7bec9);
            progressRows[i].setMinHeight(dp(30));
            progressPanel.addView(progressRows[i]);
        }
        livePanel.addView(progressPanel, new LinearLayout.LayoutParams(-1, -2));
        gap(livePanel, 9);
        previewToggle = button("画面", 0xff323b46);
        previewToggle.setOnClickListener(v -> {
            boolean show = preview.getVisibility() != View.VISIBLE;
            preview.setVisibility(show ? View.VISIBLE : View.GONE);
            previewToggle.setText(show ? "收起画面" : "画面");
            if (!show) preview.setImageDrawable(null);
        });
        if (experimentalUi) {
            LinearLayout controls = new LinearLayout(this);
            controls.setOrientation(LinearLayout.HORIZONTAL);
            controls.addView(previewToggle, new LinearLayout.LayoutParams(0, dp(48), 1));
            diagnosticButton = button("记录诊断", 0xff323b46);
            diagnosticButton.setOnClickListener(v -> toggleDiagnosticRecording());
            controls.addView(diagnosticButton, new LinearLayout.LayoutParams(0, dp(48), 1));
            livePanel.addView(controls, new LinearLayout.LayoutParams(-1, dp(48)));
        } else {
            livePanel.addView(previewToggle, new LinearLayout.LayoutParams(-1, dp(48)));
        }
        gap(livePanel, 8);
        Button stopButton = button("结束", BURGUNDY);
        stopButton.setOnClickListener(v -> {
            sessionActive = false;
            saveSession();
            stopCamera(true);
            status("已停止");
        });
        livePanel.addView(stopButton, new LinearLayout.LayoutParams(-1, dp(50)));

        setMonitoringUi(false);
        setContentView(scrollRoot);
    }

    private void setMonitoringUi(boolean active) {
        setupPanel.setVisibility(active ? View.GONE : View.VISIBLE);
        livePanel.setVisibility(active ? View.VISIBLE : View.GONE);
        preview.setVisibility(View.GONE);
        preview.setImageDrawable(null);
        previewToggle.setText("画面");
        if (diagnosticButton != null && !diagnosticRecorder.isRecording())
            diagnosticButton.setText("记录诊断");
        recordButton.setText("录制所选动作");
        captureActionButton.setText("选择采集动作");
        if (active) renderSteps();
        scrollRoot.post(() -> scrollRoot.scrollTo(0, 0));
    }

    private void resetSteps() {
        currentStep = 0;
        confirmation.reset();
        collectionMode = captureOnly;
        recordStepIndex = 0;
        Arrays.fill(stepResults, 0);
    }

    private void renderSteps() {
        boolean finished = currentStep >= STEP_ACTIONS.length;
        if (captureOnly) {
            stepCounter.setText("采集样本");
            stepTitle.setText(STEP_TITLES[recordStepIndex]);
            captureActionButton.setVisibility(View.VISIBLE);
            captureActionButton.setText("采集动作：" + STEP_TITLES[recordStepIndex]);
            recordButton.setVisibility(View.VISIBLE);
            resumeDemoButton.setVisibility(View.GONE);
            progressPanel.setVisibility(View.GONE);
            return;
        }
        stepCounter.setText(collectionMode ? "采集样本" : finished ? "5 / 5" : (currentStep + 1) + " / 5");
        stepTitle.setText(collectionMode ? STEP_TITLES[recordStepIndex]
                : finished ? "已完成" : STEP_TITLES[currentStep]);
        captureActionButton.setVisibility(View.GONE);
        recordButton.setVisibility(View.GONE);
        resumeDemoButton.setVisibility(View.GONE);
        progressPanel.setVisibility(collectionMode ? View.GONE : View.VISIBLE);
        captureActionButton.setText(collectionMode ? "采集动作：" + STEP_TITLES[recordStepIndex] : "选择采集动作");
        for (int i = 0; i < progressRows.length; i++) {
            String mark = stepResults[i] == 0 ? (i == currentStep ? "●  " : "○  ") : "✓  ";
            progressRows[i].setText(mark + STEP_TITLES[i]);
            progressRows[i].setTextColor(stepResults[i] != 0 ? GOLD
                    : i == currentStep ? 0xffffffff : 0xff8d96a3);
        }
    }

    private void observeAction(OfflineModel.Prediction prediction) {
        if (captureOnly) return;
        if (currentStep >= STEP_ACTIONS.length) return;
        if (collectionMode || sampleRecorder.isRecording()) return;
        boolean matches = STEP_ACTIONS[currentStep].equals(prediction.action);
        boolean conflicts = !prediction.action.isEmpty() && !matches;
        // The previous Quest model is used for the vertical step in the
        // experiment. Strong, separated evidence may complete it promptly.
        if ("experiment".equals(getString(R.string.app_mode)) && currentStep == 3
                && matches && prediction.score >= .65f && prediction.margin >= .15f) {
            completeStep();
            return;
        }
        if (confirmation.observe(currentStep, matches, conflicts,
                prediction.score, prediction.margin, SystemClock.elapsedRealtime())) completeStep();
    }

    private void completeStep() {
        if (!running || currentStep >= STEP_ACTIONS.length) return;
        if (sampleRecorder.isRecording()) return;
        stepResults[currentStep] = 1;
        currentStep++;
        confirmation.reset();
        if ("experiment".equals(getString(R.string.app_mode)) && offlineModel != null)
            offlineModel.reset();
        collectionMode = false;
        saveSession();
        renderSteps();
    }

    private void status(String value) {
        runOnUiThread(() -> {
            if (statusText != null) statusText.setText(value);
            if (setupStatusText != null) setupStatusText.setText(value);
        });
    }

    private void chooseCaptureAction() {
        if (!captureOnly) return;
        if (!running) return;
        if (sampleRecorder.isRecording()) { status("请先结束录制"); return; }
        new AlertDialog.Builder(this)
                .setTitle("选择采集动作")
                .setItems(STEP_TITLES, (dialog, selected) -> {
                    collectionMode = true;
                    recordStepIndex = selected;
                    confirmation.reset();
                    saveSession();
                    streamId = UUID.randomUUID().toString();
                    if (offlineModel != null) offlineModel.reset();
                    recordButton.setText("录制所选动作");
                    renderSteps();
                    status("采集：" + STEP_TITLES[selected]);
                })
                .show();
    }

    private void resumeDemo() {
        if (sampleRecorder.isRecording()) { status("请先结束录制"); return; }
        collectionMode = false;
        confirmation.reset();
        streamId = UUID.randomUUID().toString();
        if (offlineModel != null) offlineModel.reset();
        recordButton.setText("录制本步");
        renderSteps();
        status("识别中");
    }

    private void toggleRecording() {
        if (!captureOnly) return;
        if (sampleRecorder.isRecording()) {
            sampleRecorder.stop();
            streamId = UUID.randomUUID().toString();
            if (offlineModel != null) offlineModel.reset();
            recordButton.setText("录制所选动作");
            status("保存中");
            return;
        }
        if (!running || (!collectionMode && currentStep >= STEP_ACTIONS.length)) return;
        if (!collectionMode) {
            recordStepIndex = currentStep;
            collectionMode = true;
        }
        try {
            sampleRecorder.start(this, recordStepIndex, CAPTURE_IDS[recordStepIndex],
                    STEP_ACTIONS[recordStepIndex],
                    (name, frames, error) -> ui.post(() -> {
                        recordButton.setText("录制所选动作");
                        status(error == null ? "已保存 " + frames + " 帧" : "保存失败：" + error);
                    }));
            streamId = UUID.randomUUID().toString();
            if (offlineModel != null) offlineModel.reset();
            recordButton.setText("结束录制");
            renderSteps();
            status("录制中");
        } catch (Exception error) { status("录制失败：" + error.getMessage()); }
    }

    private void toggleDiagnosticRecording() {
        if (!"experiment".equals(getString(R.string.app_mode)) || !running) return;
        if (diagnosticRecorder.isRecording()) {
            diagnosticRecorder.stop();
            diagnosticButton.setText("记录诊断");
            return;
        }
        try {
            diagnosticRecorder.start(this, currentStep, "diagnostic", "多步识别诊断",
                    (name, frames, error) -> ui.post(() -> {
                        if (diagnosticButton != null) diagnosticButton.setText("记录诊断");
                        if (error != null) status("诊断保存失败：" + error);
                        else status("诊断已保存：" + frames + " 帧");
                    }));
            diagnosticButton.setText("结束诊断");
        } catch (Exception error) { status("诊断启动失败：" + error.getMessage()); }
    }

    private void begin() {
        if (!activityVisible || running || modelLoading) return;
        if (!sessionActive) {
            resetSteps();
            sessionActive = true;
            saveSession();
        }
        if (!captureOnly && currentStep >= STEP_ACTIONS.length) {
            setMonitoringUi(true);
            return;
        }
        if (!captureOnly && offlineModel == null) {
            modelLoading = true;
            toggleButton.setEnabled(false);
            status("正在载入眼镜本机模型");
            inference.execute(() -> {
                try {
                    OfflineModel loaded = new OfflineModel(getApplicationContext());
                    ui.post(() -> {
                        modelLoading = false;
                        if (isDestroyed()) {
                            try { loaded.close(); } catch (Exception ignored) { }
                            return;
                        }
                        offlineModel = loaded;
                        toggleButton.setEnabled(true);
                        if (activityVisible) begin();
                    });
                } catch (Exception e) {
                    Log.e("BioLabInference", "Local model initialization failed", e);
                    ui.post(() -> {
                        modelLoading = false;
                        if (!isDestroyed()) {
                            toggleButton.setEnabled(true);
                            status("本机模型加载失败：" + e.getMessage());
                        }
                    });
                }
            });
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(HEADSET_CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA, HEADSET_CAMERA}, PERMISSIONS_REQUEST);
            return;
        }
        openCamera();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(requestCode, permissions, grants);
        if (requestCode != PERMISSIONS_REQUEST) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(HEADSET_CAMERA) == PackageManager.PERMISSION_GRANTED) begin();
        else status("需要允许眼镜摄像头权限");
    }

    private void openCamera() {
        if (!activityVisible || running) return;
        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        CameraCharacteristics.Key<Integer> sourceKey =
                new CameraCharacteristics.Key<>("com.meta.extra_metadata.camera_source", Integer.class);
        CameraCharacteristics.Key<Integer> positionKey =
                new CameraCharacteristics.Key<>("com.meta.extra_metadata.position", Integer.class);
        try {
            String chosen = null;
            CameraCharacteristics chosenInfo = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                Integer source;
                Integer position;
                try { source = info.get(sourceKey); position = info.get(positionKey); }
                catch (IllegalArgumentException e) { continue; }
                if (source != null && source == 0 && position != null && position == 0) {
                    chosen = id; chosenInfo = info; break;
                }
            }
            if (chosen == null) { status("未找到 Quest 前置透视摄像头，请检查系统版本和透视模式"); return; }
            StreamConfigurationMap map = chosenInfo.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
            if (sizes == null || sizes.length == 0) { status("摄像头不支持图像帧输出"); return; }
            Size selected = null;
            for (Size size : sizes) {
                if (size.getWidth() < 640 || size.getHeight() < 480
                        || size.getWidth() > 1280 || size.getHeight() > 1280) continue;
                if (selected == null || size.getWidth() * size.getHeight() < selected.getWidth() * selected.getHeight())
                    selected = size;
            }
            if (selected == null) selected = sizes[0];
            reader = ImageReader.newInstance(selected.getWidth(), selected.getHeight(), ImageFormat.YUV_420_888, 2);
            cameraThread = new HandlerThread("quest-camera"); cameraThread.start();
            cameraHandler = new Handler(cameraThread.getLooper());
            reader.setOnImageAvailableListener(this::frameAvailable, cameraHandler);
            running = true;
            streamId = UUID.randomUUID().toString();
            final String openingStream = streamId;
            lastSentMs = 0;
            lastPreviewMs = 0;
            lastInferenceMs = 0;
            confirmation.reset();
            if (offlineModel != null) offlineModel.reset();
            if (!captureOnly && offlineModel != null)
                inferenceLog.start(getApplicationContext(), offlineModel.backendName());
            setMonitoringUi(true);
            if ("experiment".equals(getString(R.string.app_mode))) {
                preview.setVisibility(View.VISIBLE);
                previewToggle.setText("隐藏画面");
            }
            status("正在打开眼镜摄像头");
            manager.openCamera(chosen, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    if (!running || !openingStream.equals(streamId) || reader == null) {
                        device.close(); return;
                    }
                    camera = device;
                    try {
                        Surface surface = reader.getSurface();
                        device.createCaptureSession(Arrays.asList(surface), new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession session) {
                                if (!running || !openingStream.equals(streamId)) {
                                    session.close(); return;
                                }
                                capture = session;
                                try {
                                    CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                    request.addTarget(surface);
                                    session.setRepeatingRequest(request.build(), null, cameraHandler);
                                    status(captureOnly ? "摄像头运行中" : "识别中");
                                } catch (CameraAccessException e) {
                                    status("摄像头采集失败：" + e.getReason()); stopCamera(true);
                                }
                            }
                            @Override public void onConfigureFailed(CameraCaptureSession session) {
                                if (openingStream.equals(streamId)) {
                                    status("摄像头会话配置失败"); stopCamera(true);
                                }
                            }
                        }, cameraHandler);
                    } catch (CameraAccessException e) {
                        status("摄像头会话失败：" + e.getReason()); stopCamera(true);
                    }
                }
                @Override public void onDisconnected(CameraDevice device) {
                    device.close();
                    if (openingStream.equals(streamId)) {
                        status("摄像头连接中断"); stopCamera(true);
                    }
                }
                @Override public void onError(CameraDevice device, int error) {
                    device.close();
                    if (openingStream.equals(streamId)) {
                        status("摄像头错误：" + error); stopCamera(true);
                    }
                }
            }, cameraHandler);
        } catch (CameraAccessException | SecurityException e) {
            status("无法打开眼镜摄像头：" + e.getMessage()); stopCamera(true);
        }
    }

    private void frameAvailable(ImageReader source) {
        Image image;
        try { image = source.acquireLatestImage(); }
        catch (IllegalStateException closed) { return; }
        if (image == null) return;
        try {
            long now = SystemClock.elapsedRealtime();
            if (!running || now - lastSentMs < 180) return;
            lastSentMs = now;
            byte[] jpeg = toJpeg(image);
            if (now - lastPreviewMs >= 250) {
                lastPreviewMs = now;
                ui.post(() -> {
                    if (running && preview.getVisibility() == View.VISIBLE)
                        preview.setImageBitmap(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length));
                });
            }
            if (sampleRecorder.isRecording()) {
                sampleRecorder.offer(jpeg, now);
                return;
            }
            if (diagnosticRecorder.isRecording())
                diagnosticRecorder.offer(jpeg, now, currentStep);
            if (collectionMode) return;
            OfflineModel model = offlineModel;
            if (model == null) return;
            boolean ready = model.offer(jpeg, now, currentStep);
            if (ready && now - lastInferenceMs >= 350 && inFlight.compareAndSet(false, true)) {
                lastInferenceMs = now;
                String frameStream = streamId;
                inference.execute(() -> {
                    try {
                        long startedAt = SystemClock.elapsedRealtime();
                        OfflineModel.Prediction prediction = model.predict(currentStep);
                        long elapsedMs = SystemClock.elapsedRealtime() - startedAt;
                        Log.i("BioLabInference", "step=" + currentStep + " candidate="
                                + prediction.candidate + " action=" + prediction.action
                                + " score=" + prediction.score
                                + " margin=" + prediction.margin + " inference_ms=" + elapsedMs);
                        ui.post(() -> { if (running && frameStream.equals(streamId)) {
                            int stepBefore = currentStep;
                            observeAction(prediction);
                            long lagMs = prediction.windowEndMs > 0
                                    ? SystemClock.elapsedRealtime() - prediction.windowEndMs : -1;
                            inferenceLog.append(stepBefore, currentStep, prediction,
                                    elapsedMs, lagMs);
                            statusText.setText("识别中"); } });
                    } catch (Exception e) {
                        Log.e("BioLabInference", "Local prediction failed", e);
                        ui.post(() -> { if (running && frameStream.equals(streamId))
                            statusText.setText("本机推理失败：" + e.getMessage()); });
                    } finally { inFlight.set(false); }
                });
            }
        } catch (Exception e) {
            Log.e("BioLabInference", "Camera frame processing failed", e);
            status("画面处理失败：" + e.getMessage());
        } finally { image.close(); }
    }

    private byte[] toJpeg(Image image) {
        int w = image.getWidth(), h = image.getHeight();
        byte[] nv21 = new byte[w * h * 3 / 2];
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer y = planes[0].getBuffer(), u = planes[1].getBuffer(), v = planes[2].getBuffer();
        for (int row=0; row<h; row++) for (int col=0; col<w; col++)
            nv21[row*w+col] = y.get(row*planes[0].getRowStride()+col*planes[0].getPixelStride());
        for (int row=0; row<h/2; row++) for (int col=0; col<w/2; col++) {
            int index = w*h + row*w + 2*col;
            nv21[index] = v.get(row*planes[2].getRowStride()+col*planes[2].getPixelStride());
            nv21[index+1] = u.get(row*planes[1].getRowStride()+col*planes[1].getPixelStride());
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new YuvImage(nv21, ImageFormat.NV21, w, h, null)
                .compressToJpeg(new Rect(0, 0, w, h), 72, out);
        return out.toByteArray();
    }

    private void stopCamera(boolean showSetup) {
        running = false;
        streamId = UUID.randomUUID().toString();
        sampleRecorder.stop();
        diagnosticRecorder.stop();
        inferenceLog.stop();
        if (offlineModel != null) offlineModel.reset();
        if (showSetup) runOnUiThread(() -> {
            if (setupPanel != null) setMonitoringUi(false);
        });
        if (capture != null) { capture.close(); capture = null; }
        if (camera != null) { camera.close(); camera = null; }
        if (reader != null) { reader.close(); reader = null; }
        if (cameraThread != null) { cameraThread.quitSafely(); cameraThread = null; cameraHandler = null; }
    }

    @Override protected void onStop() {
        saveSession();
        super.onStop();
    }
    @Override protected void onDestroy() {
        stopCamera(false); sampleRecorder.shutdown(); diagnosticRecorder.shutdown();
        inferenceLog.shutdown(); inference.shutdownNow();
        if (offlineModel != null) try { offlineModel.close(); } catch (Exception ignored) { }
        super.onDestroy();
    }
}
