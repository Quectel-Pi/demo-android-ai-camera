#include "cartoon_styler.h"

#include <android/log.h>

#include <algorithm>
#include <chrono>
#include <vector>

#define STYLE_LOG_TAG "AiCamera-style"
#define STYLE_TIMING(...) __android_log_print(ANDROID_LOG_INFO, STYLE_LOG_TAG, __VA_ARGS__)

namespace {

/** 基础平滑半径：压掉传感器颗粒，五官纹理靠细节回填补回来 */
const int kBlurRadius = 2;
/** 美颜软层半径：比基础层更大，只作用在肤色区域 */
const int kSkinBlurRadius = 3;
/** Sobel |gx|+|gy| 强边缘阈值（灰度已做 3x3 平滑） */
const int kEdgeStrong = 72;
/** 墨线不用纯黑，带一点蓝更接近漫画 */
const int kLineR = 26;
const int kLineG = 28;
const int kLineB = 36;
/** 卡通画略提饱和即可，避免把室内偏色一起放大 */
const int kSatNum = 110;
const int kSatDen = 100;
/** 美颜：与软层混合比例、提亮量、暖色偏移（压掉冷光下的青绿肤色） */
const int kSkinBlendSoft = 3;   // 软层权重 / (软层+原层)
const int kSkinBlendBase = 2;
const int kSkinLiftR = 4;
const int kSkinLiftG = 2;
const int kSkinLiftB = 2;
const int kSkinWarmR = 8;
const int kSkinWarmG = 1;
const int kSkinWarmB = 3;
/** 肤色区域少加饱和，避免色斑被放大 */
const int kSkinSatNum = 104;
const int kSkinSatDen = 100;
/** 细节回填比例：把原图与模糊层的差值加回去，五官/发丝才不会被抹平 */
const int kDetailNum = 40;
const int kSkinDetailNum = 12;
/** 色阶数，越少越平涂；这里只做轻微分层，保留照片级的明暗过渡 */
const int kLevels = 22;
/** 肤色用更细的色阶，避免脸上出现大片色块 */
const int kSkinLevels = 24;
/** 检测到人脸时在脸框内加强美颜：软层半径更大，提亮和红润更明显 */
const int kFaceBlurRadius = 6;
const int kFaceBlendSoft = 5;
const int kFaceBlendBase = 1;
const int kFaceLiftR = 6;
const int kFaceLiftG = 4;
const int kFaceLiftB = 3;
const int kFaceWarmR = 10;
const int kFaceWarmG = 1;
const int kFaceWarmB = 4;
const int kFaceDetailNum = 10;
const int kFaceLevels = 20;
/** 大眼：作用半径 = 眼距 × 该系数；强度越大眼球被放得越大（0.2 ≈ 放大 20%） */
const float kEyeWarpRadius = 0.5f;
const float kEyeWarpStrength = 0.13f;
/** 瘦脸：下颌区域水平内收强度（0.07 ≈ 收窄 7%，再大轮廓边缘会拉出痕迹） */
const float kSlimStrength = 0.07f;

inline int clamp8(int v) {
    return v < 0 ? 0 : (v > 255 ? 255 : v);
}

inline int clampInt(int v, int lo, int hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

/** 限制色度增量：小增量归零压掉彩虹噪点，大增量封顶避免过饱和 */
inline int clampChroma(int delta) {
    if (delta > -7 && delta < 7) {
        return 0;
    }
    return delta > 96 ? 96 : (delta < -96 ? -96 : delta);
}

// YUV -> RGB，BT.601 定点，和检测链路的转换保持一致的色彩
inline void writeRgb(uint8_t *p, int yy, int uu, int vv) {
    p[0] = (uint8_t) clamp8(yy + ((1436 * vv) >> 10));
    p[1] = (uint8_t) clamp8(yy - ((352 * uu + 731 * vv) >> 10));
    p[2] = (uint8_t) clamp8(yy + ((1814 * uu) >> 10));
}

// 显示坐标 -> 传感器坐标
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

// 每帧复用缓冲，避免反复分配触发缺页
thread_local std::vector<uint8_t> g_smallRgb;
thread_local std::vector<uint8_t> g_smallTmp;
thread_local std::vector<uint8_t> g_smallBlur;
thread_local std::vector<uint8_t> g_skinSoft;
thread_local std::vector<uint8_t> g_smallGray;
thread_local std::vector<uint8_t> g_graySmooth;
thread_local std::vector<uint8_t> g_smallEdge;
thread_local std::vector<uint16_t> g_gradMag;
thread_local std::vector<uint8_t> g_skinMask;
thread_local std::vector<uint8_t> g_skinMaskEroded;
thread_local std::vector<uint8_t> g_edgeNeighbors;
/** 色调曲线 + 色阶：纯整数，避免热循环里查表带来的访存开销 */
inline uint8_t gradeValue(int v, int levels) {
    v = 128 + ((v - 128) * 11) / 10 + 7;
    if (v > 232) {
        v = 232 + (v - 232) / 4;
    }
    v = clamp8(v);
    const int level = (v * (levels - 1) + 127) / 255;
    return (uint8_t) (level * (255 / (levels - 1)));
}

/** 可分离盒式模糊，半径加大也不会涨耗时（滑动窗口加减）。 */
void boxBlur(const uint8_t *src, int w, int h, int radius, uint8_t *dst, uint8_t *tmp) {
    const int div = 2 * radius + 1;
    for (int yy = 0; yy < h; ++yy) {
        const uint8_t *srow = src + (size_t) yy * w * 3;
        uint8_t *drow = tmp + (size_t) yy * w * 3;
        int sr = 0;
        int sg = 0;
        int sb = 0;
        for (int k = -radius; k <= radius; ++k) {
            const int px = clampInt(k, 0, w - 1);
            sr += srow[px * 3];
            sg += srow[px * 3 + 1];
            sb += srow[px * 3 + 2];
        }
        for (int xx = 0; xx < w; ++xx) {
            uint8_t *d = drow + (size_t) xx * 3;
            d[0] = (uint8_t) (sr / div);
            d[1] = (uint8_t) (sg / div);
            d[2] = (uint8_t) (sb / div);
            const int add = clampInt(xx + radius + 1, 0, w - 1);
            const int sub = clampInt(xx - radius, 0, w - 1);
            sr += srow[add * 3] - srow[sub * 3];
            sg += srow[add * 3 + 1] - srow[sub * 3 + 1];
            sb += srow[add * 3 + 2] - srow[sub * 3 + 2];
        }
    }
    // 纵向：整行累加，顺序读写对 cache 友好
    std::vector<int> acc((size_t) w * 3, 0);
    for (int k = 0; k <= radius; ++k) {
        const uint8_t *row = src + (size_t) std::min(k, h - 1) * w * 3;
        for (int i = 0; i < w * 3; ++i) {
            acc[(size_t) i] += row[i];
        }
    }
    for (int k = 0; k < radius; ++k) {
        const uint8_t *row = src + (size_t) std::min(k, h - 1) * w * 3;
        for (int i = 0; i < w * 3; ++i) {
            acc[(size_t) i] += row[i];
        }
    }
    for (int yy = 0; yy < h; ++yy) {
        uint8_t *drow = dst + (size_t) yy * w * 3;
        for (int i = 0; i < w * 3; ++i) {
            drow[i] = (uint8_t) (acc[(size_t) i] / div);
        }
        const int addY = std::min(yy + radius + 1, h - 1);
        const int subY = std::max(yy - radius, 0);
        const uint8_t *addRow = src + (size_t) addY * w * 3;
        const uint8_t *subRow = src + (size_t) subY * w * 3;
        for (int i = 0; i < w * 3; ++i) {
            acc[(size_t) i] += addRow[i] - subRow[i];
        }
    }
}

} // namespace

bool cartoonStyleYuv(const uint8_t *y, const uint8_t *u, const uint8_t *v,
                     int width, int height, int rotation, bool mirror_h,
                     int y_row_stride, int y_pixel_stride,
                     int u_row_stride, int u_pixel_stride,
                     int v_row_stride, int v_pixel_stride,
                     uint8_t *dst, int dst_width, int dst_height, int dst_stride,
                     const int *face_rect) {
    if (y == nullptr || u == nullptr || v == nullptr || dst == nullptr) {
        return false;
    }
    if (width <= 0 || height <= 0 || y_row_stride <= 0 || u_row_stride <= 0
            || v_row_stride <= 0 || y_pixel_stride <= 0 || u_pixel_stride <= 0
            || v_pixel_stride <= 0) {
        return false;
    }
    const bool swapped = rotation == 90 || rotation == 270;
    const int full_w = swapped ? height : width;
    const int full_h = swapped ? width : height;
    if (dst_width != full_w || dst_height != full_h || dst_stride < full_w * 4) {
        return false;
    }

    // 人脸框（显示坐标 0..1000，来自 Java 侧 FaceDetector）：把美颜限制在脸上。
    // 卡通输出在 mirror_h 时会左右翻转，而肤色掩码是翻转前的坐标，所以这里先把框翻回来。
    bool hasFace = false;
    int faceL = 0;
    int faceT = 0;
    int faceR = 0;
    int faceB = 0;
    if (face_rect != nullptr) {
        int l = clampInt(face_rect[0], 0, 1000);
        int t = clampInt(face_rect[1], 0, 1000);
        int r = clampInt(face_rect[2], 0, 1000);
        int b = clampInt(face_rect[3], 0, 1000);
        if (r > l && b > t) {
            if (mirror_h) {
                const int mirroredLeft = 1000 - r;
                r = 1000 - l;
                l = mirroredLeft;
            }
            faceL = l;
            faceT = t;
            faceR = r;
            faceB = b;
            hasFace = true;
        }
    }

    // 大眼 / 瘦脸：在显示坐标（未镜像）里做反向采样，只作用在人脸附近。
    // 眼睛位置用 FaceDetector 的两眼中心 + 眼距推出来（mid ± 0.5 × 眼距）。
    bool warpFace = false;
    float eyeX[2] = {0.f, 0.f};
    float eyeY = 0.f;
    float eyeR = 0.f;
    float slimCx = 0.f;
    float slimTop = 0.f;
    float slimBottom = 0.f;
    float slimHalfW = 1.f;
    if (hasFace && face_rect != nullptr && face_rect[7] > 0) {
        const int midX = clampInt(face_rect[4], 0, 1000);
        const int midY = clampInt(face_rect[5], 0, 1000);
        const int eyeDist = clampInt(face_rect[6], 0, 1000);
        if (eyeDist >= 20) {
            float midNx = midX / 1000.f;
            if (mirror_h) {
                midNx = 1.f - midNx;
            }
            const float halfDistPx = eyeDist / 2000.f * full_w;
            eyeX[0] = midNx * full_w - halfDistPx;
            eyeX[1] = midNx * full_w + halfDistPx;
            eyeY = midY / 1000.f * full_h;
            eyeR = std::max(4.f, halfDistPx * 2.f * kEyeWarpRadius);
            slimCx = (faceL + faceR) * 0.5f / 1000.f * full_w;
            slimBottom = faceB / 1000.f * full_h;
            // 从鼻梁以下开始收，避免把嘴和鼻翼一起挤变形
            slimTop = eyeY + (slimBottom - eyeY) * 0.45f;
            slimHalfW = std::max(1.f, (faceR - faceL) * 0.5f / 1000.f * full_w);
            warpFace = slimBottom > slimTop + 1.f;
        }
    }

    // 整个滤镜在半分辨率上做，最后直接按 2x2 块铺到目标位图：
    // 720p 下把逐像素工作量压到 1/4，风格化反而更像"色块"
    const int small_w = std::max(1, (full_w + 1) / 2);
    const int small_h = std::max(1, (full_h + 1) / 2);
    const size_t pixels = (size_t) small_w * small_h;

    using Clock = std::chrono::steady_clock;
    auto mark = Clock::now();
    auto ms = [](Clock::time_point a, Clock::time_point b) {
        return (long) std::chrono::duration_cast<std::chrono::microseconds>(b - a).count() / 1000;
    };

    g_smallRgb.resize(pixels * 3);
    g_smallTmp.resize(pixels * 3);
    g_smallBlur.resize(pixels * 3);
    g_skinSoft.resize(pixels * 3);
    g_smallGray.resize(pixels);
    g_graySmooth.resize(pixels);
    g_smallEdge.resize(pixels);
    g_gradMag.resize(pixels);
    g_skinMask.resize(pixels);
    g_skinMaskEroded.resize(pixels);
    g_edgeNeighbors.resize(pixels);

    // 1. 半分辨率取色 + 灰度 + 肤色掩码
    uint8_t *small = g_smallRgb.data();
    uint8_t *gray = g_smallGray.data();
    uint8_t *skin = g_skinMask.data();
    // 色度平面是 2x2 共享的：先做 2x2 平均，压掉色度噪点，量化后才不会出现彩斑
    uint64_t sumR = 0;
    uint64_t sumG = 0;
    uint64_t sumB = 0;
    uint64_t sumN = 0;
    const int chroma_w = (width - 1) >> 1;
    const int chroma_h = (height - 1) >> 1;
    for (int sy2 = 0; sy2 < small_h; ++sy2) {
        const int dy = std::min(full_h - 1, sy2 * 2 + 1);
        for (int sx2 = 0; sx2 < small_w; ++sx2) {
            const int dx = std::min(full_w - 1, sx2 * 2 + 1);
            float fx = (float) dx;
            float fy = (float) dy;
            if (warpFace) {
                // 瘦脸：从眼睛到下颚之间，围绕面部中轴水平内收；
                // 权重在眼睛处和脸边缘处都为 0，避免出现硬边
                if (fy > slimTop && fy < slimBottom) {
                    const float vy = (fy - slimTop) / (slimBottom - slimTop);
                    float w = 1.f - (fx > slimCx ? fx - slimCx : slimCx - fx)
                            / (slimHalfW * 1.15f);
                    if (w > 0.f) {
                        w *= w;
                        const float amount = kSlimStrength * (4.f * vy * (1.f - vy)) * w;
                        fx = slimCx + (fx - slimCx) * (1.f + amount);
                    }
                }
                // 大眼：以两眼为圆心做径向放大，半径之外保持原样
                for (int e = 0; e < 2; ++e) {
                    const float ex = fx - eyeX[e];
                    const float ey = fy - eyeY;
                    const float r2 = ex * ex + ey * ey;
                    if (r2 < eyeR * eyeR) {
                        const float t = 1.f - r2 / (eyeR * eyeR);
                        const float scale = 1.f - kEyeWarpStrength * t * t;
                        fx = eyeX[e] + ex * scale;
                        fy = eyeY + ey * scale;
                    }
                }
                if (fx < 0.f) {
                    fx = 0.f;
                } else if (fx > full_w - 1) {
                    fx = (float) (full_w - 1);
                }
                if (fy < 0.f) {
                    fy = 0.f;
                } else if (fy > full_h - 1) {
                    fy = (float) (full_h - 1);
                }
            }
            int src_x;
            int src_y;
            mapSrc((int) (fx + 0.5f), (int) (fy + 0.5f), width, height, rotation,
                   &src_x, &src_y);
            const int y_raw = y[(size_t) src_y * y_row_stride + (size_t) src_x * y_pixel_stride];

            const int cx = std::min(src_x >> 1, chroma_w);
            const int cy = std::min(src_y >> 1, chroma_h);
            const int cx1 = std::min(cx + 1, chroma_w);
            const int cy1 = std::min(cy + 1, chroma_h);
            const size_t u00 = (size_t) cy * u_row_stride + (size_t) cx * u_pixel_stride;
            const size_t u10 = (size_t) cy * u_row_stride + (size_t) cx1 * u_pixel_stride;
            const size_t u01 = (size_t) cy1 * u_row_stride + (size_t) cx * u_pixel_stride;
            const size_t u11 = (size_t) cy1 * u_row_stride + (size_t) cx1 * u_pixel_stride;
            const size_t v00 = (size_t) cy * v_row_stride + (size_t) cx * v_pixel_stride;
            const size_t v10 = (size_t) cy * v_row_stride + (size_t) cx1 * v_pixel_stride;
            const size_t v01 = (size_t) cy1 * v_row_stride + (size_t) cx * v_pixel_stride;
            const size_t v11 = (size_t) cy1 * v_row_stride + (size_t) cx1 * v_pixel_stride;
            const int uu = ((int) u[u00] + u[u10] + u[u01] + u[u11] + 2) >> 2;
            const int vv = ((int) v[v00] + v[v10] + v[v01] + v[v11] + 2) >> 2;

            const size_t index = (size_t) sy2 * small_w + sx2;
            // 边缘检测和色彩都先用原始值，增强留到模糊之后做，避免放大传感器噪声
            gray[index] = (uint8_t) y_raw;
            writeRgb(small + index * 3, y_raw, uu - 128, vv - 128);
            // 肤色粗判（YCbCr 放宽区间，冷光下也不容易漏检）：决定哪里磨皮/提亮
            skin[index] = (y_raw > 40 && uu >= 72 && uu <= 135 && vv >= 124 && vv <= 182)
                          ? 255 : 0;
            // 每 16 个像素采一个样本做灰度世界白平衡，压掉室内荧光灯的偏色
            if (((sx2 & 3) == 0) && ((sy2 & 3) == 0)) {
                const uint8_t *px = small + index * 3;
                sumR += px[0];
                sumG += px[1];
                sumB += px[2];
                ++sumN;
            }
        }
    }
    // 有人脸框时把肤色掩码收进脸部椭圆：磨皮/提亮只作用在脸上，头发、背景不跟着糊。
    // 椭圆而不是矩形，是为了不把框四角的头发、背景算进来。
    if (hasFace) {
        const int cx = (faceL + faceR) * small_w / 2000;
        const int cy = (faceT + faceB) * small_h / 2000;
        const int rx = std::max(1, (faceR - faceL) * small_w / 2000);
        const int ry = std::max(1, (faceB - faceT) * small_h / 2000);
        for (int sy = 0; sy < small_h; ++sy) {
            uint8_t *row = skin + (size_t) sy * small_w;
            const long long dy = (long long) (sy - cy) * (sy - cy) * rx * rx;
            for (int sx = 0; sx < small_w; ++sx) {
                const long long dx = (long long) (sx - cx) * (sx - cx) * ry * ry;
                if (dx + dy > (long long) rx * rx * ry * ry) {
                    row[sx] = 0;
                }
            }
        }
    }
    const long t_color = ms(mark, Clock::now());
    mark = Clock::now();

    // 白平衡增益：灰度世界假设，只修正 60%，避免大面积纯色被拉灰
    int gainR = 256;
    int gainG = 256;
    int gainB = 256;
    if (sumN > 0) {
        const int meanR = (int) (sumR / sumN);
        const int meanG = (int) (sumG / sumN);
        const int meanB = (int) (sumB / sumN);
        const int gray = (meanR + meanG + meanB) / 3;
        auto gainOf = [gray](int mean) {
            if (mean < 8) {
                return 256;
            }
            const int g = clampInt(gray * 256 / mean, 205, 320);
            return 256 + (g - 256) * 3 / 5;
        };
        gainR = gainOf(meanR);
        gainG = gainOf(meanG);
        gainB = gainOf(meanB);
    }

    // 2. 基础平滑：压纹理成大色块
    boxBlur(small, small_w, small_h, kBlurRadius, g_smallBlur.data(), g_smallTmp.data());
    // 3. 美颜软层：更大半径的模糊，只在肤色区域参与混合；有脸框时加大力度
    boxBlur(g_smallBlur.data(), small_w, small_h,
            hasFace ? kFaceBlurRadius : kSkinBlurRadius,
            g_skinSoft.data(), g_smallTmp.data());
    const long t_blur = ms(mark, Clock::now());
    mark = Clock::now();

    // 4. 肤色掩码 3x3 腐蚀：避免磨皮糊到头发/衣服边缘
    uint8_t *skinEr = g_skinMaskEroded.data();
    for (int yy = 0; yy < small_h; ++yy) {
        const int y0 = std::max(0, yy - 1);
        const int y1 = std::min(small_h - 1, yy + 1);
        for (int xx = 0; xx < small_w; ++xx) {
            const int x0 = std::max(0, xx - 1);
            const int x1 = std::min(small_w - 1, xx + 1);
            uint8_t m = 255;
            for (int ny = y0; ny <= y1; ++ny) {
                for (int nx = x0; nx <= x1; ++nx) {
                    m = std::min(m, skin[(size_t) ny * small_w + nx]);
                }
            }
            skinEr[(size_t) yy * small_w + xx] = m;
        }
    }

    // 5.0 灰度先做 3x3 平滑：抑制传感器噪点，描边才连续
    uint8_t *smooth = g_graySmooth.data();
    for (int yy = 0; yy < small_h; ++yy) {
        const uint8_t *up = gray + (size_t) std::max(0, yy - 1) * small_w;
        const uint8_t *mid = gray + (size_t) yy * small_w;
        const uint8_t *down = gray + (size_t) std::min(small_h - 1, yy + 1) * small_w;
        uint8_t *outRow = smooth + (size_t) yy * small_w;
        for (int xx = 0; xx < small_w; ++xx) {
            const int xm = xx == 0 ? 0 : xx - 1;
            const int xp = xx == small_w - 1 ? small_w - 1 : xx + 1;
            int sum = up[xm] + up[xx] + up[xp]
                      + mid[xm] + mid[xx] + mid[xp]
                      + down[xm] + down[xx] + down[xp];
            outRow[xx] = (uint8_t) (sum / 9);
        }
    }

    // 5.1 Sobel 梯度
    uint8_t *edge = g_smallEdge.data();
    uint16_t *mag = g_gradMag.data();
    for (int yy = 0; yy < small_h; ++yy) {
        const uint8_t *up = smooth + (size_t) std::max(0, yy - 1) * small_w;
        const uint8_t *mid = smooth + (size_t) yy * small_w;
        const uint8_t *down = smooth + (size_t) std::min(small_h - 1, yy + 1) * small_w;
        for (int xx = 0; xx < small_w; ++xx) {
            const int xm = xx == 0 ? 0 : xx - 1;
            const int xp = xx == small_w - 1 ? small_w - 1 : xx + 1;
            const int gx = (up[xp] + 2 * mid[xp] + down[xp])
                           - (up[xm] + 2 * mid[xm] + down[xm]);
            const int gy = (down[xm] + 2 * down[xx] + down[xp])
                           - (up[xm] + 2 * up[xx] + up[xp]);
            mag[(size_t) yy * small_w + xx] =
                    (uint16_t) std::min(1020, (gx < 0 ? -gx : gx) + (gy < 0 ? -gy : gy));
        }
    }
    // 沿梯度方向做非极大值抑制：只在法线方向比较强弱，边缘才是连续的一像素线。
    // 之前用 3x3 邻域找局部峰值，弱边缘上只留下零散峰值，描边就成了一串黑点。
    std::memset(edge, 0, pixels);
    for (int yy = 0; yy < small_h; ++yy) {
        const uint8_t *up = smooth + (size_t) std::max(0, yy - 1) * small_w;
        const uint8_t *mid = smooth + (size_t) yy * small_w;
        const uint8_t *down = smooth + (size_t) std::min(small_h - 1, yy + 1) * small_w;
        uint8_t *outRow = edge + (size_t) yy * small_w;
        for (int xx = 0; xx < small_w; ++xx) {
            const int m = mag[(size_t) yy * small_w + xx];
            if (m <= kEdgeStrong) {
                continue;
            }
            const int xm = xx == 0 ? 0 : xx - 1;
            const int xp = xx == small_w - 1 ? small_w - 1 : xx + 1;
            const int gx = (up[xp] + 2 * mid[xp] + down[xp])
                           - (up[xm] + 2 * mid[xm] + down[xm]);
            const int gxAbs = gx < 0 ? -gx : gx;
            const int gy = (down[xm] + 2 * down[xx] + down[xp])
                           - (up[xm] + 2 * up[xx] + up[xp]);
            const int gyAbs = gy < 0 ? -gy : gy;
            bool keep;
            if (gxAbs >= gyAbs) {
                keep = m >= mag[(size_t) yy * small_w + xm]
                       && m >= mag[(size_t) yy * small_w + xp];
            } else {
                keep = m >= mag[(size_t) std::max(0, yy - 1) * small_w + xx]
                       && m >= mag[(size_t) std::min(small_h - 1, yy + 1) * small_w + xx];
            }
            if (keep) {
                outRow[xx] = 255;
            }
        }
    }
    // 去掉孤立的 1~2 像素响应：统计 3x3 邻居数，少于 2 个就当噪点丢掉。
    // 这样墙面上不会出现零散黑点，真正的轮廓线至少有连续两个像素。
    uint8_t *neighbors = g_edgeNeighbors.data();
    for (int yy = 0; yy < small_h; ++yy) {
        const int y0 = std::max(0, yy - 1);
        const int y1 = std::min(small_h - 1, yy + 1);
        for (int xx = 0; xx < small_w; ++xx) {
            if (!edge[(size_t) yy * small_w + xx]) {
                neighbors[(size_t) yy * small_w + xx] = 0;
                continue;
            }
            const int x0 = std::max(0, xx - 1);
            const int x1 = std::min(small_w - 1, xx + 1);
            int count = 0;
            for (int ny = y0; ny <= y1; ++ny) {
                const uint8_t *row = edge + (size_t) ny * small_w;
                for (int nx = x0; nx <= x1; ++nx) {
                    count += row[nx] ? 1 : 0;
                }
            }
            // 含自身，所以 >=3 表示至少还有两个相邻的描边像素
            neighbors[(size_t) yy * small_w + xx] = (uint8_t) std::min(255, count);
        }
    }
    for (size_t i = 0; i < pixels; ++i) {
        if (neighbors[i] < 3) {
            edge[i] = 0;
        }
    }
    const long t_edge = ms(mark, Clock::now());
    mark = Clock::now();

    // 6. 铺到目标：2x2 块算色；描边不做块复制，而是按双线性采样后判阈值，
    //    斜线和曲线才不会是"2x2 方块串"
    const uint8_t *flat = g_smallBlur.data();
    const uint8_t *soft = g_skinSoft.data();
    const uint8_t *raw = g_smallRgb.data();
    const uint32_t ink = 0xFF000000u | ((uint32_t) kLineB << 16)
                         | ((uint32_t) kLineG << 8) | kLineR;
    for (int sy2 = 0; sy2 < small_h; ++sy2) {
        const int dy0 = sy2 * 2;
        const int dy1 = std::min(full_h - 1, dy0 + 1);
        uint32_t *r0 = reinterpret_cast<uint32_t *>(dst + (size_t) dy0 * dst_stride);
        uint32_t *r1 = reinterpret_cast<uint32_t *>(dst + (size_t) dy1 * dst_stride);
        const uint8_t *edgePrev = edge + (size_t) std::max(0, sy2 - 1) * small_w;
        const uint8_t *edgeCur = edge + (size_t) sy2 * small_w;
        const uint8_t *edgeNext = edge + (size_t) std::min(small_h - 1, sy2 + 1) * small_w;
        const uint8_t *flatRow = flat + (size_t) sy2 * small_w * 3;
        const uint8_t *softRow = soft + (size_t) sy2 * small_w * 3;
        const uint8_t *rawRow = raw + (size_t) sy2 * small_w * 3;
        const uint8_t *skinRow = skinEr + (size_t) sy2 * small_w;
        // 有脸框时用更强的一组美颜参数，没有就退回温和的全局肤色处理
        const int blendSoft = hasFace ? kFaceBlendSoft : kSkinBlendSoft;
        const int blendBase = hasFace ? kFaceBlendBase : kSkinBlendBase;
        const int skinDetail = hasFace ? kFaceDetailNum : kSkinDetailNum;
        const int liftR = hasFace ? kFaceLiftR : kSkinLiftR;
        const int liftG = hasFace ? kFaceLiftG : kSkinLiftG;
        const int liftB = hasFace ? kFaceLiftB : kSkinLiftB;
        const int warmR = hasFace ? kFaceWarmR : kSkinWarmR;
        const int warmG = hasFace ? kFaceWarmG : kSkinWarmG;
        const int warmB = hasFace ? kFaceWarmB : kSkinWarmB;
        const int skinLevels = hasFace ? kFaceLevels : kSkinLevels;
        for (int sx2 = 0; sx2 < small_w; ++sx2) {
            const uint8_t *c = flatRow + (size_t) sx2 * 3;
            const uint8_t *o = rawRow + (size_t) sx2 * 3;
            const int skin = skinRow[sx2] ? 1 : 0;
            // 细节回填：原图 - 模糊层的差值按比例加回，五官/发丝不会被抹平；
            // 肤色区域回填得少一些，保留磨皮效果
            const int detail = skin ? skinDetail : kDetailNum;
            int r = clamp8(c[0] + ((o[0] - c[0]) * detail) / 100);
            int g = clamp8(c[1] + ((o[1] - c[1]) * detail) / 100);
            int b = clamp8(c[2] + ((o[2] - c[2]) * detail) / 100);
            // 白平衡（部分强度），压掉荧光灯下的青绿偏色
            r = clamp8((r * gainR) >> 8);
            g = clamp8((g * gainG) >> 8);
            b = clamp8((b * gainB) >> 8);
            if (skin) {
                // 磨皮：与更大半径的软层混合，压掉毛孔/油光
                const uint8_t *s = softRow + (size_t) sx2 * 3;
                r = (r * blendBase + s[0] * blendSoft) / (blendBase + blendSoft);
                g = (g * blendBase + s[1] * blendSoft) / (blendBase + blendSoft);
                b = (b * blendBase + s[2] * blendSoft) / (blendBase + blendSoft);
                // 美白 + 暖色校正：压掉荧光灯下偏青绿的肤色
                r = clamp8(r + liftR + warmR);
                g = clamp8(g + liftG - warmG);
                b = clamp8(b + liftB - warmB);
            }
            // 提饱和后走合成 LUT：高光软肩，避免死白和彩虹色
            const int lum = (r * 77 + g * 150 + b * 29) >> 8;
            // 高光区域直接保持中性：4:2:0 色度在高对比边缘容易带出彩色噪点
            const int chromaScale = lum >= 230 ? 0 : 1;
            const int satNum = skin ? kSkinSatNum : kSatNum;
            const int satDen = skin ? kSkinSatDen : kSatDen;
            const int levels = skin ? skinLevels : kLevels;
            const uint8_t cr = gradeValue(clamp8(lum + chromaScale
                    * clampChroma((r - lum) * satNum / satDen)), levels);
            const uint8_t cg = gradeValue(clamp8(lum + chromaScale
                    * clampChroma((g - lum) * satNum / satDen)), levels);
            const uint8_t cb = gradeValue(clamp8(lum + chromaScale
                    * clampChroma((b - lum) * satNum / satDen)), levels);
            // RGBA_8888 在小端下是 A<<24|B<<16|G<<8|R
            const uint32_t color = 0xFF000000u | ((uint32_t) cb << 16)
                                   | ((uint32_t) cg << 8) | cr;

            // 双线性边缘采样（权重 /16），阈值取 1200：一个 0.75 权重或两个
            // 0.25 权重即可成线，线宽约 1-2 像素且斜向连续
            const int blockX = mirror_h ? (small_w - 1 - sx2) : sx2;
            const int dx0 = blockX * 2;
            const int dx1 = std::min(full_w - 1, dx0 + 1);
            const int xm = sx2 > 0 ? sx2 - 1 : 0;
            const int xp = sx2 + 1 < small_w ? sx2 + 1 : small_w - 1;
            const int e00 = edgePrev[xm] * 9 + edgePrev[sx2] * 3
                            + edgeCur[xm] * 3 + edgeCur[sx2];
            const int e01 = edgeCur[xm] * 9 + edgeCur[sx2] * 3
                            + edgeNext[xm] * 3 + edgeNext[sx2];
            const int e10 = edgePrev[sx2] * 9 + edgePrev[xp] * 3
                            + edgeCur[sx2] * 3 + edgeCur[xp];
            const int e11 = edgeCur[sx2] * 9 + edgeCur[xp] * 3
                            + edgeNext[sx2] * 3 + edgeNext[xp];
            // 镜像输出时整个 2x2 块换个位置，块内左右像素的采样权重也跟着对调
            const bool line00 = (mirror_h ? e10 : e00) > 1200;
            const bool line01 = (mirror_h ? e11 : e01) > 1200;
            const bool line10 = (mirror_h ? e00 : e10) > 1200;
            const bool line11 = (mirror_h ? e01 : e11) > 1200;
            r0[dx0] = line00 ? ink : color;
            r1[dx0] = line01 ? ink : color;
            r0[dx1] = line10 ? ink : color;
            r1[dx1] = line11 ? ink : color;
        }
    }
    static thread_local int frames = 0;
    if ((++frames % 30) == 0) {
        STYLE_TIMING("cartoon color=%ldms blur=%ldms edge=%ldms out=%ldms",
                     t_color, t_blur, t_edge, ms(mark, Clock::now()));
    }
    return true;
}
