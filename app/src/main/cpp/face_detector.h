#ifndef AI_CAMERA_FACE_DETECTOR_H
#define AI_CAMERA_FACE_DETECTOR_H

#include <cstdint>
#include <string>
#include <vector>

#include "rknn_api.h"

/** 一张人脸：归一化到 0..1 的显示坐标（已含前置镜像） */
struct FaceBox {
    float x1;
    float y1;
    float x2;
    float y2;
    float score;
    /** 5 个关键点：左眼、右眼、鼻尖、左嘴角、右嘴角，各 x,y 交替存放 */
    float landmarks[10];
};

/**
 * RetinaFace-mobile320 的 RKNN 推理封装：YUV 直接预处理成 320x320 RGB，
 * 输出人脸框和 5 个关键点。模型固定 320 输入，输出为 loc/conf/landmark 三个张量。
 */
class RknnFaceDetector {
public:
    bool init(const uint8_t *model, size_t size);
    void release();
    bool detectYuv(const uint8_t *y, const uint8_t *u, const uint8_t *v,
                   int width, int height, int rotation, bool mirror,
                   int y_row_stride, int y_pixel_stride,
                   int u_row_stride, int u_pixel_stride,
                   int v_row_stride, int v_pixel_stride,
                   float conf_threshold,
                   std::vector<FaceBox> *out);
    std::string sdkVersion() const;

private:
    bool runModel();
    bool postprocess(const float *loc, const float *conf, const float *landms,
                     float conf_threshold, std::vector<FaceBox> *out);

    rknn_context ctx_ = 0;
    int input_w_ = 320;
    int input_h_ = 320;
    int input_c_ = 3;
    std::vector<uint8_t> input_buf_;
};

#endif // AI_CAMERA_FACE_DETECTOR_H
