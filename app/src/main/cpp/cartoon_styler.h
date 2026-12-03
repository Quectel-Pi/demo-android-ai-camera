#ifndef AI_CAMERA_CARTOON_STYLER_H
#define AI_CAMERA_CARTOON_STYLER_H

#include <cstdint>

/**
 * 把一帧 YUV_420_888 转成卡通风格并写入 RGBA_8888 目标缓冲。
 * 输出尺寸必须是旋转后的显示尺寸（dst_width = 旋转后宽）。
 *
 * 做法：半分辨率取色 + 盒式模糊压平色块，平滑灰度上做双阈值 Sobel 描边，
 * 肤色区域额外用大半径软层混合（磨皮 + 提亮），最后输出"平涂色块 + 墨线"。
 * 纯整数运算，不占 NPU。
 *
 * mirror_h：输出时在显示坐标里再做一次左右翻转。本机前置的 YUV/JPEG 流相对
 * 取景预览是左右镜像的（HAL 只在预览流上翻正），卡通预览和拍照结果都走这里，
 * 需要打开该开关才能和人眼看到的方向一致。
 *
 * face_rect：可空。8 个整数：left/top/right/bottom + 两眼中心 x/y + 眼距（0..1000，
 * 来自 Java 侧 FaceDetector），最后一位 > 0 表示开启大眼/瘦脸几何变形。
 * 非空时美颜只作用在脸部椭圆内并自动加强；为空则退回全图肤色掩码的温和美颜。
 */
bool cartoonStyleYuv(const uint8_t *y, const uint8_t *u, const uint8_t *v,
                     int width, int height, int rotation, bool mirror_h,
                     int y_row_stride, int y_pixel_stride,
                     int u_row_stride, int u_pixel_stride,
                     int v_row_stride, int v_pixel_stride,
                     uint8_t *dst, int dst_width, int dst_height, int dst_stride,
                     const int *face_rect);

#endif // AI_CAMERA_CARTOON_STYLER_H
