#ifndef AI_CAMERA_RKNN_DETECTOR_H
#define AI_CAMERA_RKNN_DETECTOR_H

#include <cstdint>
#include <string>
#include <vector>

#include "rknn_api.h"

struct RknnDetection {
    float x1;
    float y1;
    float x2;
    float y2;
    float score;
    int cls;
};

class RknnDetector {
public:
    RknnDetector();
    ~RknnDetector();

    bool init(const uint8_t *model, size_t size);
    bool detect(const uint8_t *argb, int width, int height,
                std::vector<RknnDetection> *out, float conf_threshold, float nms_threshold);

    // 直接从 YUV_420_888 平面转换 + letterbox 到模型输入，省掉中间 ARGB 位图。
    // 返回的坐标位于旋转后的显示坐标系（disp_w x disp_h）。
    bool detectYuv(const uint8_t *y, const uint8_t *u, const uint8_t *v,
                   int width, int height, int rotation,
                   int y_row_stride, int y_pixel_stride,
                   int u_row_stride, int u_pixel_stride,
                   int v_row_stride, int v_pixel_stride,
                   std::vector<RknnDetection> *out, float conf_threshold,
                   float nms_threshold);

    std::string sdkVersion() const;
    int inputWidth() const { return input_w_; }
    int inputHeight() const { return input_h_; }
    int classCount() const { return class_num_; }
    int lastError() const { return last_error_; }

private:
    struct OutputTensor {
        int grid;       // 80 / 40 / 20
        int stride;     // 8 / 16 / 32
        int channels;   // YOLOv8 单张量时的通道数
        float scale;
        int32_t zp;
        bool is_float;
        std::vector<float> anchors;
        // 复用输出缓冲：避免每帧 malloc/首次缺页，rknn_outputs_get 直接写这里
        std::vector<int8_t> buf;
        size_t nbytes = 0;
    };

    bool queryTensors();
    bool runModel(std::vector<rknn_output> *raw);
    bool runYuvPass(const uint8_t *y, const uint8_t *u, const uint8_t *v,
                    int width, int height, int rotation,
                    int y_row_stride, int y_pixel_stride,
                    int u_row_stride, int u_pixel_stride,
                    int v_row_stride, int v_pixel_stride,
                    float rect_x, float rect_y, float rect_w, float rect_h,
                    int disp_w, int disp_h,
                    std::vector<RknnDetection> *out, float conf_threshold,
                    float nms_threshold);
    bool postprocess(std::vector<rknn_output> &raw, float map_scale_x, float map_scale_y,
                     float offset_x, float offset_y, int src_w, int src_h,
                     std::vector<RknnDetection> *out, float conf_threshold,
                     float nms_threshold);
    void release();

    rknn_context ctx_;
    int input_w_;
    int input_h_;
    int input_c_;
    // 类别数从模型输出张量推导（(5+classes)*3*grid*grid），支持换类别数的 YOLOv5 模型
    int class_num_ = 80;
    // YOLOv8 单张量输出 [1, 4+classes, num]，与 YOLOv5 三头输出走不同解码
    bool v8_layout_ = false;
    bool v8_channel_last_ = false;
    // 0-1 混合张量做 INT8 时坐标会把分数压成 0，导出时拆成 boxes/scores 两个输出
    bool v8_split_ = false;
    int v8_box_index_ = 0;
    int v8_cls_index_ = 1;
    int v8_num_ = 0;
    std::vector<float> v8_box_buf_;
    std::vector<float> v8_score_buf_;
    std::vector<uint8_t> model_;
    std::vector<OutputTensor> outputs_;
    std::vector<uint8_t> input_buf_;
    int last_error_ = 0;
};

#endif // AI_CAMERA_RKNN_DETECTOR_H
