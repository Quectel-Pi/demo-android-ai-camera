package com.quectel.demo;

import android.content.Context;

/**
 * 互斥的 AI 模式注册表：每个模式对应一套模型资产、标签与渲染方式。
 * 新增检测类模式时，只需把模型/标签放进 assets 并在这里登记。
 */
public enum AiMode {

    GENERAL(R.string.mode_general, R.string.mode_general_sub,
            "yolov5s-640-640.rknn", "coco_labels.txt", true, Renderer.DETECTION),

    CARTOON(R.string.mode_cartoon, R.string.mode_cartoon_sub,
            null, null, true, Renderer.CARTOON);

    /** 结果怎么画到屏幕上 */
    public enum Renderer {
        /** 检测框 + 标签 */
        DETECTION,
        /** 风格化整帧画面 */
        CARTOON
    }

    public final int titleRes;
    public final int subtitleRes;
    public final String modelAsset;
    public final String labelAsset;
    public final boolean enabled;
    public final Renderer renderer;

    AiMode(int titleRes, int subtitleRes, String modelAsset, String labelAsset,
           boolean enabled, Renderer renderer) {
        this.titleRes = titleRes;
        this.subtitleRes = subtitleRes;
        this.modelAsset = modelAsset;
        this.labelAsset = labelAsset;
        this.enabled = enabled;
        this.renderer = renderer;
    }

    public String title(Context context) {
        return context.getString(titleRes);
    }

    public String subtitle(Context context) {
        return context.getString(subtitleRes);
    }

    /** 解析持久化用的名字；无效或未开放时回落到通用检测。 */
    public static AiMode fromId(String id) {
        if (id != null) {
            for (AiMode mode : values()) {
                if (mode.name().equals(id)) {
                    return mode.enabled ? mode : GENERAL;
                }
            }
        }
        return GENERAL;
    }
}
