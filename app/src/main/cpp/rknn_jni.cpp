#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <errno.h>
#include <sched.h>
#include <unistd.h>

#include <vector>

#include "rknn_detector.h"

#define LOG_TAG "AiCameraRknn"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

RknnDetector *fromHandle(jlong handle) {
    return reinterpret_cast<RknnDetector *>(handle);
}

jfloatArray toFloatArray(JNIEnv *env, const std::vector<RknnDetection> &detections) {
    const int stride = 6;
    jfloatArray result = env->NewFloatArray((jsize) (1 + (int) detections.size() * stride));
    if (result == nullptr) {
        return nullptr;
    }
    std::vector<float> flat;
    flat.reserve(1 + detections.size() * stride);
    flat.push_back((float) detections.size());
    for (const auto &det : detections) {
        flat.push_back(det.x1);
        flat.push_back(det.y1);
        flat.push_back(det.x2);
        flat.push_back(det.y2);
        flat.push_back(det.score);
        flat.push_back((float) det.cls);
    }
    env->SetFloatArrayRegion(result, 0, (jsize) flat.size(), flat.data());
    return result;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_quectel_demo_RknnDetector_nativeInit(JNIEnv *env, jobject /*thiz*/, jbyteArray model) {
    if (model == nullptr) {
        return 0;
    }
    jsize size = env->GetArrayLength(model);
    std::vector<uint8_t> buffer((size_t) size);
    env->GetByteArrayRegion(model, 0, size, reinterpret_cast<jbyte *>(buffer.data()));

    auto *detector = new RknnDetector();
    if (!detector->init(buffer.data(), buffer.size())) {
        LOGE("rknn init failed, ret=%d, model size=%d", detector->lastError(), size);
        delete detector;
        return 0;
    }
    LOGI("rknn init ok, sdk=%s", detector->sdkVersion().c_str());
    return reinterpret_cast<jlong>(detector);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_quectel_demo_RknnDetector_nativeDetect(JNIEnv *env, jobject /*thiz*/, jlong handle,
                                                jobject bitmap, jfloat conf, jfloat nms) {
    RknnDetector *detector = fromHandle(handle);
    if (detector == nullptr || bitmap == nullptr) {
        return nullptr;
    }

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        LOGE("bitmap format unsupported: %d", info.format);
        return nullptr;
    }

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS ||
        pixels == nullptr) {
        LOGE("lock bitmap failed");
        return nullptr;
    }

    std::vector<RknnDetection> detections;
    bool ok = detector->detect(static_cast<const uint8_t *>(pixels), (int) info.width,
                               (int) info.height, &detections, conf, nms);
    AndroidBitmap_unlockPixels(env, bitmap);
    if (!ok) {
        LOGE("detect failed");
        return nullptr;
    }
    return toFloatArray(env, detections);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_quectel_demo_RknnDetector_nativeDetectYuv(
        JNIEnv *env, jobject /*thiz*/, jlong handle,
        jbyteArray y, jbyteArray u, jbyteArray v,
        jint width, jint height, jint rotation,
        jint yRowStride, jint yPixelStride,
        jint uRowStride, jint uPixelStride,
        jint vRowStride, jint vPixelStride,
        jfloat conf, jfloat nms) {
    RknnDetector *detector = fromHandle(handle);
    if (detector == nullptr || y == nullptr || u == nullptr || v == nullptr) {
        return nullptr;
    }

    jsize yLen = env->GetArrayLength(y);
    jsize uLen = env->GetArrayLength(u);
    jsize vLen = env->GetArrayLength(v);
    std::vector<uint8_t> yBuf((size_t) yLen);
    std::vector<uint8_t> uBuf((size_t) uLen);
    std::vector<uint8_t> vBuf((size_t) vLen);
    env->GetByteArrayRegion(y, 0, yLen, reinterpret_cast<jbyte *>(yBuf.data()));
    env->GetByteArrayRegion(u, 0, uLen, reinterpret_cast<jbyte *>(uBuf.data()));
    env->GetByteArrayRegion(v, 0, vLen, reinterpret_cast<jbyte *>(vBuf.data()));

    std::vector<RknnDetection> detections;
    bool ok = detector->detectYuv(yBuf.data(), uBuf.data(), vBuf.data(),
                                  width, height, rotation,
                                  yRowStride, yPixelStride,
                                  uRowStride, uPixelStride,
                                  vRowStride, vPixelStride,
                                  &detections, conf, nms);
    if (!ok) {
        LOGE("detectYuv failed");
        return nullptr;
    }
    return toFloatArray(env, detections);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_quectel_demo_RknnDetector_nativeVersion(JNIEnv *env, jobject /*thiz*/, jlong handle) {
    RknnDetector *detector = fromHandle(handle);
    if (detector == nullptr) {
        return env->NewStringUTF("");
    }
    return env->NewStringUTF(detector->sdkVersion().c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_quectel_demo_RknnDetector_nativeRelease(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    delete fromHandle(handle);
}

// 把当前线程绑到 big.LITTLE 的大核簇（只取最高频的 2 个核）。
// 相机取帧/推理线程默认会被调度到小核上，CPU 段会慢一倍多；另外绑的核不能太多，
// 否则单核利用率低，schedutil 会把频率压在 1GHz 左右。
extern "C" JNIEXPORT void JNICALL
Java_com_quectel_demo_RknnDetector_nativePinToBigCores(JNIEnv * /*env*/, jclass /*clazz*/) {
    cpu_set_t set;
    CPU_ZERO(&set);
    long cpuCount = sysconf(_SC_NPROCESSORS_CONF);
    if (cpuCount < 2) {
        return;
    }
    for (long cpu = cpuCount - 2; cpu < cpuCount; ++cpu) {
        CPU_SET((int) cpu, &set);
    }
    if (sched_setaffinity(0, sizeof(set), &set) != 0) {
        LOGE("sched_setaffinity failed: %d", errno);
    }
}
