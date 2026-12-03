#include "rknn_detector.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <set>

#include <android/log.h>

#define TIMING_TAG "AiCamera-npu"
#define TIMING_LOGI(...) __android_log_print(ANDROID_LOG_INFO, TIMING_TAG, __VA_ARGS__)

namespace {

const int kDefaultClassNum = 80;
const int kMaxDetections = 64;

// YOLOv5 anchor sets, same as the RKNN yolov5 demo.
const int kAnchors[3][6] = {
        {10, 13, 16, 30, 33, 23},
        {30, 61, 62, 45, 59, 119},
        {116, 90, 156, 198, 373, 326},
};
const int kStrides[3] = {8, 16, 32};

inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline int clamp8(int v) {
    return v < 0 ? 0 : (v > 255 ? 255 : v);
}

inline void writeRgb(uint8_t *p, int yy, int uu, int vv) {
    p[0] = (uint8_t) clamp8(yy + ((1436 * vv) >> 10));
    p[1] = (uint8_t) clamp8(yy - ((352 * uu + 731 * vv) >> 10));
    p[2] = (uint8_t) clamp8(yy + ((1814 * uu) >> 10));
}

inline float iou(float ax1, float ay1, float ax2, float ay2,
                 float bx1, float by1, float bx2, float by2) {
    float w = std::max(0.f, std::min(ax2, bx2) - std::max(ax1, bx1) + 1.f);
    float h = std::max(0.f, std::min(ay2, by2) - std::max(ay1, by1) + 1.f);
    float inter = w * h;
    float area_a = (ax2 - ax1 + 1.f) * (ay2 - ay1 + 1.f);
    float area_b = (bx2 - bx1 + 1.f) * (by2 - by1 + 1.f);
    float uni = area_a + area_b - inter;
    return uni <= 0.f ? 0.f : inter / uni;
}

// 小框被大框包住的占比，用来去掉同一目标重复框（大框套小框时 IoU 可能不高）
inline float containment(float ax1, float ay1, float ax2, float ay2,
                         float bx1, float by1, float bx2, float by2) {
    float w = std::max(0.f, std::min(ax2, bx2) - std::max(ax1, bx1) + 1.f);
    float h = std::max(0.f, std::min(ay2, by2) - std::max(ay1, by1) + 1.f);
    float inter = w * h;
    float area_a = (ax2 - ax1 + 1.f) * (ay2 - ay1 + 1.f);
    float area_b = (bx2 - bx1 + 1.f) * (by2 - by1 + 1.f);
    float smaller = std::min(area_a, area_b);
    return smaller <= 0.f ? 0.f : inter / smaller;
}

// Bilinear resize from ARGB8888 source rect to packed RGB888 region.
void resizeArgbToRgb(const uint8_t *src, int src_stride,
                     float rect_x, float rect_y, float rect_w, float rect_h,
                     float max_x, float max_y,
                     uint8_t *dst, int dst_stride, int dst_x, int dst_y,
                     int dst_w, int dst_h) {
    const float scale_x = rect_w / (float) dst_w;
    const float scale_y = rect_h / (float) dst_h;
    for (int y = 0; y < dst_h; ++y) {
        float fy = rect_y + (y + 0.5f) * scale_y - 0.5f;
        fy = clampf(fy, 0.f, max_y);
        int y0 = (int) fy;
        int y1 = std::min(y0 + 1, (int) max_y);
        float wy = fy - (float) y0;
        uint8_t *dst_row = dst + (size_t) (dst_y + y) * dst_stride + (size_t) dst_x * 3;
        for (int x = 0; x < dst_w; ++x) {
            float fx = rect_x + (x + 0.5f) * scale_x - 0.5f;
            fx = clampf(fx, 0.f, max_x);
            int x0 = (int) fx;
            int x1 = std::min(x0 + 1, (int) max_x);
            float wx = fx - (float) x0;

            const uint8_t *p00 = src + (size_t) y0 * src_stride + (size_t) x0 * 4;
            const uint8_t *p01 = src + (size_t) y0 * src_stride + (size_t) x1 * 4;
            const uint8_t *p10 = src + (size_t) y1 * src_stride + (size_t) x0 * 4;
            const uint8_t *p11 = src + (size_t) y1 * src_stride + (size_t) x1 * 4;

            for (int c = 0; c < 3; ++c) {
                float top = p00[c] * (1.f - wx) + p01[c] * wx;
                float bottom = p10[c] * (1.f - wx) + p11[c] * wx;
                dst_row[x * 3 + c] = (uint8_t) (top * (1.f - wy) + bottom * wy + 0.5f);
            }
        }
    }
}

// 显示坐标 -> 传感器坐标；ROT 在编译期确定，避免每像素走一次 switch。
template <int ROT>
inline void mapSrc(int px, int py, int w, int h, int *sx, int *sy) {
    if (ROT == 90) {
        *sx = w - 1 - py;
        *sy = px;
    } else if (ROT == 180) {
        *sx = w - 1 - px;
        *sy = h - 1 - py;
    } else if (ROT == 270) {
        *sx = py;
        *sy = h - 1 - px;
    } else {
        *sx = px;
        *sy = py;
    }
}

/**
 * YUV_420_888 -> RGB888，等比缩放并居中填到模型输入里。
 * 每列/每行的采样位置与权重先算好，内层循环只剩整数运算；源平面与目标缓冲区
 * 用 restrict 声明互不重叠，编译器才能重排指令。
 */
template <int ROT>
void convertYuvLetterbox(const uint8_t *__restrict y, const uint8_t *__restrict u,
                         const uint8_t *__restrict v,
                         int width, int height,
                         int y_rs, int y_ps, int u_rs, int u_ps, int v_rs, int v_ps,
                         float rect_x, float rect_y, float step_x, float step_y,
                         int disp_w, int disp_h,
                         int active_w, int active_h, int pad_x, int pad_y,
                         uint8_t *__restrict dst, int dst_stride) {
    struct Col {
        int x0;
        int x1;
        int w;  // 0..256 定点权重
    };
    std::vector<Col> cols((size_t) active_w);
    for (int dx = 0; dx < active_w; ++dx) {
        float fx = clampf(rect_x + (dx + 0.5f) * step_x - 0.5f, 0.f, (float) (disp_w - 1));
        int x0 = (int) fx;
        int x1 = std::min(x0 + 1, disp_w - 1);
        cols[dx] = {x0, x1, (int) std::lround((fx - (float) x0) * 256.f)};
    }

    for (int dy = 0; dy < active_h; ++dy) {
        float fy = clampf(rect_y + (dy + 0.5f) * step_y - 0.5f, 0.f, (float) (disp_h - 1));
        int y0 = (int) fy;
        int y1 = std::min(y0 + 1, disp_h - 1);
        int wy = (int) std::lround((fy - (float) y0) * 256.f);
        int wy1 = 256 - wy;

        uint8_t *dst_row = dst + (size_t) (dy + pad_y) * dst_stride + (size_t) pad_x * 3;
        for (int dx = 0; dx < active_w; ++dx) {
            const Col &col = cols[dx];
            int sx00, sy00, sx10, sy10, sx01, sy01, sx11, sy11;
            mapSrc<ROT>(col.x0, y0, width, height, &sx00, &sy00);
            mapSrc<ROT>(col.x1, y0, width, height, &sx10, &sy10);
            mapSrc<ROT>(col.x0, y1, width, height, &sx01, &sy01);
            mapSrc<ROT>(col.x1, y1, width, height, &sx11, &sy11);

            const int wx = col.w;
            const int wx1 = 256 - wx;
            int top = y[(size_t) sy00 * y_rs + (size_t) sx00 * y_ps] * wx1 +
                      y[(size_t) sy10 * y_rs + (size_t) sx10 * y_ps] * wx;
            int bottom = y[(size_t) sy01 * y_rs + (size_t) sx01 * y_ps] * wx1 +
                         y[(size_t) sy11 * y_rs + (size_t) sx11 * y_ps] * wx;
            int yy = (top * wy1 + bottom * wy + 32768) >> 16;

            // 色度用最近邻：UV 分辨率只有一半，插值收益很低
            int uu = (int) u[(size_t) (sy00 >> 1) * u_rs + (size_t) (sx00 >> 1) * u_ps] - 128;
            int vv = (int) v[(size_t) (sy00 >> 1) * v_rs + (size_t) (sx00 >> 1) * v_ps] - 128;

            uint8_t *p = dst_row + (size_t) dx * 3;
            writeRgb(p, yy, uu, vv);
        }
    }
}

/**
 * 常见情形（不旋转、无偏移、正好 2 倍下采样）走 2x2 均值：结果与双线性完全一致
 * （权重都是 0.5、0.5），但内层循环只剩加减和移位。
 */
void convertYuvBox2(const uint8_t *__restrict y, const uint8_t *__restrict u,
                    const uint8_t *__restrict v,
                    int y_rs, int u_rs, int v_rs, int u_ps, int v_ps,
                    int active_w, int active_h, int pad_x, int pad_y,
                    uint8_t *__restrict dst, int dst_stride) {
    for (int dy = 0; dy < active_h; ++dy) {
        const uint8_t *r0 = y + (size_t) (dy * 2) * y_rs;
        const uint8_t *r1 = r0 + y_rs;
        const uint8_t *ur = u + (size_t) dy * u_rs;
        const uint8_t *vr = v + (size_t) dy * v_rs;
        uint8_t *drow = dst + (size_t) (dy + pad_y) * dst_stride + (size_t) pad_x * 3;
        for (int dx = 0; dx < active_w; ++dx) {
            const int x0 = dx * 2;
            int yy = (r0[x0] + r0[x0 + 1] + r1[x0] + r1[x0 + 1] + 2) >> 2;
            writeRgb(drow + (size_t) dx * 3, yy,
                     (int) ur[(size_t) dx * u_ps] - 128,
                     (int) vr[(size_t) dx * v_ps] - 128);
        }
    }
}

} // namespace

RknnDetector::RknnDetector()
        : ctx_(0), input_w_(640), input_h_(640), input_c_(3), class_num_(kDefaultClassNum) {}

RknnDetector::~RknnDetector() {
    release();
}

bool RknnDetector::init(const uint8_t *model, size_t size) {
    release();
    if (model == nullptr || size == 0) {
        return false;
    }
    model_.assign(model, model + size);

    int ret = rknn_init(&ctx_, model_.data(), (uint32_t) model_.size(), 0, nullptr);
    if (ret != 0) {
        last_error_ = ret;
        ctx_ = 0;
        return false;
    }
    if (!queryTensors()) {
        last_error_ = -1000;
        return false;
    }
    return true;
}

bool RknnDetector::queryTensors() {
    rknn_input_output_num io_num{};
    if (rknn_query(ctx_, RKNN_QUERY_IN_OUT_NUM, &io_num, sizeof(io_num)) != 0) {
        return false;
    }
    if (io_num.n_input != 1 || io_num.n_output < 1) {
        return false;
    }

    rknn_tensor_attr in_attr{};
    in_attr.index = 0;
    if (rknn_query(ctx_, RKNN_QUERY_INPUT_ATTR, &in_attr, sizeof(in_attr)) != 0) {
        return false;
    }
    if (in_attr.fmt == RKNN_TENSOR_NHWC && in_attr.n_dims == 4) {
        input_h_ = (int) in_attr.dims[1];
        input_w_ = (int) in_attr.dims[2];
        input_c_ = (int) in_attr.dims[3];
    } else if (in_attr.n_dims == 4) {
        input_c_ = (int) in_attr.dims[1];
        input_h_ = (int) in_attr.dims[2];
        input_w_ = (int) in_attr.dims[3];
    }
    input_buf_.assign((size_t) input_w_ * input_h_ * input_c_, 0);
    TIMING_LOGI("input attr type=%d fmt=%d dims=%d,%d,%d,%d zp=%d scale=%f",
                (int) in_attr.type, (int) in_attr.fmt, (int) in_attr.dims[0],
                (int) in_attr.dims[1], (int) in_attr.dims[2], (int) in_attr.dims[3],
                (int) in_attr.zp, in_attr.scale);

    if (io_num.n_output == 2) {
        // YOLOv8 拆分版：boxes [1,4,num] + scores [1,classes,num]。
        // 只拆开量化才能保住 sigmoid 分数的分辨率，否则坐标会把它压成 0。
        outputs_.clear();
        int box_index = -1;
        int cls_index = -1;
        int cls_channels = 0;
        int num = 0;
        for (uint32_t i = 0; i < 2; ++i) {
            rknn_tensor_attr attr{};
            attr.index = i;
            if (rknn_query(ctx_, RKNN_QUERY_OUTPUT_ATTR, &attr, sizeof(attr)) != 0) {
                return false;
            }
            const int last = attr.n_dims >= 2 ? (int) attr.dims[attr.n_dims - 1] : 0;
            const int channels = attr.n_dims >= 2 ? (int) attr.dims[1] : 0;
            if (channels <= 0 || last < 100) {
                return false;
            }
            if (channels == 4) {
                box_index = (int) i;
            } else {
                cls_index = (int) i;
                cls_channels = channels;
            }
            num = last;
            OutputTensor tensor{};
            tensor.grid = 0;
            tensor.stride = 0;
            tensor.channels = channels;
            tensor.scale = attr.scale;
            tensor.zp = attr.zp;
            tensor.is_float = attr.type == RKNN_TENSOR_FLOAT32;
            tensor.nbytes = (size_t) attr.n_elems * (tensor.is_float ? 4 : 1);
            tensor.buf.resize(tensor.nbytes);
            outputs_.push_back(std::move(tensor));
        }
        if (box_index < 0 || cls_index < 0 || cls_channels < 1) {
            return false;
        }
        v8_layout_ = true;
        v8_split_ = true;
        v8_box_index_ = box_index;
        v8_cls_index_ = cls_index;
        v8_num_ = num;
        class_num_ = cls_channels;
        TIMING_LOGI("model v8-split classes=%d num=%d input=%dx%d", class_num_, v8_num_,
                    input_w_, input_h_);
        return true;
    }

    if (io_num.n_output == 1) {
        // YOLOv8: 单输出 [1, 4+classes, num]，也兼容 [1, num, 4+classes]
        rknn_tensor_attr attr{};
        attr.index = 0;
        if (rknn_query(ctx_, RKNN_QUERY_OUTPUT_ATTR, &attr, sizeof(attr)) != 0) {
            return false;
        }
        const int last = attr.n_dims >= 2 ? (int) attr.dims[attr.n_dims - 1] : 0;
        const int second = attr.n_dims >= 2 ? (int) attr.dims[1] : 0;
        TIMING_LOGI("v8 output attr n_dims=%d dims=%d,%d,%d,%d elems=%d fmt=%d type=%d",
                    (int) attr.n_dims, (int) attr.dims[0], (int) attr.dims[1],
                    (int) attr.dims[2], (int) attr.dims[3], (int) attr.n_elems,
                    (int) attr.fmt, (int) attr.type);
        bool channel_last;
        if (last >= 5 && last <= 128 && second > 128) {
            channel_last = true;
        } else if (second >= 5 && second <= 128) {
            channel_last = false;
        } else {
            return false;
        }
        const int channels = channel_last ? last : second;
        const int num = (int) (attr.n_elems / (size_t) channels);
        if (num <= 0) {
            return false;
        }
        outputs_.clear();
        OutputTensor tensor{};
        tensor.grid = 0;
        tensor.stride = 0;
        tensor.scale = attr.scale;
        tensor.zp = attr.zp;
        tensor.is_float = attr.type == RKNN_TENSOR_FLOAT32;
        tensor.nbytes = (size_t) attr.n_elems * (tensor.is_float ? 4 : 1);
        tensor.buf.resize(tensor.nbytes);
        outputs_.push_back(std::move(tensor));
        v8_layout_ = true;
        v8_channel_last_ = channel_last;
        v8_num_ = num;
        class_num_ = channels - 4;
        TIMING_LOGI("model v8 classes=%d num=%d input=%dx%d", class_num_, v8_num_,
                    input_w_, input_h_);
        return true;
    }

    outputs_.clear();
    int detected_classes = -1;
    for (uint32_t i = 0; i < io_num.n_output; ++i) {
        rknn_tensor_attr attr{};
        attr.index = i;
        if (rknn_query(ctx_, RKNN_QUERY_OUTPUT_ATTR, &attr, sizeof(attr)) != 0) {
            return false;
        }
        // 输出固定为 [1, 3*(5+classes), grid, grid]；grid = 输入边长 / stride
        int grid = 0;
        int channels = 0;
        for (int stride : kStrides) {
            if (input_w_ % stride != 0) {
                continue;
            }
            const int g = input_w_ / stride;
            if (g <= 0) {
                continue;
            }
            const size_t denom = (size_t) 3 * g * g;
            if (attr.n_elems % denom != 0) {
                continue;
            }
            const int ch = (int) (attr.n_elems / denom);
            if (ch < 6) {
                continue;
            }
            grid = g;
            channels = ch;
            break;
        }
        if (grid == 0) {
            return false;
        }
        // 三个尺度的类别数必须一致
        const int classes = channels - 5;
        if (detected_classes < 0) {
            detected_classes = classes;
        } else if (detected_classes != classes) {
            return false;
        }
        OutputTensor tensor{};
        tensor.grid = grid;
        tensor.stride = input_w_ / grid;
        tensor.scale = attr.scale;
        tensor.zp = attr.zp;
        tensor.is_float = attr.type == RKNN_TENSOR_FLOAT32;
        int anchor_index = tensor.stride == 8 ? 0 : (tensor.stride == 16 ? 1 : 2);
        tensor.anchors.assign(kAnchors[anchor_index], kAnchors[anchor_index] + 6);
        tensor.nbytes = (size_t) attr.n_elems * (tensor.is_float ? 4 : 1);
        tensor.buf.resize(tensor.nbytes);
        outputs_.push_back(std::move(tensor));
    }
    class_num_ = detected_classes > 0 ? detected_classes : kDefaultClassNum;
    TIMING_LOGI("model classes=%d input=%dx%d outputs=%zu",
                class_num_, input_w_, input_h_, outputs_.size());
    return true;
}

bool RknnDetector::detect(const uint8_t *argb, int width, int height,
                          std::vector<RknnDetection> *out, float conf_threshold,
                          float nms_threshold) {
    if (ctx_ == 0 || argb == nullptr || out == nullptr || width <= 0 || height <= 0) {
        return false;
    }
    out->clear();

    // 单图没有帧率压力：全景 + 中心 1:1 各检一遍再合并，补小目标漏检
    auto runRect = [&](float rx, float ry, float rw, float rh,
                       std::vector<RknnDetection> *dst) -> bool {
        const float scale = std::min((float) input_w_ / rw, (float) input_h_ / rh);
        const int active_w = std::max(1, (int) std::lround(rw * scale));
        const int active_h = std::max(1, (int) std::lround(rh * scale));
        const int pad_x = (input_w_ - active_w) / 2;
        const int pad_y = (input_h_ - active_h) / 2;
        const float step_x = rw / (float) active_w;
        const float step_y = rh / (float) active_h;

        std::memset(input_buf_.data(), 114, input_buf_.size());
        resizeArgbToRgb(argb, width * 4, rx, ry, rw, rh,
                        (float) (width - 1), (float) (height - 1),
                        input_buf_.data(), input_w_ * 3, pad_x, pad_y, active_w, active_h);

        std::vector<rknn_output> raw(outputs_.size());
        if (!runModel(&raw)) {
            return false;
        }
        return postprocess(raw, step_x, step_y,
                           (float) pad_x - rx / step_x,
                           (float) pad_y - ry / step_y,
                           width, height, dst, conf_threshold, nms_threshold);
    };

    if (!runRect(0.f, 0.f, (float) width, (float) height, out)) {
        return false;
    }

    const int side = std::min(width, height);
    if (side > 0 && side < std::max(width, height)) {
        std::vector<RknnDetection> center;
        if (runRect((width - side) * 0.5f, (height - side) * 0.5f,
                    (float) side, (float) side, &center)) {
            for (const auto &det : center) {
                bool duplicated = false;
                for (const auto &kept : *out) {
                    if (kept.cls == det.cls &&
                        (iou(kept.x1, kept.y1, kept.x2, kept.y2,
                             det.x1, det.y1, det.x2, det.y2) > 0.3f ||
                         containment(kept.x1, kept.y1, kept.x2, kept.y2,
                                     det.x1, det.y1, det.x2, det.y2) > 0.8f)) {
                        duplicated = true;
                        break;
                    }
                }
                if (!duplicated) {
                    out->push_back(det);
                }
            }
        }
    }
    return true;
}

bool RknnDetector::detectYuv(const uint8_t *y, const uint8_t *u, const uint8_t *v,
                             int width, int height, int rotation,
                             int y_row_stride, int y_pixel_stride,
                             int u_row_stride, int u_pixel_stride,
                             int v_row_stride, int v_pixel_stride,
                             std::vector<RknnDetection> *out, float conf_threshold,
                             float nms_threshold) {
    if (ctx_ == 0 || y == nullptr || u == nullptr || v == nullptr || out == nullptr ||
        width <= 0 || height <= 0) {
        return false;
    }
    out->clear();

    const bool swapped = rotation == 90 || rotation == 270;
    const int disp_w = swapped ? height : width;
    const int disp_h = swapped ? width : height;

    // 实时链路只跑全景一路，保证帧率；小目标补充检测放在单图分析里做
    return runYuvPass(y, u, v, width, height, rotation,
                      y_row_stride, y_pixel_stride, u_row_stride, u_pixel_stride,
                      v_row_stride, v_pixel_stride,
                      0.f, 0.f, (float) disp_w, (float) disp_h, disp_w, disp_h,
                      out, conf_threshold, nms_threshold);
}

bool RknnDetector::runYuvPass(const uint8_t *y, const uint8_t *u, const uint8_t *v,
                              int width, int height, int rotation,
                              int y_row_stride, int y_pixel_stride,
                              int u_row_stride, int u_pixel_stride,
                              int v_row_stride, int v_pixel_stride,
                              float rect_x, float rect_y, float rect_w, float rect_h,
                              int disp_w, int disp_h,
                              std::vector<RknnDetection> *out, float conf_threshold,
                              float nms_threshold) {
    // letterbox：把显示空间的矩形区域等比缩放到模型输入，空白填 114 灰
    const float scale = std::min((float) input_w_ / rect_w, (float) input_h_ / rect_h);
    const int active_w = std::max(1, (int) std::lround(rect_w * scale));
    const int active_h = std::max(1, (int) std::lround(rect_h * scale));
    const int pad_x = (input_w_ - active_w) / 2;
    const int pad_y = (input_h_ - active_h) / 2;
    const float step_x = rect_w / (float) active_w;
    const float step_y = rect_h / (float) active_h;

    using Clock = std::chrono::steady_clock;
    auto t0 = Clock::now();
    auto ms = [](Clock::time_point a, Clock::time_point b) {
        return std::chrono::duration<double, std::milli>(b - a).count();
    };

    uint8_t *dst = input_buf_.data();
    const int dst_stride = input_w_ * 3;
    // 只清 letterbox 上下/左右的空白带，省掉整块 1.2MB 的清零
    if (pad_y > 0) {
        std::memset(dst, 114, (size_t) pad_y * dst_stride);
        std::memset(dst + (size_t) (pad_y + active_h) * dst_stride, 114,
                    (size_t) (input_h_ - pad_y - active_h) * dst_stride);
    }
    if (pad_x > 0) {
        const int tail = input_w_ - pad_x - active_w;
        for (int dy = 0; dy < active_h; ++dy) {
            uint8_t *row = dst + (size_t) (dy + pad_y) * dst_stride;
            std::memset(row, 114, (size_t) pad_x * 3);
            if (tail > 0) {
                std::memset(row + (size_t) (pad_x + active_w) * 3, 114,
                            (size_t) tail * 3);
            }
        }
    }
    const bool box2 = rotation == 0 && rect_x == 0.f && rect_y == 0.f &&
                      y_pixel_stride == 1 && u_pixel_stride == v_pixel_stride &&
                      std::fabs(step_x - 2.f) < 1e-4f && std::fabs(step_y - 2.f) < 1e-4f;
    if (box2) {
        convertYuvBox2(y, u, v, y_row_stride, u_row_stride, v_row_stride,
                       u_pixel_stride, v_pixel_stride,
                       active_w, active_h, pad_x, pad_y, dst, dst_stride);
        std::vector<rknn_output> fast_raw(outputs_.size());
        auto tf0 = Clock::now();
        if (!runModel(&fast_raw)) {
            return false;
        }
        auto tf1 = Clock::now();
        bool fast_ok = postprocess(fast_raw, step_x, step_y,
                                   (float) pad_x - rect_x / step_x,
                                   (float) pad_y - rect_y / step_y,
                                   disp_w, disp_h, out, conf_threshold, nms_threshold);
        auto tf2 = Clock::now();
        static int fast_frames = 0;
        static double fast_acc[3] = {0, 0, 0};
        fast_acc[0] += ms(t0, tf0);
        fast_acc[1] += ms(tf0, tf1);
        fast_acc[2] += ms(tf1, tf2);
        if (++fast_frames >= 30) {
            TIMING_LOGI("box2 src=%dx%d active=%dx%d convert=%.1fms model=%.1fms post=%.1fms",
                        width, height, active_w, active_h, fast_acc[0] / fast_frames,
                        fast_acc[1] / fast_frames, fast_acc[2] / fast_frames);
            fast_frames = 0;
            fast_acc[0] = fast_acc[1] = fast_acc[2] = 0;
        }
        return fast_ok;
    }
    switch (rotation) {
        case 90:
            convertYuvLetterbox<90>(y, u, v, width, height,
                                    y_row_stride, y_pixel_stride,
                                    u_row_stride, u_pixel_stride,
                                    v_row_stride, v_pixel_stride,
                                    rect_x, rect_y, step_x, step_y, disp_w, disp_h,
                                    active_w, active_h, pad_x, pad_y, dst, dst_stride);
            break;
        case 180:
            convertYuvLetterbox<180>(y, u, v, width, height,
                                     y_row_stride, y_pixel_stride,
                                     u_row_stride, u_pixel_stride,
                                     v_row_stride, v_pixel_stride,
                                     rect_x, rect_y, step_x, step_y, disp_w, disp_h,
                                     active_w, active_h, pad_x, pad_y, dst, dst_stride);
            break;
        case 270:
            convertYuvLetterbox<270>(y, u, v, width, height,
                                     y_row_stride, y_pixel_stride,
                                     u_row_stride, u_pixel_stride,
                                     v_row_stride, v_pixel_stride,
                                     rect_x, rect_y, step_x, step_y, disp_w, disp_h,
                                     active_w, active_h, pad_x, pad_y, dst, dst_stride);
            break;
        default:
            convertYuvLetterbox<0>(y, u, v, width, height,
                                   y_row_stride, y_pixel_stride,
                                   u_row_stride, u_pixel_stride,
                                   v_row_stride, v_pixel_stride,
                                   rect_x, rect_y, step_x, step_y, disp_w, disp_h,
                                   active_w, active_h, pad_x, pad_y, dst, dst_stride);
            break;
    }

    std::vector<rknn_output> raw(outputs_.size());
    auto t1 = Clock::now();
    if (!runModel(&raw)) {
        return false;
    }
    auto t2 = Clock::now();
    bool ok = postprocess(raw, step_x, step_y,
                          (float) pad_x - rect_x / step_x,
                          (float) pad_y - rect_y / step_y,
                          disp_w, disp_h, out, conf_threshold, nms_threshold);
    auto t3 = Clock::now();

    // 每 30 帧打一次分段耗时，用来判断该优化哪一段
    static int frames = 0;
    static double acc_convert = 0, acc_model = 0, acc_post = 0;
    acc_convert += ms(t0, t1);
    acc_model += ms(t1, t2);
    acc_post += ms(t2, t3);
    if (++frames >= 30) {
        TIMING_LOGI("src=%dx%d rot=%d active=%dx%d convert=%.1fms model=%.1fms post=%.1fms",
                    width, height, rotation, active_w, active_h,
                    acc_convert / frames, acc_model / frames, acc_post / frames);
        frames = 0;
        acc_convert = acc_model = acc_post = 0;
    }
    return ok;
}

bool RknnDetector::runModel(std::vector<rknn_output> *raw) {
    using Clock = std::chrono::steady_clock;
    auto t0 = Clock::now();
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
    auto t1 = Clock::now();
    if (rknn_run(ctx_, nullptr) != 0) {
        return false;
    }
    auto t2 = Clock::now();
    for (size_t i = 0; i < raw->size(); ++i) {
        rknn_output &output = (*raw)[i];
        output = {};
        output.index = (uint32_t) i;
        output.want_float = 0;
        output.is_prealloc = 1;
        output.buf = outputs_[i].buf.data();
        output.size = (uint32_t) outputs_[i].nbytes;
    }
    if (rknn_outputs_get(ctx_, (uint32_t) raw->size(), raw->data(), nullptr) != 0) {
        return false;
    }
    auto t3 = Clock::now();

    static int frames = 0;
    static double acc[3] = {0, 0, 0};
    auto ms = [](Clock::time_point a, Clock::time_point b) {
        return std::chrono::duration<double, std::milli>(b - a).count();
    };
    acc[0] += ms(t0, t1);
    acc[1] += ms(t1, t2);
    acc[2] += ms(t2, t3);
    if (++frames >= 60) {
        TIMING_LOGI("model set=%.1fms run=%.1fms get=%.1fms",
                    acc[0] / frames, acc[1] / frames, acc[2] / frames);
        frames = 0;
        acc[0] = acc[1] = acc[2] = 0;
    }
    return true;
}

bool RknnDetector::postprocess(std::vector<rknn_output> &raw,
                               float map_scale_x, float map_scale_y,
                               float offset_x, float offset_y,
                               int src_w, int src_h,
                               std::vector<RknnDetection> *out,
                               float conf_threshold, float nms_threshold) {
    std::vector<float> boxes;
    std::vector<float> scores;
    std::vector<int> classes;

    if (v8_split_) {
        // 拆分输出：boxes [4,num] + scores [classes,num]，各自反量化
        const int num = v8_num_;
        const int nc = class_num_;
        auto toFloat = [](const OutputTensor &t, const rknn_output &src, float *dst, int count) {
            if (t.is_float) {
                const float *s = (const float *) src.buf;
                for (int i = 0; i < count; ++i) {
                    dst[i] = s[i];
                }
            } else {
                const int8_t *s = (const int8_t *) src.buf;
                const float scale = t.scale;
                const float zp = (float) t.zp;
                for (int i = 0; i < count; ++i) {
                    dst[i] = ((float) s[i] - zp) * scale;
                }
            }
        };
        v8_box_buf_.resize((size_t) num * 4);
        v8_score_buf_.resize((size_t) num * nc);
        toFloat(outputs_[v8_box_index_], raw[v8_box_index_], v8_box_buf_.data(), num * 4);
        toFloat(outputs_[v8_cls_index_], raw[v8_cls_index_], v8_score_buf_.data(), num * nc);

        const float *bm = v8_box_buf_.data();
        const float *sm = v8_score_buf_.data();
        for (int i = 0; i < num; ++i) {
            float max_score = sm[i];
            int max_class = 0;
            for (int c = 1; c < nc; ++c) {
                const float score = sm[(size_t) c * num + i];
                if (score > max_score) {
                    max_score = score;
                    max_class = c;
                }
            }
            if (max_score < conf_threshold) {
                continue;
            }
            const float bw = bm[(size_t) 2 * num + i];
            const float bh = bm[(size_t) 3 * num + i];
            boxes.push_back(bm[i] - bw * 0.5f);
            boxes.push_back(bm[(size_t) num + i] - bh * 0.5f);
            boxes.push_back(bw);
            boxes.push_back(bh);
            scores.push_back(max_score);
            classes.push_back(max_class);
        }
    } else if (v8_layout_) {
        // YOLOv8: cx,cy,w,h + 类别分数，坐标已是模型输入像素（letterbox 后）
        const OutputTensor &tensor = outputs_[0];
        auto decodeWith = [&](auto valueAt) {
            auto at = [&](int i, int c) {
                return v8_channel_last_ ? valueAt((size_t) i * (class_num_ + 4) + (size_t) c)
                                        : valueAt((size_t) c * v8_num_ + (size_t) i);
            };
            for (int i = 0; i < v8_num_; ++i) {
                float max_score = at(i, 4);
                int max_class = 0;
                for (int c = 1; c < class_num_; ++c) {
                    const float score = at(i, 4 + c);
                    if (score > max_score) {
                        max_score = score;
                        max_class = c;
                    }
                }
                if (max_score < conf_threshold) {
                    continue;
                }
                const float bw = at(i, 2);
                const float bh = at(i, 3);
                boxes.push_back(at(i, 0) - bw * 0.5f);
                boxes.push_back(at(i, 1) - bh * 0.5f);
                boxes.push_back(bw);
                boxes.push_back(bh);
                scores.push_back(max_score);
                classes.push_back(max_class);
            }
        };
        if (tensor.is_float) {
            const float *data = (const float *) raw[0].buf;
            decodeWith([data](size_t idx) { return data[idx]; });
        } else {
            const int8_t *data = (const int8_t *) raw[0].buf;
            const float scale8 = tensor.scale;
            const float zp8 = (float) tensor.zp;
            decodeWith([data, scale8, zp8](size_t idx) {
                return ((float) data[idx] - zp8) * scale8;
            });
        }
    } else {
    const int prop_box = 5 + class_num_;

    for (size_t t = 0; t < outputs_.size(); ++t) {
        const OutputTensor &tensor = outputs_[t];
        const int grid = tensor.grid;
        const int grid_len = grid * grid;

        // 同一个解码流程，int8 量化模型和 fp16/float 模型都能用
        auto decodeWith = [&](auto valueAt) {
            for (int a = 0; a < 3; ++a) {
                const size_t base = (size_t) prop_box * a * grid_len;
                for (int i = 0; i < grid; ++i) {
                    for (int j = 0; j < grid; ++j) {
                        const size_t offset = (size_t) i * grid + j;
                        float confidence = valueAt(base + 4 * grid_len + offset);
                        if (confidence < conf_threshold) {
                            continue;
                        }
                        float bx = valueAt(base + offset) * 2.f - 0.5f;
                        float by = valueAt(base + grid_len + offset) * 2.f - 0.5f;
                        float bw = valueAt(base + 2 * grid_len + offset) * 2.f;
                        float bh = valueAt(base + 3 * grid_len + offset) * 2.f;
                        bx = (bx + (float) j) * (float) tensor.stride;
                        by = (by + (float) i) * (float) tensor.stride;
                        bw = bw * bw * (float) tensor.anchors[a * 2];
                        bh = bh * bh * (float) tensor.anchors[a * 2 + 1];
                        bx -= bw / 2.f;
                        by -= bh / 2.f;

                        float max_class_score = valueAt(base + 5 * grid_len + offset);
                        int max_class = 0;
                        for (int k = 1; k < class_num_; ++k) {
                            float score = valueAt(base + (size_t) (5 + k) * grid_len + offset);
                            if (score > max_class_score) {
                                max_class_score = score;
                                max_class = k;
                            }
                        }
                        if (max_class_score < conf_threshold) {
                            continue;
                        }
                        float score = max_class_score * confidence;
                        if (score < conf_threshold) {
                            continue;
                        }
                        boxes.push_back(bx);
                        boxes.push_back(by);
                        boxes.push_back(bw);
                        boxes.push_back(bh);
                        scores.push_back(score);
                        classes.push_back(max_class);
                    }
                }
            }
        };

        if (tensor.is_float) {
            const float *data = (const float *) raw[t].buf;
            decodeWith([data](size_t idx) { return data[idx]; });
        } else {
            const int8_t *data = (const int8_t *) raw[t].buf;
            const float scale = tensor.scale;
            const float zp = (float) tensor.zp;
            decodeWith([data, scale, zp](size_t idx) {
                return ((float) data[idx] - zp) * scale;
            });
        }
    }
    }

    std::vector<int> order(scores.size());
    for (size_t i = 0; i < order.size(); ++i) {
        order[i] = (int) i;
    }
    std::sort(order.begin(), order.end(), [&scores](int a, int b) {
        return scores[a] > scores[b];
    });

    std::vector<int> suppressed(scores.size(), 0);
    std::set<int> class_set(classes.begin(), classes.end());
    for (int c : class_set) {
        for (size_t i = 0; i < order.size(); ++i) {
            int n = order[i];
            if (suppressed[n] || classes[n] != c) {
                continue;
            }
            float ax1 = boxes[n * 4];
            float ay1 = boxes[n * 4 + 1];
            float ax2 = ax1 + boxes[n * 4 + 2];
            float ay2 = ay1 + boxes[n * 4 + 3];
            for (size_t j = i + 1; j < order.size(); ++j) {
                int m = order[j];
                if (suppressed[m] || classes[m] != c) {
                    continue;
                }
                float bx1 = boxes[m * 4];
                float by1 = boxes[m * 4 + 1];
                float bx2 = bx1 + boxes[m * 4 + 2];
                float by2 = by1 + boxes[m * 4 + 3];
                if (iou(ax1, ay1, ax2, ay2, bx1, by1, bx2, by2) > nms_threshold ||
                    containment(ax1, ay1, ax2, ay2, bx1, by1, bx2, by2) > 0.8f) {
                    suppressed[m] = 1;
                }
            }
        }
    }

    // 跨类别去重：同一位置同时被判成多个类时只留分数最高的那个
    for (size_t i = 0; i < order.size(); ++i) {
        const int n = order[i];
        if (suppressed[n]) {
            continue;
        }
        const float ax1 = boxes[n * 4];
        const float ay1 = boxes[n * 4 + 1];
        const float ax2 = ax1 + boxes[n * 4 + 2];
        const float ay2 = ay1 + boxes[n * 4 + 3];
        for (size_t j = i + 1; j < order.size(); ++j) {
            const int m = order[j];
            if (suppressed[m] || classes[m] == classes[n]) {
                continue;
            }
            const float bx1 = boxes[m * 4];
            const float by1 = boxes[m * 4 + 1];
            if (iou(ax1, ay1, ax2, ay2, bx1, by1,
                    bx1 + boxes[m * 4 + 2], by1 + boxes[m * 4 + 3]) > 0.55f) {
                suppressed[m] = 1;
            }
        }
    }

    // 每个类别限制保留数量，避免低阈值下密集小框糊满屏幕
    std::vector<int> per_class(class_num_ > 0 ? (size_t) class_num_ : 1, 0);
    const int kPerClassLimit = 20;
    for (size_t i = 0; i < order.size() && out->size() < (size_t) kMaxDetections; ++i) {
        int n = order[i];
        if (suppressed[n]) {
            continue;
        }
        const int cls = classes[n];
        if (cls >= 0 && cls < (int) per_class.size() && per_class[cls] >= kPerClassLimit) {
            continue;
        }
        if (cls >= 0 && cls < (int) per_class.size()) {
            ++per_class[cls];
        }
        RknnDetection det{};
        det.x1 = clampf((boxes[n * 4] - offset_x) * map_scale_x, 0.f, (float) src_w);
        det.y1 = clampf((boxes[n * 4 + 1] - offset_y) * map_scale_y, 0.f, (float) src_h);
        det.x2 = clampf((boxes[n * 4] + boxes[n * 4 + 2] - offset_x) * map_scale_x,
                        0.f, (float) src_w);
        det.y2 = clampf((boxes[n * 4 + 1] + boxes[n * 4 + 3] - offset_y) * map_scale_y,
                        0.f, (float) src_h);
        det.score = scores[n];
        det.cls = cls;
        out->push_back(det);
    }

    rknn_outputs_release(ctx_, (uint32_t) outputs_.size(), raw.data());
    return true;
}

std::string RknnDetector::sdkVersion() const {
    if (ctx_ == 0) {
        return "";
    }
    rknn_sdk_version version{};
    if (rknn_query(ctx_, RKNN_QUERY_SDK_VERSION, &version, sizeof(version)) != 0) {
        return "";
    }
    return std::string(version.api_version) + " / " + version.drv_version;
}

void RknnDetector::release() {
    if (ctx_ != 0) {
        rknn_destroy(ctx_);
        ctx_ = 0;
    }
    outputs_.clear();
    model_.clear();
    input_buf_.clear();
}
