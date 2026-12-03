package com.quectel.demo;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * YOLOv5 系列 INT8 模型 + RK3576 NPU（librknnrt）的本地检测器。
 * 模型与标签随 APK 打包；类别数由 native 从输出张量推导，换模型不用改解码。
 */
public final class RknnDetector implements Closeable {

    private static final String DEFAULT_MODEL_ASSET = "yolov5s-640-640.rknn";
    private static final String DEFAULT_LABEL_ASSET = "coco_labels.txt";

    static {
        System.loadLibrary("aicam");
    }

    private final String[] labels;
    private long handle;

    public RknnDetector(Context context) throws IOException {
        this(context, DEFAULT_MODEL_ASSET, DEFAULT_LABEL_ASSET);
    }

    public RknnDetector(Context context, String modelAsset, String labelAsset)
            throws IOException {
        AssetManager assets = context.getAssets();
        labels = readLabels(assets, labelAsset);
        byte[] model = readAsset(assets, modelAsset);
        handle = nativeInit(model);
        if (handle == 0) {
            throw new IOException(context.getString(R.string.rknn_init_failed, modelAsset));
        }
    }

    public String sdkVersion() {
        return handle == 0 ? "" : nativeVersion(handle);
    }

    public List<Detection> detect(Bitmap bitmap, float confThreshold, float nmsThreshold) {
        if (handle == 0) {
            throw new IllegalStateException("detector released");
        }
        return toDetections(nativeDetect(handle, bitmap, confThreshold, nmsThreshold));
    }

    /**
     * 直接用相机 YUV 帧推理；直出显示坐标（width/height 为旋转后的尺寸）。
     */
    public List<Detection> detectYuv(byte[] y, byte[] u, byte[] v, int width, int height,
                                     int rotation,
                                     int yRowStride, int yPixelStride,
                                     int uRowStride, int uPixelStride,
                                     int vRowStride, int vPixelStride,
                                     float confThreshold, float nmsThreshold) {
        if (handle == 0) {
            throw new IllegalStateException("detector released");
        }
        return toDetections(nativeDetectYuv(handle, y, u, v, width, height, rotation,
                yRowStride, yPixelStride, uRowStride, uPixelStride,
                vRowStride, vPixelStride, confThreshold, nmsThreshold));
    }

    private List<Detection> toDetections(float[] raw) {
        List<Detection> result = new ArrayList<>();
        if (raw == null || raw.length < 1) {
            return result;
        }
        int count = (int) raw[0];
        for (int i = 0; i < count; i++) {
            int base = 1 + i * 6;
            int classId = (int) raw[base + 5];
            String label = classId >= 0 && classId < labels.length ? labels[classId] : "cls_" + classId;
            result.add(new Detection(raw[base], raw[base + 1], raw[base + 2], raw[base + 3],
                    raw[base + 4], classId, label));
        }
        return result;
    }

    private static byte[] readAsset(AssetManager assets, String name) throws IOException {
        try (InputStream is = assets.open(name);
             ByteArrayOutputStream bos = new ByteArrayOutputStream(is.available())) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = is.read(buffer)) > 0) {
                bos.write(buffer, 0, read);
            }
            return bos.toByteArray();
        }
    }

    private static String[] readLabels(AssetManager assets, String labelAsset)
            throws IOException {
        List<String> lines = new ArrayList<>();
        try (InputStream is = assets.open(labelAsset)) {
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(is));
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.trim().isEmpty()) {
                    lines.add(line.trim());
                }
            }
        }
        return lines.toArray(new String[0]);
    }

    @Override
    public void close() {
        if (handle != 0) {
            nativeRelease(handle);
            handle = 0;
        }
    }

    /**
     * 把当前线程绑到 big.LITTLE 的大核簇。相机取帧和推理线程默认会落到小核上，
     * YUV 转换、NPU 提交与结果回读会慢一倍多，绑核后帧率提升明显。
     */
    public static native void nativePinToBigCores();

    private native long nativeInit(byte[] model);

    private native float[] nativeDetect(long handle, Bitmap bitmap, float conf, float nms);

    private native float[] nativeDetectYuv(long handle, byte[] y, byte[] u, byte[] v,
                                           int width, int height, int rotation,
                                           int yRowStride, int yPixelStride,
                                           int uRowStride, int uPixelStride,
                                           int vRowStride, int vPixelStride,
                                           float conf, float nms);

    private native String nativeVersion(long handle);

    private native void nativeRelease(long handle);
}
