package com.quectel.demo;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 对拍照/相册图片执行端侧 RKNN 目标检测，并叠加检测框显示。
 */
public class ResultActivity extends AppCompatActivity {

    public static final String EXTRA_IMAGE_PATH = "image_path";
    /** 拍照/选图时所在的 AI 模式，结果页用同一套模型分析 */
    public static final String EXTRA_MODE = "ai_mode";
    /** 前置相机：HAL 只镜像预览流，JPEG 不镜像，这里补一次水平翻转 */
    public static final String EXTRA_MIRROR = "mirror";
    /** 竖屏时前置镜像变成上下翻转 */
    public static final String EXTRA_MIRROR_VERTICAL = "mirror_vertical";
    /** 拍照瞬间取景页正在显示的台词，卡通照片会把它画进气泡 */
    public static final String EXTRA_BUBBLE_TEXT = "bubble_text";
    private static final String TAG = "AiCamera";
    private static final float NMS_THRESHOLD = 0.45f;
    private static final int MAX_DECODE_SIZE = 1600;

    private ImageView imageView;
    private TextView statusView;
    private TextView metaView;
    private View saveButton;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private RknnDetector detector;
    private Bitmap annotated;
    private String imagePath;
    private String sdkVersion = "";
    private AiMode mode = AiMode.GENERAL;
    private boolean mirror;
    private boolean mirrorVertical;
    /** 拍照瞬间的台词；为空表示不需要烘气泡（如相册选图） */
    private String bubbleText;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_result);

        imageView = findViewById(R.id.result_image);
        statusView = findViewById(R.id.result_status);
        metaView = findViewById(R.id.result_meta);
        saveButton = findViewById(R.id.btn_save);
        View closeButton = findViewById(R.id.btn_close);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());

        saveButton.setEnabled(false);
        saveButton.setAlpha(0.5f);
        saveButton.setOnClickListener(v -> saveResult());
        closeButton.setOnClickListener(v -> finish());

        imagePath = getIntent().getStringExtra(EXTRA_IMAGE_PATH);
        mode = AiMode.fromId(getIntent().getStringExtra(EXTRA_MODE));
        mirror = getIntent().getBooleanExtra(EXTRA_MIRROR, false);
        mirrorVertical = getIntent().getBooleanExtra(EXTRA_MIRROR_VERTICAL, false);
        bubbleText = getIntent().getStringExtra(EXTRA_BUBBLE_TEXT);
        applyOrientationLayout();
        if (imagePath == null) {
            statusView.setText(R.string.no_image);
            return;
        }
        metaView.setText(R.string.result_preparing);
        statusView.setText(R.string.result_loading_model);
        enterFullscreen();
        runDetection();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            enterFullscreen();
        }
    }

    @SuppressWarnings("deprecation")
    private void enterFullscreen() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    /** 竖屏时结果页从左右排布改为上下排布 */
    private void applyOrientationLayout() {
        boolean portrait = getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_PORTRAIT;
        if (!portrait) {
            return;
        }
        LinearLayout root = findViewById(R.id.result_root);
        root.setOrientation(LinearLayout.VERTICAL);
        FrameLayout imageContainer = findViewById(R.id.result_image_container);
        LinearLayout.LayoutParams imageLp =
                (LinearLayout.LayoutParams) imageContainer.getLayoutParams();
        imageLp.width = LinearLayout.LayoutParams.MATCH_PARENT;
        imageLp.height = 0;
        imageLp.weight = 1f;
        imageContainer.setLayoutParams(imageLp);
        View sidePanel = findViewById(R.id.result_side_panel);
        LinearLayout.LayoutParams sideLp =
                (LinearLayout.LayoutParams) sidePanel.getLayoutParams();
        sideLp.width = LinearLayout.LayoutParams.MATCH_PARENT;
        sideLp.height = LinearLayout.LayoutParams.WRAP_CONTENT;
        sidePanel.setLayoutParams(sideLp);
    }

    private void runDetection() {
        executor.execute(() -> {
            Bitmap source = decodeSampled(imagePath, MAX_DECODE_SIZE);
            if (source == null) {
                runOnUiThread(() -> statusView.setText(R.string.decode_failed));
                return;
            }
            if (source.getConfig() != Bitmap.Config.ARGB_8888) {
                source = source.copy(Bitmap.Config.ARGB_8888, false);
            }
            try {
                if (mode.renderer == AiMode.Renderer.CARTOON) {
                    applyCartoonStyle(source);
                    return;
                }
                if (mode.modelAsset == null) {
                    // 其他无模型模式，只展示原图
                    Bitmap output = source.copy(Bitmap.Config.ARGB_8888, true);
                    annotated = output;
                    runOnUiThread(() -> {
                        imageView.setImageBitmap(annotated);
                        metaView.setText(getString(R.string.result_mode_no_detection,
                                mode.title(this)));
                        statusView.setText(R.string.result_no_model);
                        saveButton.setEnabled(true);
                        saveButton.setAlpha(1f);
                    });
                    return;
                }
                if (detector == null) {
                    long initStart = SystemClock.elapsedRealtime();
                    detector = new RknnDetector(getApplicationContext(), mode.modelAsset,
                            mode.labelAsset);
                    sdkVersion = detector.sdkVersion();
                    Log.i(TAG, "rknn init " + (SystemClock.elapsedRealtime() - initStart)
                            + " ms, mode=" + mode.name() + ", sdk=" + sdkVersion);
                }
                long start = SystemClock.elapsedRealtime();
                List<Detection> detections = filterByClass(detector.detect(source,
                        SettingsStore.confidenceThreshold(this), NMS_THRESHOLD));
                long cost = SystemClock.elapsedRealtime() - start;

                Bitmap output = source.copy(Bitmap.Config.ARGB_8888, true);
                drawDetections(output, detections);
                annotated = output;
                String meta = getString(R.string.result_infer_meta, mode.title(this),
                        shortVersion(sdkVersion), cost);
                String summary = buildSummary(detections);
                runOnUiThread(() -> {
                    imageView.setImageBitmap(annotated);
                    metaView.setText(meta);
                    statusView.setText(summary);
                    saveButton.setEnabled(true);
                    saveButton.setAlpha(1f);
                });
            } catch (Exception e) {
                Log.e(TAG, "detect failed", e);
                runOnUiThread(() -> statusView.setText(
                        getString(R.string.detect_failed, e.getMessage())));
            }
        });
    }

    /** 卡通模式：对拍下的照片套用同一套本地滤镜，保证结果页与取景一致 */
    private void applyCartoonStyle(Bitmap source) {
        final int[] face = detectFace(source);
        Bitmap output = cartoonize(source, face);
        if (output == null) {
            runOnUiThread(() -> statusView.setText(R.string.cartoon_failed));
            return;
        }
        final float density = getResources().getDisplayMetrics().density;
        final float w = output.getWidth();
        final float h = output.getHeight();
        Canvas canvas = new Canvas(output);
        // 取景页的暗角、漫画边框和贴纸也画进照片，保存后和预览观感一致
        CartoonDecorView.drawPhotoDecorations(canvas, w, h, density);
        // 台词气泡按拍照瞬间的文案和人脸位置补上
        if (bubbleText != null && !bubbleText.isEmpty()) {
            final boolean hasFace = face != null && face[7] > 0;
            CartoonDecorView.drawPhotoBubble(canvas, w, h, density, bubbleText, hasFace,
                    hasFace ? face[0] / 1000f : 0f,
                    hasFace ? face[1] / 1000f : 0f,
                    hasFace ? face[2] / 1000f : 0f,
                    hasFace ? face[3] / 1000f : 0f);
        }
        annotated = output;
        runOnUiThread(() -> {
            imageView.setImageBitmap(annotated);
            metaView.setText(getString(R.string.result_cartoon_meta, mode.title(this)));
            statusView.setText(R.string.result_cartoon_done);
            saveButton.setEnabled(true);
            saveButton.setAlpha(1f);
        });
    }

    /** ARGB 位图转 I420，交给 native 卡通滤镜重绘；face 为检测到的人脸参数，可空 */
    private Bitmap cartoonize(Bitmap src, int[] face) {
        int w = src.getWidth() & ~1;
        int h = src.getHeight() & ~1;
        if (w <= 0 || h <= 0) {
            return null;
        }
        int[] argb = new int[w * h];
        src.getPixels(argb, 0, w, 0, 0, w, h);
        byte[] y = new byte[w * h];
        byte[] u = new byte[(w / 2) * (h / 2)];
        byte[] v = new byte[(w / 2) * (h / 2)];
        for (int j = 0; j < h; j++) {
            int row = j * w;
            for (int i = 0; i < w; i++) {
                int c = argb[row + i];
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;
                y[row + i] = (byte) ((77 * r + 150 * g + 29 * b) >> 8);
                if ((j & 1) == 0 && (i & 1) == 0) {
                    int uu = ((-43 * r - 85 * g + 128 * b) >> 8) + 128;
                    int vv = ((128 * r - 107 * g - 21 * b) >> 8) + 128;
                    int k = (j >> 1) * (w / 2) + (i >> 1);
                    u[k] = (byte) Math.max(0, Math.min(255, uu));
                    v[k] = (byte) Math.max(0, Math.min(255, vv));
                }
            }
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        // 镜像已在 decodeSampled 里按 EXTRA_MIRROR 补过，这里不再翻
        long cost = CartoonStyler.styleYuv(y, u, v, w, h, 0, false,
                w, 1, w / 2, 1, w / 2, 1, out, face);
        if (cost < 0) {
            out.recycle();
            return null;
        }
        Log.i(TAG, "cartoon style " + cost + " ms, " + w + "x" + h);
        return out;
    }

    /**
     * 拍照后的卡通图也走和取景页同一套 RetinaFace RKNN 检测，
     * 返回 left/top/right/bottom + 两眼中心 x/y + 眼距（0..1000）+ 变形开关，没检出返回 null。
     * 位图先缩到 640 宽并转成 YUV420（4:2:0），再喂给 native 的检测接口。
     */
    private int[] detectFace(Bitmap src) {
        FaceDetectorRknn detector = null;
        try {
            detector = new FaceDetectorRknn(this, "RetinaFace_mobile320.rknn");
            final int sw = Math.min(640, src.getWidth()) & ~1;
            final int sh = Math.max(2, Math.round(src.getHeight() * (sw / (float) src.getWidth()))) & ~1;
            Bitmap scaled = Bitmap.createScaledBitmap(src, sw, sh, false);
            final int[] argb = new int[sw * sh];
            scaled.getPixels(argb, 0, sw, 0, 0, sw, sh);
            scaled.recycle();
            final int cw = sw / 2;
            final int ch = sh / 2;
            final byte[] y = new byte[sw * sh];
            final byte[] u = new byte[cw * ch];
            final byte[] v = new byte[cw * ch];
            for (int j = 0; j < sh; j++) {
                for (int i = 0; i < sw; i++) {
                    final int color = argb[j * sw + i];
                    final int r = (color >> 16) & 0xFF;
                    final int g = (color >> 8) & 0xFF;
                    final int b = color & 0xFF;
                    y[j * sw + i] = (byte) ((77 * r + 150 * g + 29 * b) >> 8);
                    if ((i & 1) == 0 && (j & 1) == 0) {
                        u[(j >> 1) * cw + (i >> 1)] =
                                (byte) (((-43 * r - 85 * g + 128 * b) >> 8) + 128);
                        v[(j >> 1) * cw + (i >> 1)] =
                                (byte) (((128 * r - 107 * g - 21 * b) >> 8) + 128);
                    }
                }
            }
            final float[] faces = detector.detect(y, u, v, sw, sh, 0, false,
                    sw, 1, cw, 1, cw, 1, 0.6f);
            if (faces == null || faces.length < 15) {
                Log.i(TAG, "result face none");
                return null;
            }
            Log.i(TAG, String.format(Locale.US,
                    "result face box=%.3f,%.3f,%.3f,%.3f score=%.2f eye=%.3f,%.3f/%.3f,%.3f",
                    faces[0], faces[1], faces[2], faces[3], faces[4],
                    faces[5], faces[6], faces[7], faces[8]));
            final float faceW = Math.max(0.01f, faces[2] - faces[0]);
            final float faceH = Math.max(0.01f, faces[3] - faces[1]);
            final float midX = (faces[5] + faces[7]) * 0.5f;
            final float midY = (faces[6] + faces[8]) * 0.5f;
            final float dx = faces[7] - faces[5];
            final float dy = (faces[8] - faces[6]) * (sh / (float) sw);
            final float eyeDist = (float) Math.sqrt(dx * dx + dy * dy);
            return new int[]{
                    toThousand(faces[0] - faceW * 0.08f),
                    toThousand(faces[1] - faceH * 0.55f),
                    toThousand(faces[2] + faceW * 0.08f),
                    toThousand(faces[3] + faceH * 0.05f),
                    toThousand(midX),
                    toThousand(midY),
                    toThousand(eyeDist),
                    1
            };
        } catch (Exception e) {
            Log.w(TAG, "face detect failed", e);
            return null;
        } finally {
            if (detector != null) {
                detector.close();
            }
        }
    }

    private static int toThousand(float normalized) {
        return Math.round(Math.max(0f, Math.min(1f, normalized)) * 1000f);
    }

    private String buildSummary(List<Detection> detections) {
        if (detections.isEmpty()) {
            return getString(R.string.result_no_targets);
        }
        Map<String, Integer> counts = new TreeMap<>();
        for (Detection detection : detections) {
            Integer value = counts.get(detection.label);
            counts.put(detection.label, value == null ? 1 : value + 1);
        }
        StringBuilder builder = new StringBuilder();
        builder.append(getString(R.string.result_found, detections.size()));
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            builder.append("\n").append(entry.getKey()).append(" × ").append(entry.getValue());
        }
        return builder.toString();
    }

    private static String shortVersion(String version) {
        if (version == null || version.isEmpty()) {
            return "";
        }
        String[] parts = version.split("/");
        String api = parts[0].trim();
        int space = api.indexOf(' ');
        if (space > 0) {
            api = api.substring(0, space);
        }
        String driver = parts.length > 1 ? parts[1].trim() : "";
        return driver.isEmpty() ? api : api + " / " + driver;
    }

    private void drawDetections(Bitmap bitmap, List<Detection> detections) {
        Canvas canvas = new Canvas(bitmap);
        float stroke = Math.max(3f, bitmap.getWidth() / 320f);
        int accent = Color.rgb(45, 212, 191);
        Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        boxPaint.setStyle(Paint.Style.STROKE);
        boxPaint.setStrokeWidth(stroke);
        boxPaint.setColor(accent);

        float textSize = Math.max(22f, bitmap.getWidth() / 42f);
        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setTextSize(textSize);
        textPaint.setColor(Color.rgb(4, 33, 26));
        textPaint.setFakeBoldText(true);

        Paint chipPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        chipPaint.setColor(accent);

        List<RectF> placedChips = new ArrayList<>();
        for (Detection detection : detections) {
            float left = Math.max(0f, detection.left);
            float top = Math.max(0f, detection.top);
            float right = Math.min(bitmap.getWidth(), detection.right);
            float bottom = Math.min(bitmap.getHeight(), detection.bottom);
            if (right <= left || bottom <= top) {
                continue;
            }
            canvas.drawRect(left, top, right, bottom, boxPaint);

            String text = String.format(Locale.US, "%s %.0f%%", detection.label,
                    detection.score * 100f);
            float padH = textSize * 0.4f;
            float padV = textSize * 0.22f;
            float textWidth = textPaint.measureText(text);
            float chipHeight = textSize + padV * 2f;
            float chipWidth = textWidth + padH * 2f;
            float chipTop = top - chipHeight - stroke;
            if (chipTop < 0f) {
                chipTop = top + stroke;
            }
            float chipLeft = Math.max(0f, Math.min(left, bitmap.getWidth() - chipWidth));
            RectF chip = new RectF(chipLeft, chipTop, chipLeft + chipWidth,
                    chipTop + chipHeight);
            for (int guard = 0; guard < 6; guard++) {
                boolean overlapped = false;
                for (RectF other : placedChips) {
                    if (RectF.intersects(chip, other)) {
                        overlapped = true;
                        break;
                    }
                }
                if (!overlapped) {
                    break;
                }
                chip.offset(0f, chipHeight + stroke * 2f);
                if (chip.bottom > bitmap.getHeight()) {
                    chip.offset(0f, bitmap.getHeight() - chip.bottom);
                    break;
                }
            }
            placedChips.add(chip);
            canvas.drawRoundRect(chip, chipHeight / 2f, chipHeight / 2f, chipPaint);
            canvas.drawText(text, chip.left + padH, chip.top + padV + textSize * 0.82f,
                    textPaint);
        }
    }

    private void saveResult() {
        if (annotated == null) {
            return;
        }
        executor.execute(() -> {
            String fileName = "ai_camera_" + System.currentTimeMillis() + ".jpg";
            try {
                String location;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
                    values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                    values.put(MediaStore.Images.Media.RELATIVE_PATH,
                            Environment.DIRECTORY_PICTURES + "/AiCamera");
                    Uri uri = getContentResolver().insert(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) {
                        throw new IllegalStateException(getString(R.string.save_no_media));
                    }
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                        annotated.compress(Bitmap.CompressFormat.JPEG, 95, out);
                    }
                    location = getString(R.string.save_location, fileName);
                } else {
                    File dir = new File(getExternalFilesDir(Environment.DIRECTORY_PICTURES),
                            "AiCamera");
                    if (!dir.exists() && !dir.mkdirs()) {
                        throw new IllegalStateException(getString(R.string.save_no_dir));
                    }
                    File file = new File(dir, fileName);
                    try (FileOutputStream out = new FileOutputStream(file)) {
                        annotated.compress(Bitmap.CompressFormat.JPEG, 95, out);
                    }
                    location = file.getAbsolutePath();
                }
                runOnUiThread(() -> Toast.makeText(this,
                        getString(R.string.saved, location),
                        Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                Log.e(TAG, "save failed", e);
                runOnUiThread(() -> Toast.makeText(this,
                        getString(R.string.save_failed, e.getMessage()),
                        Toast.LENGTH_SHORT).show());
            }
        });
    }

    /** 设置页的类别过滤对齐到单图分析，保证取景与拍照结果口径一致。 */
    private List<Detection> filterByClass(List<Detection> detections) {
        // 类别过滤基于 COCO 类别 id，换成专用模型时不适用
        if (mode != AiMode.GENERAL) {
            return detections;
        }
        int filter = SettingsStore.classFilter(this);
        if (filter == SettingsStore.FILTER_ALL) {
            return detections;
        }
        List<Detection> kept = new ArrayList<>(detections.size());
        for (Detection detection : detections) {
            if (ClassFilter.accept(filter, detection.classId)) {
                kept.add(detection);
            }
        }
        return kept;
    }

    private Bitmap decodeSampled(String path, int maxSize) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(path, options);
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            return null;
        }
        int sample = 1;
        while (Math.max(options.outWidth, options.outHeight) / (sample * 2) >= maxSize) {
            sample *= 2;
        }
        BitmapFactory.Options decode = new BitmapFactory.Options();
        decode.inSampleSize = sample;
        decode.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return applyExifRotation(path, BitmapFactory.decodeFile(path, decode));
    }

    /** 相机写入的 JPEG 带 EXIF 方向；BitmapFactory 不会自动应用，这里手动转正。 */
    private Bitmap applyExifRotation(String path, Bitmap bitmap) {
        if (bitmap == null) {
            return null;
        }
        int orientation;
        try {
            @SuppressWarnings("deprecation")
            ExifInterface exif = new ExifInterface(path);
            orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL);
        } catch (Exception e) {
            return mirrorIfNeeded(bitmap);
        }
        int degrees;
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90:
                degrees = 90;
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                degrees = 180;
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                degrees = 270;
                break;
            default:
                return mirrorIfNeeded(bitmap);
        }
        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(),
                bitmap.getHeight(), matrix, true);
        if (rotated != bitmap) {
            bitmap.recycle();
        }
        return mirrorIfNeeded(rotated);
    }

    /** 前置的 JPEG 流相对取景预览左右镜像，横屏时补一次水平翻转，照片与所见一致 */
    private Bitmap mirrorIfNeeded(Bitmap bitmap) {
        if ((!mirror && !mirrorVertical) || bitmap == null) {
            return bitmap;
        }
        Matrix matrix = new Matrix();
        matrix.postScale(mirrorVertical ? 1f : -1f, mirrorVertical ? -1f : 1f,
                bitmap.getWidth() / 2f, bitmap.getHeight() / 2f);
        Bitmap mirrored = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(),
                bitmap.getHeight(), matrix, true);
        if (mirrored != bitmap) {
            bitmap.recycle();
        }
        return mirrored;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.execute(() -> {
            if (detector != null) {
                detector.close();
                detector = null;
            }
        });
        executor.shutdown();
    }
}
