#include "face_detector.h"

#include <android/log.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <vector>

#include "rknn_box_priors.h"

#define FACE_TAG "AiCamera-face"
#define FACE_LOGI(...) __android_log_print(ANDROID_LOG_INFO, FACE_TAG, __VA_ARGS__)
#define FACE_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, FACE_TAG, __VA_ARGS__)

namespace {

const int kModelSize = 320;
/** RetinaFace 的 anchors：三个 stride × 两个尺度，共 4200 个先验框 */
const int kNumPriors = 4200;
const float kVariance0 = 0.1f;
const float kVariance1 = 0.2f;

inline int clamp8(int v) {
    return v < 0 ? 0 : (v > 255 ? 255 : v);
}

// 显示坐标 -> 传感器坐标，与卡通滤镜的 mapSrc 保持一致
inline void mapSrc(int px, int py, int w, int h, int rot, int *sx, int *sy) {
    if (rot == 90) {
        *sx = w - 1 - py;
        *sy = px;
    } else if (rot == 180) {
        *sx = w - 1 - px;
        *sy = h - 1 - py;
    } else if (rot == 270) {
        *sx = py;
        *sy = h - 1 - px;
    } else {
        *sx = px;
        *sy = py;
    }
}

inline float overlap(float xmin0, float ymin0, float xmax0, float ymax0,
                     float xmin1, float ymin1, float xmax1, float ymax1) {
    const float w = std::max(0.f, std::min(xmax0, xmax1) - std::max(xmin0, xmin1));
    const float h = std::max(0.f, std::min(ymax0, ymax1) - std::max(ymin0, ymin1));
    const float inter = w * h;
    const float uni = (xmax0 - xmin0) * (ymax0 - ymin0)
                      + (xmax1 - xmin1) * (ymax1 - ymin1) - inter;
    return uni <= 0.f ? 0.f : inter / uni;
}

} // namespace

bool RknnFaceDetector::init(const uint8_t *model, size_t size) {
    if (model == nullptr || size == 0) {
        return false;
    }
    if (ctx_ != 0) {
        release();
    }
    const int ret = rknn_init(&ctx_, const_cast<uint8_t *>(model), (uint32_t) size, 0, nullptr);
    if (ret != 0) {
        FACE_LOGE("rknn_init failed: %d", ret);
        ctx_ = 0;
        return false;
    }

    rknn_input_output_num io_num{};
    if (rknn_query(ctx_, RKNN_QUERY_IN_OUT_NUM, &io_num, sizeof(io_num)) != 0
            || io_num.n_input != 1 || io_num.n_output < 3) {
        FACE_LOGE("unexpected io: in=%d out=%d", io_num.n_input, io_num.n_output);
        release();
        return false;
    }
    rknn_tensor_attr in_attr{};
    in_attr.index = 0;
    if (rknn_query(ctx_, RKNN_QUERY_INPUT_ATTR, &in_attr, sizeof(in_attr)) != 0) {
        release();
        return false;
    }
    if (in_attr.n_dims == 4) {
        if (in_attr.fmt == RKNN_TENSOR_NHWC) {
            input_h_ = (int) in_attr.dims[1];
            input_w_ = (int) in_attr.dims[2];
            input_c_ = (int) in_attr.dims[3];
        } else {
            input_c_ = (int) in_attr.dims[1];
            input_h_ = (int) in_attr.dims[2];
            input_w_ = (int) in_attr.dims[3];
        }
    }
    if (input_w_ <= 0 || input_h_ <= 0 || input_c_ != 3) {
        FACE_LOGE("unexpected input %dx%dx%d", input_w_, input_h_, input_c_);
        release();
        return false;
    }
    input_buf_.assign((size_t) input_w_ * input_h_ * 3, 0);
    FACE_LOGI("face detector ready %dx%dx%d", input_w_, input_h_, input_c_);
    return true;
}

void RknnFaceDetector::release() {
    if (ctx_ != 0) {
        rknn_destroy(ctx_);
        ctx_ = 0;
    }
    input_buf_.clear();
}

std::string RknnFaceDetector::sdkVersion() const {
    if (ctx_ == 0) {
        return "";
    }
    rknn_sdk_version version{};
    if (rknn_query(ctx_, RKNN_QUERY_SDK_VERSION, &version, sizeof(version)) != 0) {
        return "";
    }
    return std::string(version.api_version) + " / " + version.drv_version;
}

bool RknnFaceDetector::runModel() {
    rknn_input input{};
    input.index = 0;
    input.type = RKNN_TENSOR_UINT8;
    input.fmt = RKNN_TENSOR_NHWC;
    input.size = (uint32_t) input_buf_.size();
    input.buf = input_buf_.data();
    input.pass_through = 0;
    if (rknn_inputs_set(ctx_, 1, &input) != 0) {
        return false;
    }
    return rknn_run(ctx_, nullptr) == 0;
}

bool RknnFaceDetector::detectYuv(const uint8_t *y, const uint8_t *u, const uint8_t *v,
                                 int width, int height, int rotation, bool mirror,
                                 int y_row_stride, int y_pixel_stride,
                                 int u_row_stride, int u_pixel_stride,
                                 int v_row_stride, int v_pixel_stride,
                                 float conf_threshold,
                                 std::vector<FaceBox> *out) {
    if (ctx_ == 0 || out == nullptr) {
        return false;
    }
    out->clear();
    const bool swapped = rotation == 90 || rotation == 270;
    const int disp_w = swapped ? height : width;
    const int disp_h = swapped ? width : height;
    if (disp_w <= 0 || disp_h <= 0) {
        return false;
    }
    const int chroma_w = (width - 1) >> 1;
    const int chroma_h = (height - 1) >> 1;

    // 显示画面直接缩到 320x320（RetinaFace 训练就是整图缩放，不做 letterbox），
    // 先按旋转/镜像换到传感器坐标，再 2x2 平均色度转 RGB。
    uint8_t *dst = input_buf_.data();
    for (int my = 0; my < input_h_; ++my) {
        const int dy = std::min(disp_h - 1, my * disp_h / input_h_);
        for (int mx = 0; mx < input_w_; ++mx) {
            const int dx = std::min(disp_w - 1, mx * disp_w / input_w_);
            const int ux = mirror ? disp_w - 1 - dx : dx;
            int sx;
            int sy;
            mapSrc(ux, dy, width, height, rotation, &sx, &sy);
            const int yy = y[(size_t) sy * y_row_stride + (size_t) sx * y_pixel_stride];
            const int cx = std::min(sx >> 1, chroma_w);
            const int cy = std::min(sy >> 1, chroma_h);
            const int uu = u[(size_t) cy * u_row_stride + (size_t) cx * u_pixel_stride] - 128;
            const int vv = v[(size_t) cy * v_row_stride + (size_t) cx * v_pixel_stride] - 128;
            uint8_t *px = dst + ((size_t) my * input_w_ + mx) * 3;
            px[0] = (uint8_t) clamp8(yy + ((1436 * vv) >> 10));
            px[1] = (uint8_t) clamp8(yy - ((352 * uu + 731 * vv) >> 10));
            px[2] = (uint8_t) clamp8(yy + ((1814 * uu) >> 10));
        }
    }

    if (!runModel()) {
        return false;
    }

    rknn_output outputs[3]{};
    for (int i = 0; i < 3; ++i) {
        outputs[i].index = i;
        outputs[i].want_float = 1;
        outputs[i].is_prealloc = 0;
    }
    if (rknn_outputs_get(ctx_, 3, outputs, nullptr) != 0) {
        return false;
    }
    const float *loc = static_cast<const float *>(outputs[0].buf);
    const float *conf = static_cast<const float *>(outputs[1].buf);
    const float *landms = static_cast<const float *>(outputs[2].buf);
    const bool ok = postprocess(loc, conf, landms, conf_threshold, out);
    rknn_outputs_release(ctx_, 3, outputs);
    return ok;
}

bool RknnFaceDetector::postprocess(const float *loc, const float *conf,
                                   const float *landms, float conf_threshold,
                                   std::vector<FaceBox> *out) {
    std::vector<FaceBox> candidates;
    candidates.reserve(64);
    for (int i = 0; i < kNumPriors; ++i) {
        const float score = conf[i * 2 + 1];
        if (score <= conf_threshold) {
            continue;
        }
        const float *prior = BOX_PRIORS_320[i];
        const float w = std::exp(loc[i * 4 + 2] * kVariance1) * prior[2];
        const float h = std::exp(loc[i * 4 + 3] * kVariance1) * prior[3];
        const float cx = loc[i * 4 + 0] * kVariance0 * prior[2] + prior[0];
        const float cy = loc[i * 4 + 1] * kVariance0 * prior[3] + prior[1];
        FaceBox box{};
        // 先验框本身就是 0..1 归一化坐标，解码结果直接可用，不用再除以输入尺寸
        box.x1 = cx - w * 0.5f;
        box.y1 = cy - h * 0.5f;
        box.x2 = cx + w * 0.5f;
        box.y2 = cy + h * 0.5f;
        box.score = score;
        for (int j = 0; j < 5; ++j) {
            box.landmarks[j * 2] = landms[i * 10 + j * 2] * kVariance0 * prior[2] + prior[0];
            box.landmarks[j * 2 + 1] =
                    landms[i * 10 + j * 2 + 1] * kVariance0 * prior[3] + prior[1];
        }
        candidates.push_back(box);
    }
    if (candidates.empty()) {
        return true;
    }
    std::sort(candidates.begin(), candidates.end(),
              [](const FaceBox &a, const FaceBox &b) { return a.score > b.score; });

    // 贪心 NMS，同一个人脸的多个 anchor 只保留分数最高的
    std::vector<FaceBox> kept;
    for (const FaceBox &cand : candidates) {
        bool keep = true;
        for (const FaceBox &prev : kept) {
            if (overlap(cand.x1, cand.y1, cand.x2, cand.y2,
                        prev.x1, prev.y1, prev.x2, prev.y2) > 0.4f) {
                keep = false;
                break;
            }
        }
        if (keep) {
            kept.push_back(cand);
            if (kept.size() >= 8) {
                break;
            }
        }
    }
    for (FaceBox &box : kept) {
        box.x1 = std::max(0.f, std::min(1.f, box.x1));
        box.y1 = std::max(0.f, std::min(1.f, box.y1));
        box.x2 = std::max(0.f, std::min(1.f, box.x2));
        box.y2 = std::max(0.f, std::min(1.f, box.y2));
        for (int j = 0; j < 5; ++j) {
            box.landmarks[j * 2] = std::max(0.f, std::min(1.f, box.landmarks[j * 2]));
            box.landmarks[j * 2 + 1] = std::max(0.f, std::min(1.f, box.landmarks[j * 2 + 1]));
        }
    }
    *out = std::move(kept);
    return true;
}
