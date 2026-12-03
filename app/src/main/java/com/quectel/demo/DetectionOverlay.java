package com.quectel.demo;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 实时检测结果叠加层：把检测框按预览的 center-crop 变换绘制到画面上。
 */
public class DetectionOverlay extends View {

    private final Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint chipPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint guidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint focusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private final List<RectF> placedChips = new ArrayList<>();
    /** 标题/状态、左下提示、右下选图按钮占用的区域，标签要避开 */
    private final List<RectF> reservedAreas = new ArrayList<>();

    private List<Track> tracks = Collections.emptyList();
    private int sourceWidth;
    private int sourceHeight;
    /** 前置相机：预览被 HAL 镜像，检测坐标画之前要做同样的水平翻转 */
    private boolean mirrored;
    /** 竖屏时镜像轴随画面旋转 90°，水平镜像变成上下翻转 */
    private boolean mirroredVertical;
    private boolean roiEnabled;
    private boolean lineEnabled;
    private float focusX;
    private float focusY;
    private long focusTime;

    public DetectionOverlay(Context context) {
        this(context, null);
    }

    public DetectionOverlay(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        boxPaint.setStyle(Paint.Style.STROKE);
        boxPaint.setStrokeWidth(2.5f * density);
        boxPaint.setColor(Color.rgb(45, 212, 191));
        chipPaint.setColor(Color.rgb(45, 212, 191));
        textPaint.setTextSize(12f * density);
        textPaint.setColor(Color.rgb(4, 33, 26));
        textPaint.setFakeBoldText(true);

        guidePaint.setStyle(Paint.Style.STROKE);
        guidePaint.setStrokeWidth(1.5f * density);
        guidePaint.setColor(0x99FFFFFF);
        guidePaint.setPathEffect(new android.graphics.DashPathEffect(
                new float[]{8f * density, 6f * density}, 0f));

        focusPaint.setStyle(Paint.Style.STROKE);
        focusPaint.setStrokeWidth(2f * density);
        focusPaint.setColor(Color.rgb(45, 212, 191));
    }

    /** 区域/越线统计的参考线是否显示 */
    public void setStatistics(boolean roi, boolean line) {
        roiEnabled = roi;
        lineEnabled = line;
        invalidate();
    }

    /** 前置相机预览被 HAL 水平镜像，叠加框要按镜像后的画面绘制 */
    public void setMirrored(boolean value) {
        if (mirrored != value) {
            mirrored = value;
            invalidate();
        }
    }

    /** 竖屏时镜像轴会跟着旋转 90°，变成上下翻转 */
    public void setMirroredVertical(boolean value) {
        if (mirroredVertical != value) {
            mirroredVertical = value;
            invalidate();
        }
    }

    /** 点击对焦的落点反馈（view 坐标） */
    public void showFocus(float x, float y) {
        focusX = x;
        focusY = y;
        focusTime = android.os.SystemClock.uptimeMillis();
        invalidate();
    }

    public void setResults(List<Track> results, int width, int height) {
        tracks = results == null ? Collections.emptyList() : results;
        sourceWidth = width;
        sourceHeight = height;
        invalidate();
    }

    public void clear() {
        tracks = Collections.emptyList();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        reservedAreas.clear();
        // 左上：标题 + 状态行 + 在线计数
        reservedAreas.add(new RectF(0f, 0f, 240f * density, 106f * density));
        // 右上：设置 + 模式切换两个按钮
        reservedAreas.add(new RectF(w - 160f * density, 0f, w, 96f * density));
        if (h > w) {
            // 竖屏：快门移到底部居中
            reservedAreas.add(new RectF(w / 2f - 46f * density, h - 106f * density,
                    w / 2f + 46f * density, h));
        } else {
            // 横屏：快门落在右手拇指区，竖向居中
            reservedAreas.add(new RectF(w - 96f * density, h / 2f - 46f * density,
                    w, h / 2f + 46f * density));
        }
        // 左下：端侧推理提示
        reservedAreas.add(new RectF(0f, h - 56f * density, 230f * density, h));
        // 右下：相册按钮
        reservedAreas.add(new RectF(w - 96f * density, h - 96f * density, w, h));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float scale = 1f;
        float offsetX = 0f;
        float offsetY = 0f;
        if (sourceWidth > 0 && sourceHeight > 0) {
            scale = Math.max((float) getWidth() / sourceWidth,
                    (float) getHeight() / sourceHeight);
            offsetX = (getWidth() - sourceWidth * scale) / 2f;
            offsetY = (getHeight() - sourceHeight * scale) / 2f;
        }
        // 统计参考线不依赖检测结果，先画
        if (lineEnabled && sourceWidth > 0) {
            float y = offsetY + sourceHeight * 0.5f * scale;
            canvas.drawLine(offsetX, y, offsetX + sourceWidth * scale, y, guidePaint);
        }
        if (roiEnabled && sourceWidth > 0) {
            canvas.drawRect(offsetX + sourceWidth * 0.2f * scale,
                    offsetY + sourceHeight * 0.2f * scale,
                    offsetX + sourceWidth * 0.8f * scale,
                    offsetY + sourceHeight * 0.8f * scale, guidePaint);
        }
        if (tracks.isEmpty() || sourceWidth <= 0 || sourceHeight <= 0) {
            drawFocusRing(canvas);
            return;
        }

        placedChips.clear();
        placedChips.addAll(reservedAreas);
        for (Track track : tracks) {
            Detection detection = track.detection;
            float left = detection.left * scale + offsetX;
            float top = detection.top * scale + offsetY;
            float right = detection.right * scale + offsetX;
            float bottom = detection.bottom * scale + offsetY;
            if (mirrored) {
                float mirroredLeft = getWidth() - right;
                float mirroredRight = getWidth() - left;
                left = mirroredLeft;
                right = mirroredRight;
            }
            if (mirroredVertical) {
                float mirroredTop = getHeight() - bottom;
                float mirroredBottom = getHeight() - top;
                top = mirroredTop;
                bottom = mirroredBottom;
            }
            if (right <= left || bottom <= top) {
                continue;
            }
            canvas.drawRect(left, top, right, bottom, boxPaint);

            String label = String.format(Locale.US, "%s#%d %.0f%%", detection.label,
                    track.id, detection.score * 100f);
            float padH = 6f * density;
            float padV = 3f * density;
            float textWidth = textPaint.measureText(label);
            float chipHeight = textPaint.getTextSize() + padV * 2f;
            float chipWidth = textWidth + padH * 2f;
            float chipLeft = Math.max(0f, Math.min(left, getWidth() - chipWidth));
            float chipTop = top - chipHeight - 2f * density;
            if (chipTop < 0f) {
                chipTop = top + 2f * density;
            }
            RectF chip = new RectF(chipLeft, chipTop, chipLeft + chipWidth,
                    chipTop + chipHeight);
            for (int guard = 0; guard < 6; guard++) {
                boolean overlapped = false;
                for (RectF other : placedChips) {
                    if (RectF.intersects(chip, other)) {
                        overlapped = true;
                        break;
                    }
                }
                if (!overlapped) {
                    break;
                }
                chip.offset(0f, chipHeight + 2f * density);
                if (chip.bottom > getHeight()) {
                    chip.offset(0f, getHeight() - chip.bottom);
                    break;
                }
            }
            placedChips.add(chip);
            canvas.drawRoundRect(chip, chipHeight / 2f, chipHeight / 2f, chipPaint);
            canvas.drawText(label, chip.left + padH,
                    chip.top + padV + textPaint.getTextSize() * 0.82f, textPaint);
        }
        drawFocusRing(canvas);
    }

    /** 点击对焦的收缩圆环，600ms 后自动消失 */
    private void drawFocusRing(Canvas canvas) {
        if (focusTime == 0) {
            return;
        }
        long elapsed = android.os.SystemClock.uptimeMillis() - focusTime;
        if (elapsed > 600) {
            focusTime = 0;
            return;
        }
        float progress = elapsed / 600f;
        focusPaint.setAlpha((int) (255 * (1f - progress)));
        canvas.drawCircle(focusX, focusY, (34f - 12f * progress) * density, focusPaint);
        postInvalidateOnAnimation();
    }
}
