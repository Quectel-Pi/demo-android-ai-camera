package com.quectel.demo;

import android.content.Context;
import android.content.Intent;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 设置页（对齐设计稿 03）：置信度阈值、类别过滤、曝光补偿、统计范围、
 * 模型 / NPU 信息，以及事件导出文件的查看与清理。改完即存，返回取景页生效。
 */
public class SettingsActivity extends AppCompatActivity {

    static final String EXTRA_COST_MS = "cost_ms";
    static final String EXTRA_SDK_VERSION = "sdk_version";
    /** 曝光滑块每档 0.5 EV，两侧各 4 档 */
    private static final float EV_STEP_UI = 0.5f;
    private static final int EV_SLIDER_STEPS = 4;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        enterFullscreen();
        applyOrientationLayout();
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());

        bindThreshold();
        bindClassFilter();
        bindExposure();
        bindStatistics();
        bindCamera();
        bindRuntimeInfo();
        bindEvents();
        bindLanguage();
    }

    /** 竖屏时设置页从两列改为单列，避免卡片被挤窄 */
    private void applyOrientationLayout() {
        boolean portrait = getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_PORTRAIT;
        if (!portrait) {
            return;
        }
        LinearLayout columns = findViewById(R.id.settings_columns);
        columns.setOrientation(LinearLayout.VERTICAL);
        LinearLayout left = findViewById(R.id.settings_left);
        LinearLayout right = findViewById(R.id.settings_right);
        stackColumn(left, 0);
        stackColumn(right, 10);
    }

    private void stackColumn(LinearLayout column, int marginTopDp) {
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) column.getLayoutParams();
        lp.width = LinearLayout.LayoutParams.MATCH_PARENT;
        lp.height = LinearLayout.LayoutParams.WRAP_CONTENT;
        lp.weight = 0f;
        lp.setMarginStart(0);
        lp.topMargin = Math.round(marginTopDp * getResources().getDisplayMetrics().density);
        column.setLayoutParams(lp);
    }

    private void bindThreshold() {
        TextView thresholdValue = findViewById(R.id.threshold_value);
        SeekBar seekBar = findViewById(R.id.threshold_seek);
        seekBar.setMax(Math.round((SettingsStore.MAX_CONFIDENCE - SettingsStore.MIN_CONFIDENCE) * 100));
        float current = SettingsStore.confidenceThreshold(this);
        seekBar.setProgress(Math.round((current - SettingsStore.MIN_CONFIDENCE) * 100));
        thresholdValue.setText(String.format(Locale.US, "%.2f", current));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                float threshold = SettingsStore.MIN_CONFIDENCE + progress / 100f;
                thresholdValue.setText(String.format(Locale.US, "%.2f", threshold));
                if (fromUser) {
                    SettingsStore.setConfidenceThreshold(SettingsActivity.this, threshold);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
            }
        });
    }

    /** 四个互斥的类别分组，选中项用高亮底色。 */
    private void bindClassFilter() {
        int current = SettingsStore.classFilter(this);
        bindFilterPill(findViewById(R.id.filter_all), SettingsStore.FILTER_ALL, current);
        bindFilterPill(findViewById(R.id.filter_person), SettingsStore.FILTER_PERSON, current);
        bindFilterPill(findViewById(R.id.filter_vehicle), SettingsStore.FILTER_VEHICLE, current);
        bindFilterPill(findViewById(R.id.filter_animal), SettingsStore.FILTER_ANIMAL, current);
    }

    private void bindFilterPill(TextView view, int filter, int current) {
        boolean selected = filter == current;
        view.setBackgroundResource(selected
                ? R.drawable.bg_btn_primary : R.drawable.bg_btn_secondary);
        view.setTextColor(selected
                ? ContextCompat.getColor(this, R.color.ink)
                : ContextCompat.getColor(this, R.color.white));
        view.setOnClickListener(v -> {
            SettingsStore.setClassFilter(this, filter);
            bindClassFilter();
        });
    }

    private void bindExposure() {
        SeekBar seekBar = findViewById(R.id.ev_seek);
        TextView value = findViewById(R.id.ev_value);
        seekBar.setMax(EV_SLIDER_STEPS * 2);
        float current = SettingsStore.exposureEv(this);
        seekBar.setProgress(Math.round(current / EV_STEP_UI) + EV_SLIDER_STEPS);
        value.setText(formatEv(current));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                float ev = (progress - EV_SLIDER_STEPS) * EV_STEP_UI;
                value.setText(formatEv(ev));
                if (fromUser) {
                    SettingsStore.setExposureEv(SettingsActivity.this, ev);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
            }
        });
    }

    private void bindStatistics() {
        TextView roi = findViewById(R.id.toggle_roi);
        TextView line = findViewById(R.id.toggle_line);
        renderToggle(roi, getString(R.string.toggle_roi), SettingsStore.roiOnly(this));
        renderToggle(line, getString(R.string.toggle_line), SettingsStore.lineCounting(this));
        roi.setOnClickListener(v -> {
            SettingsStore.setRoiOnly(this, !SettingsStore.roiOnly(this));
            renderToggle(roi, getString(R.string.toggle_roi), SettingsStore.roiOnly(this));
        });
        line.setOnClickListener(v -> {
            SettingsStore.setLineCounting(this, !SettingsStore.lineCounting(this));
            renderToggle(line, getString(R.string.toggle_line),
                    SettingsStore.lineCounting(this));
        });
    }

    private void renderToggle(TextView view, String label, boolean enabled) {
        view.setText(label + getString(enabled ? R.string.toggle_on : R.string.toggle_off));
        view.setBackgroundResource(enabled
                ? R.drawable.bg_btn_primary : R.drawable.bg_btn_secondary);
        view.setTextColor(enabled
                ? ContextCompat.getColor(this, R.color.ink)
                : ContextCompat.getColor(this, R.color.white));
    }

    /**
     * 相机选择：只有一台相机时直接用默认，不提供切换；
     * 多台（如内置 + USB）时列出来，选择存到设置，回取景页自动重开。
     */
    private void bindCamera() {
        LinearLayout options = findViewById(R.id.camera_options);
        TextView hint = findViewById(R.id.camera_hint);
        options.removeAllViews();
        List<CameraInfo> cameras = CameraInfo.list(this);
        String current = SettingsStore.cameraId(this);
        if (cameras.isEmpty()) {
            hint.setText(R.string.camera_no_devices);
            return;
        }
        if (cameras.size() == 1) {
            hint.setText(R.string.camera_single);
            addCameraPill(options, cameras.get(0).label, true, null);
            return;
        }
        hint.setText(getString(R.string.camera_multi, cameras.size()));
        addCameraPill(options, getString(R.string.camera_auto), current.isEmpty(), () -> {
            SettingsStore.setCameraId(this, "");
            bindCamera();
        });
        for (CameraInfo info : cameras) {
            addCameraPill(options, info.label, info.id.equals(current), () -> {
                SettingsStore.setCameraId(this, info.id);
                bindCamera();
            });
        }
    }

    private void addCameraPill(LinearLayout container, String text, boolean selected,
                               Runnable onClick) {
        float density = getResources().getDisplayMetrics().density;
        TextView view = new TextView(this);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (int) (30 * density));
        if (container.getChildCount() > 0) {
            params.setMarginStart((int) (6 * density));
        }
        view.setLayoutParams(params);
        view.setGravity(Gravity.CENTER);
        view.setPadding((int) (12 * density), 0, (int) (12 * density), 0);
        view.setTextSize(11);
        view.setText(text);
        view.setBackgroundResource(selected
                ? R.drawable.bg_btn_primary : R.drawable.bg_btn_secondary);
        view.setTextColor(selected
                ? ContextCompat.getColor(this, R.color.ink)
                : ContextCompat.getColor(this, R.color.white));
        if (onClick != null) {
            view.setOnClickListener(v -> onClick.run());
        }
        container.addView(view);
    }

    /** 相机条目：id + 面向（后置/前置/外接），同一面向多台时靠 id 区分 */
    private static final class CameraInfo {
        final String id;
        final String label;

        CameraInfo(String id, String label) {
            this.id = id;
            this.label = label;
        }

        static List<CameraInfo> list(Context context) {
            List<CameraInfo> result = new ArrayList<>();
            CameraManager manager =
                    (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (manager == null) {
                return result;
            }
            try {
                for (String id : manager.getCameraIdList()) {
                    String facing = context.getString(R.string.camera_label_generic);
                    try {
                        CameraCharacteristics characteristics =
                                manager.getCameraCharacteristics(id);
                        Integer value = characteristics.get(CameraCharacteristics.LENS_FACING);
                        if (value != null) {
                            if (value == CameraCharacteristics.LENS_FACING_BACK) {
                                facing = context.getString(R.string.camera_label_back);
                            } else if (value == CameraCharacteristics.LENS_FACING_FRONT) {
                                facing = context.getString(R.string.camera_label_front);
                            } else if (value == CameraCharacteristics.LENS_FACING_EXTERNAL) {
                                facing = context.getString(R.string.camera_label_external);
                            }
                        }
                    } catch (Exception ignored) {
                        // 个别设备不允许读取特性，退回通用名称
                    }
                    result.add(new CameraInfo(id,
                            context.getString(R.string.camera_label_with_id, facing, id)));
                }
            } catch (Exception ignored) {
                // 相机服务不可用时不展示选项
            }
            return result;
        }
    }

    private void bindRuntimeInfo() {
        long costMs = getIntent().getLongExtra(EXTRA_COST_MS, 0);
        TextView costView = findViewById(R.id.npu_cost);
        costView.setText(costMs > 0
                ? getString(R.string.npu_cost, costMs)
                : getString(R.string.npu_cost_none));

        String sdkVersion = getIntent().getStringExtra(EXTRA_SDK_VERSION);
        TextView runtimeView = findViewById(R.id.npu_runtime);
        runtimeView.setText(getString(R.string.npu_runtime, shortVersion(sdkVersion)));
    }

    /** 展示事件文件目录、大小，并提供清空入口（演示前重置统计）。 */
    private void bindEvents() {
        TextView pathView = findViewById(R.id.events_path);
        TextView sizeView = findViewById(R.id.events_size);
        pathView.setText("Android/data/" + getPackageName() + "/files/events");
        renderEventSize(sizeView);
        findViewById(R.id.btn_clear_events).setOnClickListener(v -> {
            File dir = EventLogger.dir(this);
            File[] files = dir.listFiles();
            int removed = 0;
            if (files != null) {
                for (File file : files) {
                    if (file.isFile() && file.delete()) {
                        removed++;
                    }
                }
            }
            renderEventSize(sizeView);
            Toast.makeText(this, getString(R.string.events_cleared, removed),
                    Toast.LENGTH_SHORT).show();
        });
    }

    private void renderEventSize(TextView view) {
        File[] files = EventLogger.dir(this).listFiles();
        if (files == null || files.length == 0) {
            view.setText(R.string.events_none);
            return;
        }
        long total = 0;
        for (File file : files) {
            total += file.length();
        }
        view.setText(getString(R.string.events_size, files.length, readableSize(total)));
    }

    /** 应用内语言：跟随系统 / 中文 / English；切换后重启到取景页使资源生效 */
    private void bindLanguage() {
        TextView system = findViewById(R.id.lang_system);
        TextView chinese = findViewById(R.id.lang_zh);
        TextView english = findViewById(R.id.lang_en);
        String current = SettingsStore.language(this);
        styleLanguagePill(system, current.isEmpty());
        styleLanguagePill(chinese, LocaleHelper.CHINESE.equals(current));
        styleLanguagePill(english, LocaleHelper.ENGLISH.equals(current));
        system.setOnClickListener(v -> selectLanguage(LocaleHelper.SYSTEM));
        chinese.setOnClickListener(v -> selectLanguage(LocaleHelper.CHINESE));
        english.setOnClickListener(v -> selectLanguage(LocaleHelper.ENGLISH));
    }

    private void styleLanguagePill(TextView view, boolean selected) {
        view.setBackgroundResource(selected
                ? R.drawable.bg_btn_primary : R.drawable.bg_btn_secondary);
        view.setTextColor(ContextCompat.getColor(this,
                selected ? R.color.ink : R.color.white));
    }

    private void selectLanguage(String language) {
        if (SettingsStore.language(this).equals(language)) {
            return;
        }
        SettingsStore.setLanguage(this, language);
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        startActivity(intent);
    }

    private static String readableSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.US, "%.0f KB", bytes / 1024f);
        }
        return String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f));
    }

    private static String formatEv(float ev) {
        return String.format(Locale.US, "%+.1f", ev);
    }

    /** "2.3.2 (429f97ae@2025-04-09T09:08:16) / 0.9.8" → "2.3.2 / 0.9.8" */
    private static String shortVersion(String sdkVersion) {
        if (sdkVersion == null || sdkVersion.isEmpty()) {
            return "—";
        }
        int space = sdkVersion.indexOf(' ');
        int slash = sdkVersion.indexOf(" / ");
        if (space > 0 && slash > space) {
            return sdkVersion.substring(0, space) + sdkVersion.substring(slash);
        }
        return sdkVersion;
    }

    /** 和取景页保持一致的全屏沉浸 */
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
}
