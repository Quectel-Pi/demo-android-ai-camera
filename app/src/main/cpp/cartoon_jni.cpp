#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <algorithm>
#include <chrono>
#include <vector>

#include "cartoon_styler.h"

#define STYLE_TAG "AiCamera-style"
#define STYLE_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, STYLE_TAG, __VA_ARGS__)

namespace {

// 每帧复用，避免重复分配 YUV 平面缓冲
thread_local std::vector<uint8_t> g_y;
thread_local std::vector<uint8_t> g_u;
thread_local std::vector<uint8_t> g_v;

bool copyPlane(JNIEnv *env, jbyteArray src, std::vector<uint8_t> *dst) {
    if (src == nullptr) {
        return false;
    }
    const jsize len = env->GetArrayLength(src);
    dst->resize((size_t) len);
    env->GetByteArrayRegion(src, 0, len, reinterpret_cast<jbyte *>(dst->data()));
    return true;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_quectel_demo_CartoonStyler_nativeStyleYuv(
        JNIEnv *env, jclass /*clazz*/,
        jbyteArray y, jbyteArray u, jbyteArray v,
        jint width, jint height, jint rotation, jboolean mirrorH,
        jint yRowStride, jint yPixelStride,
        jint uRowStride, jint uPixelStride,
        jint vRowStride, jint vPixelStride,
        jobject bitmap, jintArray faceRect) {
    if (!copyPlane(env, y, &g_y) || !copyPlane(env, u, &g_u) || !copyPlane(env, v, &g_v)) {
        return -1;
    }
    if (bitmap == nullptr) {
        return -1;
    }
    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS
            || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        STYLE_LOGE("bitmap format unsupported: %d", info.format);
        return -1;
    }
    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS
            || pixels == nullptr) {
        STYLE_LOGE("lock bitmap failed");
        return -1;
    }

    // 0..3 人脸框，4..6 两眼中心与眼距（0..1000 归一化），7 为几何变形开关；-1 表示没检出
    int face[8] = {-1, -1, -1, -1, -1, -1, -1, -1};
    const bool hasFaceRect = faceRect != nullptr
                             && env->GetArrayLength(faceRect) >= 4;
    if (hasFaceRect) {
        const jsize length = std::min<jsize>(env->GetArrayLength(faceRect), 8);
        env->GetIntArrayRegion(faceRect, 0, length, face);
    }

    const auto start = std::chrono::steady_clock::now();
    const bool ok = cartoonStyleYuv(g_y.data(), g_u.data(), g_v.data(),
                                    width, height, rotation, mirrorH == JNI_TRUE,
                                    yRowStride, yPixelStride,
                                    uRowStride, uPixelStride,
                                    vRowStride, vPixelStride,
                                    static_cast<uint8_t *>(pixels),
                                    (int) info.width, (int) info.height, (int) info.stride,
                                    hasFaceRect ? face : nullptr);
    const auto cost = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - start).count();
    AndroidBitmap_unlockPixels(env, bitmap);
    if (!ok) {
        STYLE_LOGE("cartoon style failed");
        return -1;
    }
    return (jlong) cost;
}
