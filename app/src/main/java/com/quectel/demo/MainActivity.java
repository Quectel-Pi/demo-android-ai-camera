package com.quectel.demo;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 相机实时预览 + 端侧 RKNN 检测；右下角入口可从相册选图单独分析。
 */
public class MainActivity extends AppCompatActivity {

    private static final String TAG = "AiCamera";
    private static final int REQ_CAMERA_PERMISSION = 1;
    private static final int REQ_PICK_IMAGE = 2;
    private static final float NMS_THRESHOLD = 0.45f;

    private TextureView previewView;
    private DetectionOverlay overlayView;
    private CartoonDecorView decorView;
    private TextView statusView;
    private TextView countsView;
    private android.view.View permissionCard;
    private android.view.View modePanel;
    private ImageView styleView;
    /** 卡通模式的双缓冲位图，避免 UI 线程绘制时被推理线程同时写 */
    private Bitmap[] cartoonFrames;
    private int cartoonFrameIndex;
    /** 卡通模式的人脸检测（RetinaFace RKNN），给气泡避让、美颜和大眼瘦脸提供位置 */
    private FaceDetectorRknn rknnFace;
    private boolean rknnFaceFailed;
    private int cartoonFrameCount;
    private long faceSeenAtMs;
    /** 最近一次检出的人脸：left/top/right/bottom + 两眼中心 x/y + 眼距（0..1000）+ 变形开关 */
    private final int[] cartoonFace = {-1, -1, -1, -1, -1, -1, -1, -1};

    private CameraManager cameraManager;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    /** 拍照输出流；三路输出不被支持时会退化甚至关闭 */
    private ImageReader jpegReader;
    private Surface previewSurface;
    private CaptureRequest.Builder previewRequestBuilder;
    private boolean jpegOutputAvailable;
    /** 0: 预览 + 分析 + 拍照；1: 拍照与预览同尺寸；2: 仅预览 + 分析 */
    private int sessionAttempt;
    private Size jpegSize;
    private Rect activeArray;
    /** 曝光补偿的硬件粒度与取值范围 */
    private Rational exposureStep;
    private Range<Integer> exposureRange;
    private int exposureSteps;
    private MeteringRectangle focusRegion;
    private boolean focusing;
    private boolean capturing;
    /** 预览点击对焦的按下位置，用于区分点击与滑动 */
    private float touchDownX;
    private float touchDownY;
    private long touchDownTime;
    /** 推理忙期间暂存的最新一帧；推理线程自己来取，避免线程往返 */
    private final Object pendingLock = new Object();
    private Image pendingImage;
    private boolean inferenceIdle = true;
    private HandlerThread backgroundThread;
    private Handler backgroundHandler;

    private String cameraId;
    /** 设置页指定的相机 id；空串表示自动（第一台） */
    private String preferredCameraId = "";
    private Size previewSize;
    /** 分析流尺寸：与预览同宽高比、分辨率更低，减少拷贝与折算开销 */
    private Size analysisSize;
    private int sensorOrientation;
    private int displayRotation;
    /** 前置相机：预览/分析流被 HAL 镜像，JPEG 不镜像，结果页要补一次水平翻转 */
    private boolean lensFacingFront;
    /** 送到检测/绘制链路（已旋转）的画面尺寸 */
    private int frameOutWidth;
    private int frameOutHeight;

    private final ExecutorService inferenceExecutor = Executors.newSingleThreadExecutor();
    private final FrameData frameData = new FrameData();
    private final IouTracker tracker = new IouTracker();
    private final EventLogger eventLogger = new EventLogger();
    private int frameIndex;
    private RknnDetector detector;
    /** 运行参数来自设置页，返回取景页时刷新 */
    private volatile float confidenceThreshold;
    private volatile int classFilter;
    private volatile boolean roiOnly;
    private volatile boolean lineCounting;
    /** 当前选择的模式（UI 线程写，推理线程读） */
    private volatile AiMode currentMode = AiMode.GENERAL;
    /** 推理线程要加载的模式；检测模型按它懒加载/重建 */
    private volatile AiMode pendingMode = AiMode.GENERAL;
    /** 推理线程实际持有的模型对应模式 */
    private AiMode detectorMode;
    private volatile long lastCostMs;
    private volatile String sdkVersionText = "";
    private long fpsWindowStart;
    private int fpsFrames;
    private float fps;
    private double copyAccMs;
    private int copyFrames;

    private final TextureView.SurfaceTextureListener textureListener =
            new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width,
                                                      int height) {
                    openCamera();
                }

                @Override
                public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface, int width,
                                                        int height) {
                    configureTransform(width, height);
                }

                @Override
                public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {
                }
            };

    private final CameraDevice.StateCallback deviceCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(@NonNull CameraDevice camera) {
            cameraDevice = camera;
            createPreviewSession();
        }

        @Override
        public void onDisconnected(@NonNull CameraDevice camera) {
            camera.close();
            cameraDevice = null;
        }

        @Override
        public void onError(@NonNull CameraDevice camera, int error) {
            Log.e(TAG, "camera error: " + error);
            camera.close();
            cameraDevice = null;
            runOnUiThread(() -> statusView.setText(
                    getString(R.string.camera_error_code, error)));
        }
    };

    /** 单次对焦完成（或失败）后恢复连续对焦，预览继续出帧 */
    private final CameraCaptureSession.CaptureCallback focusCallback =
            new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(@NonNull CameraCaptureSession session,
                                               @NonNull CaptureRequest request,
                                               @NonNull android.hardware.camera2.TotalCaptureResult result) {
                    Integer state = result.get(CaptureResult.CONTROL_AF_STATE);
                    if (state != null
                            && (state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                            || state == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)) {
                        resumePreview();
                    }
                }
            };

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        // 取景页要一直亮着：否则 60s 系统超时后会变暗/锁屏
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        previewView = findViewById(R.id.preview);
        overlayView = findViewById(R.id.overlay);
        decorView = findViewById(R.id.decor);
        statusView = findViewById(R.id.status);
        countsView = findViewById(R.id.counts);
        permissionCard = findViewById(R.id.permission_card);
        modePanel = findViewById(R.id.mode_panel);
        styleView = findViewById(R.id.style_preview);
        applyOrientationLayout();

        findViewById(R.id.btn_gallery).setOnClickListener(v -> pickFromGallery());
        findViewById(R.id.btn_settings).setOnClickListener(v -> openSettings());
        findViewById(R.id.btn_modes).setOnClickListener(v -> showModePanel());
        findViewById(R.id.btn_mode_close).setOnClickListener(v -> hideModePanel());
        findViewById(R.id.btn_grant).setOnClickListener(v ->
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERMISSION));
        findViewById(R.id.btn_pick_in_permission).setOnClickListener(v -> pickFromGallery());
        findViewById(R.id.btn_shutter).setOnClickListener(v -> takePhoto());
        installTapToFocus();
        bindModeCards();

        updatePermissionState();
        enterFullscreen();
        loadSettings();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            enterFullscreen();
        }
    }

    /** 竖屏时快门从右手边移到屏幕底部居中，横屏保持右手区 */
    private void applyOrientationLayout() {
        boolean portrait = getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_PORTRAIT;
        if (!portrait) {
            return;
        }
        android.view.View shutter = findViewById(R.id.btn_shutter);
        android.widget.FrameLayout.LayoutParams lp =
                (android.widget.FrameLayout.LayoutParams) shutter.getLayoutParams();
        lp.gravity = android.view.Gravity.BOTTOM | android.view.Gravity.CENTER_HORIZONTAL;
        lp.bottomMargin = Math.round(28f * getResources().getDisplayMetrics().density);
        lp.setMarginEnd(0);
        shutter.setLayoutParams(lp);
        // 560dp 模式面板在 800px 竖屏上会超出，改为左右留边铺满
        android.view.View panel = findViewById(R.id.mode_panel_content);
        int side = Math.round(16f * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout.LayoutParams panelLp =
                (android.widget.FrameLayout.LayoutParams) panel.getLayoutParams();
        panelLp.width = android.widget.FrameLayout.LayoutParams.MATCH_PARENT;
        panelLp.setMarginStart(side);
        panelLp.setMarginEnd(side);
        panel.setLayoutParams(panelLp);
    }

    /** 全屏沉浸：隐藏状态栏与导航栏，和设计稿一致。 */
    @SuppressWarnings("deprecation")
    private void enterFullscreen() {
        getWindow().getDecorView().setSystemUiVisibility(
                android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                        | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    /** 读取设置页参数；统计参考线同步到叠加层。 */
    private void loadSettings() {
        confidenceThreshold = SettingsStore.confidenceThreshold(this);
        classFilter = SettingsStore.classFilter(this);
        roiOnly = SettingsStore.roiOnly(this);
        lineCounting = SettingsStore.lineCounting(this);
        overlayView.setStatistics(roiOnly, lineCounting);
        currentMode = AiMode.fromId(SettingsStore.modeId(this));
        pendingMode = currentMode;
        refreshModeCards();
        applyModeUi(currentMode);

        // 设置页改了相机：先关掉当前会话，onResume 里按新相机重新打开
        String cameraPreference = SettingsStore.cameraId(this);
        if (!cameraPreference.equals(preferredCameraId)) {
            preferredCameraId = cameraPreference;
            if (cameraDevice != null) {
                closeCamera();
            }
        }
    }

    private static final int[] MODE_CARD_IDS = {
            R.id.mode_general, R.id.mode_cartoon
    };
    private static final AiMode[] MODE_CARD_MODES = {
            AiMode.GENERAL, AiMode.CARTOON
    };

    private void bindModeCards() {
        for (int i = 0; i < MODE_CARD_IDS.length; i++) {
            final AiMode mode = MODE_CARD_MODES[i];
            findViewById(MODE_CARD_IDS[i]).setOnClickListener(v -> {
                if (!mode.enabled) {
                    Toast.makeText(this, getString(R.string.mode_coming_soon, mode.title(this)),
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                switchMode(mode);
            });
        }
        refreshModeCards();
    }

    /** 当前模式高亮，其余可用模式普通样式，未开放模式置灰。 */
    private void refreshModeCards() {
        for (int i = 0; i < MODE_CARD_IDS.length; i++) {
            AiMode mode = MODE_CARD_MODES[i];
            android.view.View card = findViewById(MODE_CARD_IDS[i]);
            if (mode == currentMode) {
                card.setBackgroundResource(R.drawable.bg_mode_card_active);
                card.setAlpha(1f);
            } else if (mode.enabled) {
                card.setBackgroundResource(R.drawable.bg_mode_card);
                card.setAlpha(1f);
            } else {
                card.setBackgroundResource(R.drawable.bg_mode_card_disabled);
                card.setAlpha(0.6f);
            }
        }
    }

    private void showModePanel() {
        refreshModeCards();
        modePanel.setVisibility(android.view.View.VISIBLE);
    }

    private void hideModePanel() {
        modePanel.setVisibility(android.view.View.GONE);
    }

    /**
     * 切换模式：只改 UI 和待加载标记，真正的模型释放/加载在推理线程下一帧完成，
     * 避免切换瞬间阻塞相机预览。
     */
    private void switchMode(AiMode mode) {
        hideModePanel();
        if (mode == currentMode) {
            return;
        }
        currentMode = mode;
        pendingMode = mode;
        SettingsStore.setModeId(this, mode.name());
        refreshModeCards();
        applyModeUi(mode);
        statusView.setText(getString(R.string.mode_switching, mode.title(this)));
    }

    /** 卡通模式用 ImageView 铺风格化画面，其余模式走检测叠加层。 */
    private void applyModeUi(AiMode mode) {
        boolean cartoon = mode.renderer == AiMode.Renderer.CARTOON;
        styleView.setVisibility(cartoon ? android.view.View.VISIBLE : android.view.View.GONE);
        overlayView.setVisibility(cartoon ? android.view.View.GONE : android.view.View.VISIBLE);
        countsView.setVisibility(cartoon ? android.view.View.GONE : android.view.View.VISIBLE);
        decorView.setVisibility(cartoon ? android.view.View.VISIBLE : android.view.View.GONE);
        if (cartoon) {
            for (int i = 0; i < cartoonFace.length; i++) {
                cartoonFace[i] = -1;
            }
            decorView.start();
            tracker.reset();
            overlayView.clear();
        } else {
            decorView.stop();
            // 离开卡通模式就释放人脸模型，NPU 内存让给检测模型；放到推理线程里关，避免和出帧竞争
            final FaceDetectorRknn face = rknnFace;
            rknnFace = null;
            if (face != null) {
                inferenceExecutor.execute(face::close);
            }
        }
    }

    /** 推理线程调用：确保当前模式对应的模型已加载，模式变化时先释放旧模型。 */
    private void ensureDetector() {
        AiMode mode = pendingMode;
        if (detector != null && detectorMode == mode) {
            return;
        }
        if (detector != null) {
            detector.close();
            detector = null;
        }
        detectorMode = null;
        if (!mode.enabled || mode.modelAsset == null) {
            return;
        }
        try {
            detector = new RknnDetector(getApplicationContext(), mode.modelAsset,
                    mode.labelAsset);
            sdkVersionText = detector.sdkVersion();
            detectorMode = mode;
            Log.i(TAG, "detector ready: " + mode + " model=" + mode.modelAsset);
        } catch (Exception e) {
            Log.e(TAG, "load detector failed: " + mode, e);
            runOnUiThread(() -> statusView.setText(
                    getString(R.string.model_load_failed, mode.title(this))));
        }
    }

    private String modePrefix() {
        return currentMode == AiMode.GENERAL ? getString(R.string.status_live)
                : currentMode.title(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从设置页返回时让新阈值/过滤/曝光立即生效
        loadSettings();
        eventLogger.open(this);
        startBackgroundThread();
        if (previewView.isAvailable()) {
            openCamera();
        } else {
            previewView.setSurfaceTextureListener(textureListener);
        }
    }

    @Override
    protected void onPause() {
        closeCamera();
        decorView.stop();
        eventLogger.close();
        hideModePanel();
        overlayView.clear();
        tracker.reset();
        frameIndex = 0;
        countsView.setText(R.string.status_no_targets);
        stopBackgroundThread();
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (modePanel != null && modePanel.getVisibility() == android.view.View.VISIBLE) {
            hideModePanel();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        inferenceExecutor.execute(() -> {
            if (detector != null) {
                detector.close();
                detector = null;
            }
            if (rknnFace != null) {
                rknnFace.close();
                rknnFace = null;
            }
        });
        inferenceExecutor.shutdown();
    }

    private boolean hasCameraPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void updatePermissionState() {
        boolean granted = hasCameraPermission();
        permissionCard.setVisibility(granted ? android.view.View.GONE : android.view.View.VISIBLE);
        if (!granted) {
            statusView.setText(R.string.permission_needed);
        }
    }

    private void startBackgroundThread() {
        if (backgroundThread != null) {
            return;
        }
        backgroundThread = new HandlerThread("camera-bg");
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());
        // 取帧 + 平面拷贝也在关键路径上，同样绑大核并提优先级
        backgroundHandler.post(() -> {
            RknnDetector.nativePinToBigCores();
            android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_DISPLAY);
        });
    }

    private void stopBackgroundThread() {
        if (backgroundThread == null) {
            return;
        }
        backgroundThread.quitSafely();
        try {
            backgroundThread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        backgroundThread = null;
        backgroundHandler = null;
    }

    private void openCamera() {
        if (!hasCameraPermission() || cameraDevice != null) {
            return;
        }
        try {
            cameraManager = (CameraManager) getSystemService(CAMERA_SERVICE);
            if (cameraManager == null) {
                return;
            }
            String[] ids = cameraManager.getCameraIdList();
            if (ids.length == 0) {
                statusView.setText(R.string.camera_not_found);
                return;
            }
            cameraId = ids[0];
            // 设置页指定的相机存在就用它，不存在（拔掉/换机）回落第一台
            if (!preferredCameraId.isEmpty()) {
                for (String id : ids) {
                    if (id.equals(preferredCameraId)) {
                        cameraId = id;
                        break;
                    }
                }
            }
            CameraCharacteristics characteristics = cameraManager.getCameraCharacteristics(cameraId);
            Integer orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            // RK3576 的 HAL 上报 sensorOrientation=0，但摄像头随面板安装方向一起转了 90°：
            // 横屏(displayRotation=90)时无需旋转即可正立，因此按面板安装方向修正有效角度。
            int rawOrientation = orientation == null ? 0 : orientation;
            sensorOrientation = rawOrientation != 0
                    ? rawOrientation : readPanelOrientation();
            Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
            lensFacingFront = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
            // 当前镜像下前置相机输出整体翻转 180°（HAL 仍上报 0），按实测补偿
            if (lensFacingFront && sensorOrientation == 0) {
                sensorOrientation = 180;
            }
            activeArray = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            exposureRange = characteristics.get(
                    CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            exposureStep = characteristics.get(
                    CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            exposureSteps = desiredExposureSteps();
            StreamConfigurationMap map =
                    characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                statusView.setText(R.string.camera_caps_failed);
                return;
            }
            previewSize = chooseSize(map.getOutputSizes(SurfaceTexture.class), 1280, 720);
            displayRotation = currentDisplayDegrees();
            updateOverlayMirror();

            Size[] yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            analysisSize = chooseAnalysisSize(yuvSizes, previewSize);
            jpegSize = chooseSize(map.getOutputSizes(ImageFormat.JPEG),
                    previewSize.getWidth(), previewSize.getHeight());
            boolean swapped = ((sensorOrientation - displayRotation + 360) % 360) % 180 != 0;
            frameOutWidth = swapped ? analysisSize.getHeight() : analysisSize.getWidth();
            frameOutHeight = swapped ? analysisSize.getWidth() : analysisSize.getHeight();
            Log.i(TAG, "yuv sizes=" + Arrays.toString(yuvSizes)
                    + " analysis=" + analysisSize + " jpeg=" + jpegSize);

            imageReader = ImageReader.newInstance(analysisSize.getWidth(),
                    analysisSize.getHeight(), ImageFormat.YUV_420_888, 4);
            imageReader.setOnImageAvailableListener(this::onFrameAvailable, backgroundHandler);
            prepareJpegReader(sessionAttempt);

            cameraManager.openCamera(cameraId, deviceCallback, backgroundHandler);
            statusView.setText(R.string.camera_preparing);
        } catch (CameraAccessException | SecurityException e) {
            Log.e(TAG, "open camera failed", e);
            statusView.setText(getString(R.string.camera_open_failed, e.getMessage()));
        }
    }

    private void closeCamera() {
        if (captureSession != null) {
            captureSession.close();
            captureSession = null;
        }
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
        }
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }
        if (jpegReader != null) {
            jpegReader.close();
            jpegReader = null;
        }
        if (previewSurface != null) {
            previewSurface.release();
            previewSurface = null;
        }
        previewRequestBuilder = null;
        focusing = false;
        capturing = false;
        synchronized (pendingLock) {
            if (pendingImage != null) {
                pendingImage.close();
                pendingImage = null;
            }
            inferenceIdle = true;
        }
    }

    /** 三路输出通常可用；万一 HAL 不接受就逐级降级，保证预览先跑起来。 */
    private void createPreviewSession() {
        if (cameraDevice == null || previewSize == null) {
            return;
        }
        try {
            SurfaceTexture texture = previewView.getSurfaceTexture();
            if (texture == null) {
                return;
            }
            texture.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            configureTransform(previewView.getWidth(), previewView.getHeight());
            if (previewSurface != null) {
                previewSurface.release();
            }
            previewSurface = new Surface(texture);

            previewRequestBuilder =
                    cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewRequestBuilder.addTarget(previewSurface);
            // 分析流必须也在 request 的 target 里，否则 HAL 不会向 ImageReader 送帧
            previewRequestBuilder.addTarget(imageReader.getSurface());
            applyRequestSettings(previewRequestBuilder);

            List<Surface> surfaces = new ArrayList<>();
            surfaces.add(previewSurface);
            surfaces.add(imageReader.getSurface());
            if (sessionAttempt < 2 && jpegReader != null) {
                // JPEG 只作为会话的输出配置参与，不能挂到重复请求上：
                // 否则每帧预览都会吐一张 JPEG，拍照回调会被连续触发
                surfaces.add(jpegReader.getSurface());
            }

            final int attempt = sessionAttempt;
            cameraDevice.createCaptureSession(surfaces,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(@NonNull CameraCaptureSession session) {
                            if (cameraDevice == null) {
                                session.close();
                                return;
                            }
                            captureSession = session;
                            Log.i(TAG, "preview session configured, attempt=" + attempt
                                    + " size=" + previewSize + " jpeg=" + jpegSize);
                            try {
                                captureSession.setRepeatingRequest(
                                        previewRequestBuilder.build(), null, backgroundHandler);
                            } catch (CameraAccessException e) {
                                Log.e(TAG, "setRepeatingRequest failed", e);
                            }
                        }

                        @Override
                        public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                            session.close();
                            Log.w(TAG, "session configure failed, attempt=" + attempt);
                            if (attempt < 2) {
                                sessionAttempt = attempt + 1;
                                backgroundHandler.post(() -> {
                                    prepareJpegReader(sessionAttempt);
                                    createPreviewSession();
                                });
                            } else {
                                runOnUiThread(() ->
                                        statusView.setText(R.string.session_failed));
                            }
                        }
                    }, backgroundHandler);
        } catch (CameraAccessException e) {
            Log.e(TAG, "create session failed", e);
        }
    }

    /** 预览、拍照、对焦请求共用的参数。 */
    private void applyRequestSettings(CaptureRequest.Builder builder) {
        builder.set(CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        if (exposureSteps != 0) {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposureSteps);
        }
        if (focusRegion != null) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS,
                    new MeteringRectangle[]{focusRegion});
            builder.set(CaptureRequest.CONTROL_AE_REGIONS,
                    new MeteringRectangle[]{focusRegion});
        }
    }

    /** 设置里的 EV 值按硬件步长折算，并夹到硬件支持的范围内。 */
    private int desiredExposureSteps() {
        if (exposureStep == null || exposureStep.getDenominator() == 0) {
            return 0;
        }
        float stepEv = (float) exposureStep.getNumerator() / exposureStep.getDenominator();
        int steps = Math.round(SettingsStore.exposureEv(this) / stepEv);
        if (exposureRange != null) {
            steps = Math.max(exposureRange.getLower(), Math.min(exposureRange.getUpper(), steps));
        }
        return steps;
    }

    /** 准备 JPEG 输出流；attempt>=2 表示放弃拍照能力。 */
    private void prepareJpegReader(int attempt) {
        if (jpegReader != null) {
            jpegReader.close();
            jpegReader = null;
        }
        jpegOutputAvailable = false;
        if (attempt >= 2 || jpegSize == null) {
            return;
        }
        Size size = attempt == 0 ? jpegSize : previewSize;
        jpegReader = ImageReader.newInstance(size.getWidth(), size.getHeight(),
                ImageFormat.JPEG, 2);
        jpegReader.setOnImageAvailableListener(this::onJpegAvailable, backgroundHandler);
        jpegOutputAvailable = true;
    }

    /** 点击预览对焦：把 view 坐标反算成传感器坐标，设置测光/对焦区域。 */
    private void installTapToFocus() {
        final int slop = android.view.ViewConfiguration.get(this).getScaledTouchSlop();
        previewView.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    touchDownX = event.getX();
                    touchDownY = event.getY();
                    touchDownTime = SystemClock.uptimeMillis();
                    return true;
                case MotionEvent.ACTION_UP: {
                    float dx = event.getX() - touchDownX;
                    float dy = event.getY() - touchDownY;
                    if (SystemClock.uptimeMillis() - touchDownTime < 400
                            && dx * dx + dy * dy <= slop * slop * 4f) {
                        handleTapToFocus(event.getX(), event.getY());
                    }
                    return true;
                }
                default:
                    return true;
            }
        });
    }

    private void handleTapToFocus(float x, float y) {
        overlayView.showFocus(x, y);
        if (captureSession == null || cameraDevice == null || activeArray == null
                || frameOutWidth <= 0 || frameOutHeight <= 0 || focusing) {
            return;
        }
        int viewWidth = previewView.getWidth();
        int viewHeight = previewView.getHeight();
        if (viewWidth <= 0 || viewHeight <= 0) {
            return;
        }
        // 与叠加层一致：预览是 center-crop 铺满，先换算成画面归一化坐标
        float scale = Math.max((float) viewWidth / frameOutWidth,
                (float) viewHeight / frameOutHeight);
        float offsetX = (viewWidth - frameOutWidth * scale) / 2f;
        float offsetY = (viewHeight - frameOutHeight * scale) / 2f;
        float u = Math.max(0f, Math.min(1f, (x - offsetX) / (frameOutWidth * scale)));
        float v = Math.max(0f, Math.min(1f, (y - offsetY) / (frameOutHeight * scale)));
        // 画面是传感器旋转后的结果，反向旋转回传感器坐标
        int rotation = (sensorOrientation - displayRotation + 360) % 360;
        if (lensFacingFront) {
            // 预览被 HAL 镜像：横屏是左右翻转，竖屏旋转后变成上下翻转
            if (rotation % 180 != 0) {
                v = 1f - v;
            } else {
                u = 1f - u;
            }
        }
        float sensorU;
        float sensorV;
        if (rotation == 90) {
            sensorU = v;
            sensorV = 1f - u;
        } else if (rotation == 180) {
            sensorU = 1f - u;
            sensorV = 1f - v;
        } else if (rotation == 270) {
            sensorU = 1f - v;
            sensorV = u;
        } else {
            sensorU = u;
            sensorV = v;
        }
        int regionW = Math.max(1, activeArray.width() / 8);
        int regionH = Math.max(1, activeArray.height() / 8);
        int centerX = activeArray.left + Math.round(sensorU * activeArray.width());
        int centerY = activeArray.top + Math.round(sensorV * activeArray.height());
        int left = Math.max(activeArray.left,
                Math.min(activeArray.right - regionW, centerX - regionW / 2));
        int top = Math.max(activeArray.top,
                Math.min(activeArray.bottom - regionH, centerY - regionH / 2));
        focusRegion = new MeteringRectangle(left, top, regionW, regionH,
                MeteringRectangle.METERING_WEIGHT_MAX - 1);
        startSingleFocus();
    }

    /** 单次对焦：暂停重复请求 → 触发 AF → 完成回调里恢复预览。 */
    private void startSingleFocus() {
        if (cameraDevice == null || captureSession == null || previewSurface == null
                || previewRequestBuilder == null) {
            return;
        }
        try {
            CaptureRequest.Builder builder =
                    cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(previewSurface);
            builder.addTarget(imageReader.getSurface());
            applyRequestSettings(builder);
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER,
                    CaptureRequest.CONTROL_AF_TRIGGER_START);
            // 恢复预览时的重复请求也要带上新的测光区域
            applyRequestSettings(previewRequestBuilder);
            focusing = true;
            captureSession.stopRepeating();
            captureSession.capture(builder.build(), focusCallback, backgroundHandler);
        } catch (CameraAccessException e) {
            Log.e(TAG, "focus failed", e);
            resumePreview();
            return;
        }
        // 个别 HAL 不上报 AF 状态，兜底定时恢复，避免预览停在单帧
        backgroundHandler.postDelayed(this::resumePreview, 1500);
    }

    private void resumePreview() {
        if (!focusing || captureSession == null || previewRequestBuilder == null) {
            return;
        }
        focusing = false;
        try {
            captureSession.setRepeatingRequest(previewRequestBuilder.build(), null,
                    backgroundHandler);
        } catch (CameraAccessException e) {
            Log.e(TAG, "resume preview failed", e);
        }
    }

    private void takePhoto() {
        if (cameraDevice == null || captureSession == null || !jpegOutputAvailable
                || jpegReader == null) {
            Toast.makeText(this, R.string.capture_unavailable, Toast.LENGTH_SHORT).show();
            return;
        }
        if (capturing) {
            return;
        }
        try {
            CaptureRequest.Builder builder =
                    cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(previewSurface);
            builder.addTarget(imageReader.getSurface());
            builder.addTarget(jpegReader.getSurface());
            applyRequestSettings(builder);
            builder.set(CaptureRequest.JPEG_ORIENTATION,
                    (sensorOrientation - displayRotation + 360) % 360);
            capturing = true;
            captureSession.capture(builder.build(), null, backgroundHandler);
            statusView.setText(R.string.capture_in_progress);
        } catch (CameraAccessException e) {
            capturing = false;
            Toast.makeText(this, getString(R.string.capture_failed, e.getMessage()),
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void onJpegAvailable(ImageReader reader) {
        Image image = reader.acquireNextImage();
        if (image == null) {
            return;
        }
        try {
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            byte[] data = new byte[buffer.remaining()];
            buffer.get(data);
            File file = new File(getCacheDir(),
                    "capture_" + System.currentTimeMillis() + ".jpg");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(data);
            }
            capturing = false;
            runOnUiThread(() -> {
                statusView.setText(R.string.photo_saved);
                Intent intent = new Intent(this, ResultActivity.class);
                intent.putExtra(ResultActivity.EXTRA_IMAGE_PATH, file.getAbsolutePath());
                intent.putExtra(ResultActivity.EXTRA_MODE, currentMode.name());
                // 卡通照片沿用拍照瞬间正在显示的台词气泡
                intent.putExtra(ResultActivity.EXTRA_BUBBLE_TEXT,
                        decorView.currentBubbleText());
                // 前置的 JPEG 流相对取景预览左右镜像，按预览同一规则补一次水平翻转
                intent.putExtra(ResultActivity.EXTRA_MIRROR,
                        needsHorizontalMirror(
                                (sensorOrientation - displayRotation + 360) % 360));
                startActivity(intent);
            });
        } catch (Exception e) {
            Log.e(TAG, "save capture failed", e);
            capturing = false;
            runOnUiThread(() -> Toast.makeText(this,
                    getString(R.string.save_photo_failed, e.getMessage()),
                    Toast.LENGTH_SHORT).show());
        } finally {
            image.close();
        }
    }

    /** 前置相机镜像补偿：竖屏下分析图与预览已同向（实测），只需横屏保留水平翻转 */
    private void updateOverlayMirror() {
        int rotation = (sensorOrientation - displayRotation + 360) % 360;
        overlayView.setMirrored(needsHorizontalMirror(rotation));
        overlayView.setMirroredVertical(false);
    }

    /** 前置的 YUV/JPEG 流相对取景预览左右镜像：横屏时水平翻一次，竖屏实测同向 */
    private boolean needsHorizontalMirror(int rotation) {
        return lensFacingFront && rotation % 180 == 0;
    }

    private void configureTransform(int viewWidth, int viewHeight) {
        if (previewSize == null || viewWidth == 0 || viewHeight == 0) {
            return;
        }
        int rotation = (sensorOrientation - displayRotation + 360) % 360;
        boolean swapped = rotation % 180 != 0;
        float rotatedW = swapped ? previewSize.getHeight() : previewSize.getWidth();
        float rotatedH = swapped ? previewSize.getWidth() : previewSize.getHeight();
        float centerX = viewWidth / 2f;
        float centerY = viewHeight / 2f;
        // TextureView 默认把缓冲拉伸铺满视图；先抵消该拉伸，再旋转并按等比铺满
        float undoX = (float) previewSize.getWidth() / viewWidth;
        float undoY = (float) previewSize.getHeight() / viewHeight;
        float scale = Math.max((float) viewWidth / rotatedW,
                (float) viewHeight / rotatedH);
        Matrix matrix = new Matrix();
        matrix.postScale(undoX, undoY, centerX, centerY);
        matrix.postRotate(rotation, centerX, centerY);
        matrix.postScale(scale, scale, centerX, centerY);
        Log.i(TAG, "transform view=" + viewWidth + "x" + viewHeight
                + " preview=" + previewSize + " sensor=" + sensorOrientation
                + " display=" + displayRotation + " rotation=" + rotation);
        previewView.setTransform(matrix);
    }

    private void onFrameAvailable(ImageReader reader) {
        Image image = reader.acquireLatestImage();
        if (image == null) {
            return;
        }
        // 推理耗时大于出帧间隔：忙时只保留最新一帧。推理线程自己循环取这一帧，
        // 不再回相机线程中转，省掉一次线程唤醒（实测每帧能省 10ms 左右）。
        synchronized (pendingLock) {
            if (!inferenceIdle) {
                if (pendingImage != null) {
                    pendingImage.close();
                }
                pendingImage = image;
                return;
            }
            inferenceIdle = false;
        }
        inferenceExecutor.execute(() -> inferenceLoop(image));
    }

    /** 推理线程主循环：跑完一帧直接从挂起槽位取下一帧，避免线程往返。 */
    private void inferenceLoop(Image first) {
        // 推理线程默认会被调度到小核，NPU 提交/回读和预处理都跟着变慢
        RknnDetector.nativePinToBigCores();
        android.os.Process.setThreadPriority(
                android.os.Process.THREAD_PRIORITY_DISPLAY);
        Image next = first;
        while (next != null) {
            FrameData frame = null;
            try {
                long copyStart = SystemClock.elapsedRealtime();
                frame = frameData.fillFrom(next, sensorOrientation, displayRotation);
                logCopyCost(SystemClock.elapsedRealtime() - copyStart);
            } catch (Exception e) {
                Log.e(TAG, "frame convert failed", e);
            } finally {
                next.close();
            }
            if (frame != null) {
                if (pendingMode.renderer == AiMode.Renderer.CARTOON) {
                    runCartoon(frame);
                } else {
                    runInference(frame);
                }
            }
            synchronized (pendingLock) {
                next = pendingImage;
                pendingImage = null;
                if (next == null) {
                    inferenceIdle = true;
                    return;
                }
            }
        }
    }

    /** 每 30 帧打一次 plane 拷贝平均耗时，和 native 的分段耗时对照。 */
    private void logCopyCost(long costMs) {
        copyAccMs += costMs;
        copyFrames++;
        if (copyFrames >= 30) {
            Log.i("AiCamera-npu", "copy avg=" + Math.round(copyAccMs / copyFrames * 10) / 10f
                    + "ms size=" + analysisSize);
            copyAccMs = 0;
            copyFrames = 0;
        }
    }

    /** 卡通模式：YUV 直接进 native 滤镜，输出到复用的 Bitmap，再用 ImageView 铺满预览。 */
    private void runCartoon(FrameData frame) {
        // 切走以后可能还有排队的帧，直接丢掉，避免又把刚释放的人脸模型加载回来
        if (pendingMode.renderer != AiMode.Renderer.CARTOON) {
            return;
        }
        // 模式互斥：卡通只用本地滤镜，进模式时把检测模型放掉，省下 NPU 上下文和模型内存
        if (detector != null) {
            detector.close();
            detector = null;
            detectorMode = null;
        }
        try {
            if (cartoonFrames == null
                    || cartoonFrames[0].getWidth() != frame.outWidth
                    || cartoonFrames[0].getHeight() != frame.outHeight) {
                Bitmap first = Bitmap.createBitmap(frame.outWidth, frame.outHeight,
                        Bitmap.Config.ARGB_8888);
                Bitmap second = Bitmap.createBitmap(frame.outWidth, frame.outHeight,
                        Bitmap.Config.ARGB_8888);
                cartoonFrames = new Bitmap[]{first, second};
                cartoonFrameIndex = 0;
            }
            Bitmap target = cartoonFrames[cartoonFrameIndex];
            // 超过 1.5 秒没再检出人脸就关掉几何变形：位置过期后硬套大眼/瘦脸会把脸拉歪
            if (cartoonFace[7] > 0
                    && SystemClock.elapsedRealtime() - faceSeenAtMs > 1500L) {
                cartoonFace[7] = 0;
            }
            // 人脸检测用的是原始帧，不受大眼/瘦脸影响，所以这里可以一直套用变形
            final boolean detectFrame = (cartoonFrameCount % 6) == 0;
            long cost = CartoonStyler.styleYuv(frame.y, frame.u, frame.v,
                    frame.width, frame.height, frame.rotation,
                    needsHorizontalMirror(frame.rotation),
                    frame.yRowStride, frame.yPixelStride,
                    frame.uRowStride, frame.uPixelStride,
                    frame.vRowStride, frame.vPixelStride, target, cartoonFace);
            if (cost < 0) {
                runOnUiThread(() -> statusView.setText(R.string.cartoon_failed));
                return;
            }
            cartoonFrameIndex ^= 1;
            cartoonFrameCount++;
            if (detectFrame) {
                updateCartoonFace(frame);
            }
            lastCostMs = cost;
            float fps = nextFps();
            runOnUiThread(() -> {
                styleView.setImageBitmap(target);
                statusView.setText(getString(R.string.cartoon_status, cost,
                        Math.round(fps)));
            });
        } catch (Exception e) {
            Log.e(TAG, "cartoon style failed", e);
            runOnUiThread(() -> statusView.setText(
                    getString(R.string.cartoon_failed_detail, e.getMessage())));
        }
    }

    /**
     * 卡通模式的人脸检测：RetinaFace RKNN 直接吃原始 YUV 帧，输出人脸框和 5 个关键点。
     * 每若干帧更新一次，结果同时驱动气泡避让、美颜范围和大眼/瘦脸变形。
     */
    private void updateCartoonFace(FrameData frame) {
        // 已经在切走的帧就别再把人脸模型加载回来
        if (pendingMode.renderer != AiMode.Renderer.CARTOON) {
            return;
        }
        if (rknnFace == null) {
            if (rknnFaceFailed) {
                return;
            }
            try {
                rknnFace = new FaceDetectorRknn(this, "RetinaFace_mobile320.rknn");
                Log.i(TAG, "face rknn ready, sdk=" + rknnFace.sdkVersion());
            } catch (Exception e) {
                rknnFaceFailed = true;
                Log.e(TAG, "face rknn init failed", e);
                return;
            }
        }
        final float[] faces = rknnFace.detect(frame.y, frame.u, frame.v,
                frame.width, frame.height, frame.rotation,
                needsHorizontalMirror(frame.rotation),
                frame.yRowStride, frame.yPixelStride,
                frame.uRowStride, frame.uPixelStride,
                frame.vRowStride, frame.vPixelStride, 0.6f);
        if (faces == null || faces.length < 15) {
            // 没检出时保留上一次的位置，避免气泡和变形突然跳回画面中间
            return;
        }
        // native 已按分数排序，取最大的一张脸：x1,y1,x2,y2,score + 5 个关键点
        final float x1 = faces[0];
        final float y1 = faces[1];
        final float x2 = faces[2];
        final float y2 = faces[3];
        final float leftEyeX = faces[5];
        final float leftEyeY = faces[6];
        final float rightEyeX = faces[7];
        final float rightEyeY = faces[8];
        final float faceW = Math.max(0.01f, x2 - x1);
        final float faceH = Math.max(0.01f, y2 - y1);
        // 框是眉眼到下巴，往上再留出头发的高度，气泡才不会压在头上
        final float headTop = clamp01(y1 - faceH * 0.55f);
        final float headBottom = clamp01(y2 + faceH * 0.05f);
        final float headLeft = clamp01(x1 - faceW * 0.08f);
        final float headRight = clamp01(x2 + faceW * 0.08f);
        final float midX = (leftEyeX + rightEyeX) * 0.5f;
        final float midY = (leftEyeY + rightEyeY) * 0.5f;
        // 眼距换算成"以画面宽度为 1"的比例，和 native 的大眼参数对齐
        final float dx = rightEyeX - leftEyeX;
        final float dy = (rightEyeY - leftEyeY) * (frame.outHeight / (float) frame.outWidth);
        final float eyeDist = (float) Math.sqrt(dx * dx + dy * dy);
        cartoonFace[0] = Math.round(headLeft * 1000f);
        cartoonFace[1] = Math.round(headTop * 1000f);
        cartoonFace[2] = Math.round(headRight * 1000f);
        cartoonFace[3] = Math.round(headBottom * 1000f);
        cartoonFace[4] = Math.round(clamp01(midX) * 1000f);
        cartoonFace[5] = Math.round(clamp01(midY) * 1000f);
        cartoonFace[6] = Math.round(clamp01(eyeDist) * 1000f);
        cartoonFace[7] = 1;
        faceSeenAtMs = SystemClock.elapsedRealtime();
        decorView.setSubject(headLeft, headTop, headRight, headBottom, 1f);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private void runInference(FrameData frame) {
        try {
            if (detector == null || detectorMode != pendingMode) {
                runOnUiThread(() -> statusView.setText(R.string.result_loading_model));
                ensureDetector();
            }
            if (detector == null) {
                return;
            }
            long start = SystemClock.elapsedRealtime();
            List<Detection> detections = detector.detectYuv(frame.y, frame.u, frame.v,
                    frame.width, frame.height, frame.rotation,
                    frame.yRowStride, frame.yPixelStride,
                    frame.uRowStride, frame.uPixelStride,
                    frame.vRowStride, frame.vPixelStride,
                    confidenceThreshold, NMS_THRESHOLD);
            long cost = SystemClock.elapsedRealtime() - start;
            lastCostMs = cost;
            float fps = nextFps();
            List<Detection> filtered = filterDetections(detections, frame.outWidth,
                    frame.outHeight);
            IouTracker.Result tracked = tracker.update(filtered, frame.outHeight, lineCounting);
            frameIndex++;
            for (Track track : tracked.appeared) {
                eventLogger.logAppear(track);
            }
            for (Track track : tracked.disappeared) {
                eventLogger.logDisappear(track);
            }
            for (Track track : tracked.crossedIn) {
                eventLogger.logCross(track, true);
            }
            for (Track track : tracked.crossedOut) {
                eventLogger.logCross(track, false);
            }
            // 逐帧 JSON 会占掉几毫秒的 log 写入，按 1/3 抽样输出即可
            if (frameIndex % 3 == 0) {
                eventLogger.logFrame(frameIndex, cost, fps, tracked.active);
            }
            if (frameIndex % 30 == 0) {
                eventLogger.logCounts(frameIndex, tracked.counts, tracked.online,
                        tracked.totalIn, tracked.totalOut);
            }
            String countsText = formatCounts(tracked);
            runOnUiThread(() -> {
                overlayView.setResults(tracked.active, frame.outWidth, frame.outHeight);
                countsView.setText(countsText);
                statusView.setText(getString(R.string.detect_status, modePrefix(), cost,
                        Math.round(fps), tracked.active.size()));
            });
        } catch (Exception e) {
            Log.e(TAG, "inference failed", e);
            runOnUiThread(() -> statusView.setText(
                    getString(R.string.detect_failed, e.getMessage())));
        }
    }

    /** 设置页的类别过滤与中央区域统计；都关闭时直接复用原列表。 */
    private List<Detection> filterDetections(List<Detection> detections, int width, int height) {
        if (classFilter == SettingsStore.FILTER_ALL && !roiOnly) {
            return detections;
        }
        List<Detection> kept = new ArrayList<>(detections.size());
        for (Detection detection : detections) {
            if (!ClassFilter.accept(classFilter, detection.classId)) {
                continue;
            }
            if (roiOnly && width > 0 && height > 0) {
                float centerX = (detection.left + detection.right) * 0.5f / width;
                float centerY = (detection.top + detection.bottom) * 0.5f / height;
                if (centerX < 0.2f || centerX > 0.8f || centerY < 0.2f || centerY > 0.8f) {
                    continue;
                }
            }
            kept.add(detection);
        }
        return kept;
    }

    /** 在线计数文案：person×2  tv×1；开启越线后附带进/出累计。 */
    private String formatCounts(IouTracker.Result tracked) {
        StringBuilder builder = new StringBuilder();
        if (tracked.online == 0) {
            builder.append(getString(R.string.status_no_targets));
        } else {
            builder.append(getString(R.string.counts_online));
            int index = 0;
            for (Map.Entry<String, Integer> entry : tracked.counts.entrySet()) {
                if (index++ > 0) {
                    builder.append("  ");
                }
                builder.append(entry.getKey()).append('×').append(entry.getValue());
            }
        }
        if (lineCounting) {
            builder.append(getString(R.string.counts_crossing, tracked.totalIn,
                    tracked.totalOut));
        }
        return builder.toString();
    }

    /** 每秒统计一次实际推理帧率（只在推理线程调用）。 */
    private float nextFps() {
        long now = SystemClock.elapsedRealtime();
        if (fpsWindowStart == 0) {
            fpsWindowStart = now;
            return 0f;
        }
        fpsFrames++;
        long elapsed = now - fpsWindowStart;
        if (elapsed < 1000) {
            return fps;
        }
        fps = fpsFrames * 1000f / elapsed;
        fpsFrames = 0;
        fpsWindowStart = now;
        return fps;
    }

    /** 相机一帧的 YUV 数据；缓冲复用，避免每帧分配 1.4MB 触发 GC。 */
    private static final byte[] EMPTY = new byte[0];

    private static final class FrameData {
        byte[] y = EMPTY;
        byte[] u = EMPTY;
        byte[] v = EMPTY;
        int width;
        int height;
        int rotation;
        int yRowStride;
        int yPixelStride;
        int uRowStride;
        int uPixelStride;
        int vRowStride;
        int vPixelStride;
        int outWidth;
        int outHeight;

        FrameData fillFrom(Image image, int sensorOrientation, int displayRotation) {
            Image.Plane[] planes = image.getPlanes();
            y = copyPlane(planes[0], y);
            u = copyPlane(planes[1], u);
            v = copyPlane(planes[2], v);
            width = image.getWidth();
            height = image.getHeight();
            rotation = (sensorOrientation - displayRotation + 360) % 360;
            yRowStride = planes[0].getRowStride();
            yPixelStride = planes[0].getPixelStride();
            uRowStride = planes[1].getRowStride();
            uPixelStride = planes[1].getPixelStride();
            vRowStride = planes[2].getRowStride();
            vPixelStride = planes[2].getPixelStride();
            boolean swapped = rotation == 90 || rotation == 270;
            outWidth = swapped ? height : width;
            outHeight = swapped ? width : height;
            return this;
        }

        private static byte[] copyPlane(Image.Plane plane, byte[] reuse) {
            ByteBuffer buffer = plane.getBuffer();
            int length = buffer.remaining();
            if (reuse.length < length) {
                reuse = new byte[length];
            }
            buffer.get(reuse, 0, length);
            return reuse;
        }
    }

    /** 面板安装方向（persist.panel.orientation），用于修正相机传感器角度 */
    private static int readPanelOrientation() {
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method getInt =
                    props.getMethod("getInt", String.class, int.class);
            Object value = getInt.invoke(null, "persist.panel.orientation", 0);
            return value instanceof Integer ? (Integer) value : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private int currentDisplayDegrees() {
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        switch (rotation) {
            case Surface.ROTATION_90:
                return 90;
            case Surface.ROTATION_180:
                return 180;
            case Surface.ROTATION_270:
                return 270;
            default:
                return 0;
        }
    }

    private void pickFromGallery() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("image/*");
        startActivityForResult(intent, REQ_PICK_IMAGE);
    }

    private void openSettings() {
        Intent intent = new Intent(this, SettingsActivity.class);
        intent.putExtra(SettingsActivity.EXTRA_COST_MS, lastCostMs);
        intent.putExtra(SettingsActivity.EXTRA_SDK_VERSION, sdkVersionText);
        startActivity(intent);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_IMAGE || resultCode != RESULT_OK
                || data == null || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) {
                return;
            }
            File file = new File(getCacheDir(), "picked_" + System.currentTimeMillis() + ".jpg");
            try (FileOutputStream out = new FileOutputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
            }
            Intent intent = new Intent(this, ResultActivity.class);
            intent.putExtra(ResultActivity.EXTRA_IMAGE_PATH, file.getAbsolutePath());
            intent.putExtra(ResultActivity.EXTRA_MODE, currentMode.name());
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.pick_failed, e.getMessage()),
                    Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA_PERMISSION) {
            return;
        }
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            updatePermissionState();
            openCamera();
        } else {
            statusView.setText(R.string.permission_needed);
            Toast.makeText(this, R.string.permission_denied_toast, Toast.LENGTH_LONG).show();
        }
    }

    /**
     * 分析流尺寸：必须与预览同宽高比（否则叠加框会错位），长边优先不超过 960。
     * 模型输入只有 640，再高的分辨率没有收益，只会多花拷贝和缩放的时间。
     */
    private static Size chooseAnalysisSize(Size[] sizes, Size preview) {
        if (sizes == null || sizes.length == 0) {
            return preview;
        }
        final int maxLongSide = 960;
        final float previewRatio = (float) preview.getWidth() / preview.getHeight();
        final boolean previewLandscape = preview.getWidth() >= preview.getHeight();
        Size best = null;
        for (Size size : sizes) {
            int longSide = Math.max(size.getWidth(), size.getHeight());
            if (longSide > maxLongSide) {
                continue;
            }
            if ((size.getWidth() >= size.getHeight()) != previewLandscape) {
                continue;
            }
            float ratio = (float) size.getWidth() / size.getHeight();
            if (Math.abs(ratio - previewRatio) > 0.01f) {
                continue;
            }
            if (best == null || size.getWidth() * size.getHeight()
                    > best.getWidth() * best.getHeight()) {
                best = size;
            }
        }
        return best != null ? best : preview;
    }

    private static Size chooseSize(Size[] sizes, int targetWidth, int targetHeight) {
        Size best = null;
        for (Size size : sizes) {
            if (size.getWidth() > targetWidth || size.getHeight() > targetHeight) {
                continue;
            }
            if (best == null || size.getWidth() * size.getHeight()
                    > best.getWidth() * best.getHeight()) {
                best = size;
            }
        }
        if (best != null) {
            return best;
        }
        best = sizes[0];
        for (Size size : sizes) {
            if (size.getWidth() * size.getHeight() < best.getWidth() * best.getHeight()) {
                best = size;
            }
        }
        return best;
    }
}
