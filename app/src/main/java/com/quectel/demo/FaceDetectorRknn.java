package com.quectel.demo;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * RetinaFace-mobile320 的 RKNN 封装：输入相机 YUV 帧，输出人脸框和 5 个关键点。
 * 所有坐标都是归一化的显示坐标（0..1），已包含前置镜像，可直接用于气泡和美化。
 */
public final class FaceDetectorRknn {

    static {
        System.loadLibrary("aicam");
    }

    private long handle;

    public FaceDetectorRknn(Context context, String modelAsset) throws IOException {
        byte[] model = readAsset(context, modelAsset);
        handle = nativeInit(model);
        if (handle == 0) {
            throw new IOException("face detector init failed");
        }
    }

    public boolean isReady() {
        return handle != 0;
    }

    /**
     * 每张脸返回 15 个 float：x1,y1,x2,y2,score，以及 5 个关键点的 x/y
     * （左眼、右眼、鼻尖、左嘴角、右嘴角）。没有检出返回 null。
     */
    public float[] detect(byte[] y, byte[] u, byte[] v, int width, int height,
                          int rotation, boolean mirror,
                          int yRowStride, int yPixelStride,
                          int uRowStride, int uPixelStride,
                          int vRowStride, int vPixelStride, float threshold) {
        if (handle == 0) {
            return null;
        }
        return nativeDetect(handle, y, u, v, width, height, rotation, mirror,
                yRowStride, yPixelStride, uRowStride, uPixelStride,
                vRowStride, vPixelStride, threshold);
    }

    public String sdkVersion() {
        return handle == 0 ? "" : nativeVersion(handle);
    }

    public void close() {
        if (handle != 0) {
            nativeRelease(handle);
            handle = 0;
        }
    }

    private static byte[] readAsset(Context context, String name) throws IOException {
        try (InputStream is = context.getAssets().open(name);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = is.read(buffer)) > 0) {
                bos.write(buffer, 0, read);
            }
            return bos.toByteArray();
        }
    }

    private static native long nativeInit(byte[] model);

    private static native float[] nativeDetect(long handle,
                                               byte[] y, byte[] u, byte[] v,
                                               int width, int height, int rotation,
                                               boolean mirror,
                                               int yRowStride, int yPixelStride,
                                               int uRowStride, int uPixelStride,
                                               int vRowStride, int vPixelStride,
                                               float threshold);

    private static native void nativeRelease(long handle);

    private static native String nativeVersion(long handle);
}
