package com.quectel.demo;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 运行参数的持久化：置信度阈值、类别过滤、曝光补偿、区域/越线统计。
 */
final class SettingsStore {

    private static final String FILE = "ai_camera_settings";

    private static final String KEY_CONFIDENCE = "confidence_threshold";
    private static final String KEY_CLASS_FILTER = "class_filter";
    private static final String KEY_EXPOSURE = "exposure_ev";
    private static final String KEY_ROI = "roi_only";
    private static final String KEY_LINE = "line_count";
    private static final String KEY_MODE = "ai_mode";
    private static final String KEY_CAMERA = "camera_id";
    private static final String KEY_LANGUAGE = "language";

    static final float MIN_CONFIDENCE = 0.15f;
    static final float MAX_CONFIDENCE = 0.75f;
    /** 演示默认阈值 */
    static final float DEFAULT_CONFIDENCE = 0.30f;

    /** 类别过滤：全部 */
    static final int FILTER_ALL = 0;
    /** 类别过滤：只留人 */
    static final int FILTER_PERSON = 1;
    /** 类别过滤：只留车辆 */
    static final int FILTER_VEHICLE = 2;
    /** 类别过滤：只留动物 */
    static final int FILTER_ANIMAL = 3;

    private SettingsStore() {
    }

    static float confidenceThreshold(Context context) {
        return prefs(context).getFloat(KEY_CONFIDENCE, DEFAULT_CONFIDENCE);
    }

    static void setConfidenceThreshold(Context context, float value) {
        prefs(context).edit().putFloat(KEY_CONFIDENCE, value).apply();
    }

    static int classFilter(Context context) {
        return prefs(context).getInt(KEY_CLASS_FILTER, FILTER_ALL);
    }

    static void setClassFilter(Context context, int value) {
        prefs(context).edit().putInt(KEY_CLASS_FILTER, value).apply();
    }

    static float exposureEv(Context context) {
        return prefs(context).getFloat(KEY_EXPOSURE, 0f);
    }

    static void setExposureEv(Context context, float value) {
        prefs(context).edit().putFloat(KEY_EXPOSURE, value).apply();
    }

    /** 只统计画面中央区域 */
    static boolean roiOnly(Context context) {
        return prefs(context).getBoolean(KEY_ROI, false);
    }

    static void setRoiOnly(Context context, boolean value) {
        prefs(context).edit().putBoolean(KEY_ROI, value).apply();
    }

    /** 画面 1/2 处越线计数 */
    static boolean lineCounting(Context context) {
        return prefs(context).getBoolean(KEY_LINE, false);
    }

    static void setLineCounting(Context context, boolean value) {
        prefs(context).edit().putBoolean(KEY_LINE, value).apply();
    }

    /** 上次选择的 AI 模式（存枚举名） */
    static String modeId(Context context) {
        return prefs(context).getString(KEY_MODE, AiMode.GENERAL.name());
    }

    static void setModeId(Context context, String value) {
        prefs(context).edit().putString(KEY_MODE, value).apply();
    }

    /** 指定使用的相机 id；空串表示自动（优先第一台，找不到时回落） */
    static String cameraId(Context context) {
        return prefs(context).getString(KEY_CAMERA, "");
    }

    static void setCameraId(Context context, String value) {
        prefs(context).edit().putString(KEY_CAMERA, value).apply();
    }

    /** 界面语言：空串跟随系统，zh 中文，en 英文 */
    static String language(Context context) {
        return prefs(context).getString(KEY_LANGUAGE, LocaleHelper.SYSTEM);
    }

    static void setLanguage(Context context, String value) {
        prefs(context).edit().putString(KEY_LANGUAGE, value).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }
}
