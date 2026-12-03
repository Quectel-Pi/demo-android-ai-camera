#include <jni.h>

#include <vector>

#include "face_detector.h"

namespace {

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
Java_com_quectel_demo_FaceDetectorRknn_nativeInit(JNIEnv *env, jclass /*clazz*/,
                                                  jbyteArray model) {
    if (model == nullptr) {
        return 0;
    }
    const jsize len = env->GetArrayLength(model);
    std::vector<uint8_t> bytes((size_t) len);
    env->GetByteArrayRegion(model, 0, len, reinterpret_cast<jbyte *>(bytes.data()));
    auto *detector = new RknnFaceDetector();
    if (!detector->init(bytes.data(), bytes.size())) {
        delete detector;
        return 0;
    }
    return reinterpret_cast<jlong>(detector);
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_quectel_demo_FaceDetectorRknn_nativeDetect(
        JNIEnv *env, jclass /*clazz*/, jlong handle,
        jbyteArray y, jbyteArray u, jbyteArray v,
        jint width, jint height, jint rotation, jboolean mirror,
        jint yRowStride, jint yPixelStride,
        jint uRowStride, jint uPixelStride,
        jint vRowStride, jint vPixelStride,
        jfloat threshold) {
    auto *detector = reinterpret_cast<RknnFaceDetector *>(handle);
    if (detector == nullptr
            || !copyPlane(env, y, &g_y)
            || !copyPlane(env, u, &g_u)
            || !copyPlane(env, v, &g_v)) {
        return nullptr;
    }
    std::vector<FaceBox> faces;
    if (!detector->detectYuv(g_y.data(), g_u.data(), g_v.data(),
                             width, height, rotation, mirror == JNI_TRUE,
                             yRowStride, yPixelStride,
                             uRowStride, uPixelStride,
                             vRowStride, vPixelStride,
                             threshold, &faces)) {
        return nullptr;
    }
    // 每张脸 15 个 float：x1,y1,x2,y2,score, 5 个关键点 x/y
    const jsize size = (jsize) (faces.size() * 15);
    jfloatArray result = env->NewFloatArray(size);
    if (result == nullptr) {
        return nullptr;
    }
    std::vector<float> flat((size_t) size);
    for (size_t i = 0; i < faces.size(); ++i) {
        const FaceBox &face = faces[i];
        float *dst = flat.data() + i * 15;
        dst[0] = face.x1;
        dst[1] = face.y1;
        dst[2] = face.x2;
        dst[3] = face.y2;
        dst[4] = face.score;
        for (int j = 0; j < 10; ++j) {
            dst[5 + j] = face.landmarks[j];
        }
    }
    env->SetFloatArrayRegion(result, 0, size, flat.data());
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_quectel_demo_FaceDetectorRknn_nativeRelease(JNIEnv * /*env*/, jclass /*clazz*/,
                                                     jlong handle) {
    auto *detector = reinterpret_cast<RknnFaceDetector *>(handle);
    if (detector != nullptr) {
        detector->release();
        delete detector;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_quectel_demo_FaceDetectorRknn_nativeVersion(JNIEnv *env, jclass /*clazz*/,
                                                     jlong handle) {
    auto *detector = reinterpret_cast<RknnFaceDetector *>(handle);
    if (detector == nullptr) {
        return env->NewStringUTF("");
    }
    return env->NewStringUTF(detector->sdkVersion().c_str());
}
