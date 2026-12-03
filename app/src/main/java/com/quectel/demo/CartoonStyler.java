package com.quectel.demo;

import android.graphics.Bitmap;

/**
 * 白盒卡通滤镜：纯 CPU 整数运算，不占 NPU，也不依赖任何第三方模型。
 * 输入相机 YUV 帧，直接写入复用的 ARGB_8888 Bitmap。
 */
public final class CartoonStyler {

    static {
        System.loadLibrary("aicam");
    }

    private CartoonStyler() {
    }

    /**
     * @param mirror   输出时额外做左右翻转：本机前置 YUV/JPEG 相对取景预览是镜像的
     * @param faceRect 可空；显示坐标下的人脸框 4 个 0..1000 整数 left/top/right/bottom，
     *                 非空时美颜只作用在脸部并自动加强
     * @return 处理耗时（毫秒），失败返回 -1
     */
    public static long styleYuv(byte[] y, byte[] u, byte[] v, int width, int height,
                                int rotation, boolean mirror,
                                int yRowStride, int yPixelStride,
                                int uRowStride, int uPixelStride,
                                int vRowStride, int vPixelStride,
                                Bitmap out, int[] faceRect) {
        if (out == null || out.isRecycled()) {
            return -1;
        }
        return nativeStyleYuv(y, u, v, width, height, rotation, mirror,
                yRowStride, yPixelStride, uRowStride, uPixelStride,
                vRowStride, vPixelStride, out, faceRect);
    }

    private static native long nativeStyleYuv(byte[] y, byte[] u, byte[] v,
                                              int width, int height, int rotation, boolean mirror,
                                              int yRowStride, int yPixelStride,
                                              int uRowStride, int uPixelStride,
                                              int vRowStride, int vPixelStride,
                                              Bitmap out, int[] faceRect);
}
