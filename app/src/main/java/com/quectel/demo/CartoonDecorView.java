package com.quectel.demo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.Nullable;

/**
 * 卡通模式的装饰层：漫画分镜边框 + 四周暗角 + 闪烁贴纸 + 台词气泡。
 * 静态部分（暗角/边框/贴纸）预渲染成位图，每帧只做一次 blit + 气泡，
 * 避免整屏渐变和文字每帧重绘拖慢取景。
 */
public class CartoonDecorView extends View {

    private static final int[] BUBBLE_TEXT_RES = {
            R.string.cartoon_bubble_1, R.string.cartoon_bubble_2,
            R.string.cartoon_bubble_3, R.string.cartoon_bubble_4,
            R.string.cartoon_bubble_5, R.string.cartoon_bubble_6,
            R.string.cartoon_bubble_7, R.string.cartoon_bubble_8,
            R.string.cartoon_bubble_9, R.string.cartoon_bubble_10,
            R.string.cartoon_bubble_11, R.string.cartoon_bubble_12,
            R.string.cartoon_bubble_13, R.string.cartoon_bubble_14,
            R.string.cartoon_bubble_15, R.string.cartoon_bubble_16
    };
    private final String[] bubbleTexts;
    /** 贴纸位置（相对宽高比例）与内容 */
    private static final float[] SPARKLE_X = {0.14f, 0.86f, 0.07f, 0.92f, 0.24f, 0.76f};
    private static final float[] SPARKLE_Y = {0.24f, 0.19f, 0.66f, 0.58f, 0.86f, 0.80f};
    private static final String[] SPARKLE_TEXT = {"✨", "⭐", "💖", "✨", "⭐", "💖"};

    private static final float BUBBLE_DEFAULT_X = 0.50f;
    private static final float BUBBLE_DEFAULT_Y = 0.30f;
    /** 主体占比低于该值认为画面里没有主体，气泡回到默认位置 */
    private static final float SUBJECT_MIN_RATIO = 0.01f;
    /** 气泡尾巴朝向（指向主体） */
    private static final int TAIL_DOWN = 0;
    private static final int TAIL_UP = 1;
    private static final int TAIL_LEFT = 2;
    private static final int TAIL_RIGHT = 3;

    /** 主体（肤色区域）归一化外接框与占比，由卡通帧回传；占比 0 表示没有明显主体 */
    private volatile float subjectLeft;
    private volatile float subjectTop;
    private volatile float subjectRight;
    private volatile float subjectBottom;
    private volatile float subjectRatio;
    /** 当前气泡锚点（像素），向目标锚点平滑移动，避免位置跳变 */
    private float bubbleCx = -1f;
    private float bubbleCy = -1f;

    private final Paint blitPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint bubblePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bubbleTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sparklePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Path bubblePath = new Path();
    private final float density;
    private final long startTime = android.os.SystemClock.uptimeMillis();
    private boolean running;
    /** 暗角 + 边框 + 贴纸底图（静态） */
    private Bitmap backdrop;
    /** 每个贴纸预渲染成小图，闪烁只改 alpha */
    private Bitmap[] sparkleBitmaps;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            invalidate();
            if (running) {
                postDelayed(this, 100);
            }
        }
    };

    public CartoonDecorView(Context context) {
        this(context, null);
    }

    public CartoonDecorView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        bubbleTexts = new String[BUBBLE_TEXT_RES.length];
        for (int i = 0; i < BUBBLE_TEXT_RES.length; i++) {
            bubbleTexts[i] = context.getString(BUBBLE_TEXT_RES[i]);
        }
        bubblePaint.setColor(0xF2FFFFFF);
        bubbleTextPaint.setTextSize(14f * density);
        bubbleTextPaint.setTextAlign(Paint.Align.CENTER);
        bubbleTextPaint.setColor(Color.rgb(30, 30, 36));
        bubbleTextPaint.setFakeBoldText(true);
    }

    public void start() {
        if (!running) {
            running = true;
            bubbleCx = -1f;
            bubbleCy = -1f;
            subjectLeft = 0f;
            subjectTop = 0f;
            subjectRight = 0f;
            subjectBottom = 0f;
            subjectRatio = 0f;
            removeCallbacks(tick);
            post(tick);
        }
    }

    public void stop() {
        running = false;
        removeCallbacks(tick);
    }

    /** 由卡通帧回传的主体外接框（归一化 0..1）与肤色占比，用于气泡跟随 */
    public void setSubject(float left, float top, float right, float bottom, float ratio) {
        subjectLeft = left;
        subjectTop = top;
        subjectRight = right;
        subjectBottom = bottom;
        subjectRatio = ratio;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) {
            return;
        }
        if (backdrop != null) {
            backdrop.recycle();
            backdrop = null;
        }
        if (sparkleBitmaps != null) {
            for (Bitmap bitmap : sparkleBitmaps) {
                bitmap.recycle();
            }
            sparkleBitmaps = null;
        }
        buildBackdrop(w, h);
        buildSparkles();
    }

    private void buildBackdrop(int w, int h) {
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        drawBackdropLayer(new Canvas(bitmap), w, h, density);
        backdrop = bitmap;
    }

    /** 暗角 + 漫画分镜边框；取景装饰层和拍照结果共用同一套画法 */
    private static void drawBackdropLayer(Canvas canvas, float w, float h, float density) {
        // 暗角
        Paint shade = new Paint(Paint.ANTI_ALIAS_FLAG);
        shade.setShader(new RadialGradient(w / 2f, h / 2f, Math.max(w, h) * 0.62f,
                new int[]{0x00000000, 0x00000000, 0x5A000000},
                new float[]{0f, 0.62f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0f, 0f, w, h, shade);
        // 漫画分镜边框
        float inset = 10f * density;
        float radius = 18f * density;
        Paint frame = new Paint(Paint.ANTI_ALIAS_FLAG);
        frame.setStyle(Paint.Style.STROKE);
        frame.setStrokeWidth(3f * density);
        frame.setColor(0xF2FFFFFF);
        canvas.drawRoundRect(inset, inset, w - inset, h - inset, radius, radius, frame);
        Paint inner = new Paint(Paint.ANTI_ALIAS_FLAG);
        inner.setStyle(Paint.Style.STROKE);
        inner.setStrokeWidth(1.2f * density);
        inner.setColor(0x66000000);
        canvas.drawRoundRect(inset + 3f * density, inset + 3f * density,
                w - inset - 3f * density, h - inset - 3f * density, radius, radius, inner);
    }

    /**
     * 拍照结果复用取景页的静态装饰：暗角、漫画边框和闪烁贴纸。
     * 台词气泡会定时换句且跟随人脸，不作为照片内容烘进去。
     */
    public static void drawPhotoDecorations(Canvas canvas, float w, float h, float density) {
        drawBackdropLayer(canvas, w, h, density);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(26f * density);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setAlpha(235);
        Paint.FontMetrics fm = paint.getFontMetrics();
        float baselineOffset = -(fm.ascent + fm.descent) * 0.5f;
        for (int i = 0; i < SPARKLE_TEXT.length; i++) {
            canvas.drawText(SPARKLE_TEXT[i], SPARKLE_X[i] * w,
                    SPARKLE_Y[i] * h + baselineOffset, paint);
        }
    }

    private void buildSparkles() {
        sparkleBitmaps = new Bitmap[SPARKLE_TEXT.length];
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(26f * density);
        paint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < SPARKLE_TEXT.length; i++) {
            String text = SPARKLE_TEXT[i];
            float width = paint.measureText(text);
            Paint.FontMetrics fm = paint.getFontMetrics();
            int bw = Math.max(1, (int) Math.ceil(width) + 8);
            int bh = Math.max(1, (int) Math.ceil(fm.descent - fm.ascent) + 8);
            Bitmap bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawText(text, bw / 2f, -fm.ascent + 4f, paint);
            sparkleBitmaps[i] = bitmap;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        final float w = getWidth();
        final float h = getHeight();
        if (w <= 0 || h <= 0 || backdrop == null) {
            return;
        }
        final long t = android.os.SystemClock.uptimeMillis() - startTime;

        canvas.drawBitmap(backdrop, 0f, 0f, blitPaint);

        if (sparkleBitmaps != null) {
            for (int i = 0; i < sparkleBitmaps.length; i++) {
                float phase = (t % 2600L) / 2600f;
                double pulse = Math.sin((phase * 2.0 + i * 0.37) * Math.PI);
                int alpha = (int) (100 + 150 * Math.max(0.0, pulse));
                sparklePaint.setAlpha(alpha);
                Bitmap bitmap = sparkleBitmaps[i];
                canvas.drawBitmap(bitmap,
                        SPARKLE_X[i] * w - bitmap.getWidth() / 2f,
                        SPARKLE_Y[i] * h - bitmap.getHeight() / 2f, sparklePaint);
            }
        }

        // 台词气泡：每 4 秒换一句，弹出时带一点缩放
        int index = (int) ((t / 4000L) % bubbleTexts.length);
        String text = bubbleTexts[index];
        BubbleGeometry geometry = computeBubble(w, h, density, bubbleTextPaint, text,
                subjectRatio >= SUBJECT_MIN_RATIO,
                subjectLeft * w, subjectTop * h, subjectRight * w, subjectBottom * h);
        if (bubbleCx < 0f) {
            bubbleCx = geometry.cx;
            bubbleCy = geometry.cy;
        } else {
            bubbleCx += (geometry.cx - bubbleCx) * 0.12f;
            bubbleCy += (geometry.cy - bubbleCy) * 0.12f;
        }
        geometry.cx = bubbleCx;
        geometry.cy = bubbleCy;
        long phaseMs = t % 4000L;
        float pop = phaseMs < 260L ? 0.86f + 0.14f * (phaseMs / 260f) : 1f;
        canvas.save();
        canvas.scale(pop, pop, geometry.cx, geometry.cy);
        drawBubble(canvas, geometry, text, density, bubblePaint, bubbleTextPaint, bubblePath);
        canvas.restore();
    }

    /** 当前正在显示的台词，拍照时随照片一起传给结果页 */
    public String currentBubbleText() {
        long t = android.os.SystemClock.uptimeMillis() - startTime;
        return bubbleTexts[(int) ((t / 4000L) % bubbleTexts.length)];
    }

    /** 气泡的摆放结果：中心、半宽/半高、尾巴朝向 */
    private static final class BubbleGeometry {
        float cx;
        float cy;
        float halfW;
        float halfH;
        int tailDir;
    }

    /**
     * 气泡摆放：有主体时优先贴头顶上方，头顶不下就放脸的左右两侧，最后兜底下方，
     * 尾巴始终朝向主体，避免压在脸上。坐标都是像素，取景层和拍照结果共用。
     */
    private static BubbleGeometry computeBubble(float w, float h, float density,
                                                Paint textPaint, String text,
                                                boolean hasSubject,
                                                float faceLeft, float faceTop,
                                                float faceRight, float faceBottom) {
        float bubbleW = textPaint.measureText(text) + 28f * density;
        float bubbleH = 38f * density;
        final float margin = 14f * density;
        final float gap = 12f * density;
        final float halfW = bubbleW * 0.5f;
        final float halfH = bubbleH * 0.5f;
        float targetCx = w * BUBBLE_DEFAULT_X;
        float targetCy = h * BUBBLE_DEFAULT_Y;
        int tailDir = TAIL_DOWN;
        if (hasSubject) {
            final float faceCx = (faceLeft + faceRight) * 0.5f;
            final float faceCy = (faceTop + faceBottom) * 0.5f;
            final float minCy = halfH + margin;
            final float maxCy = h - halfH - margin;
            if (faceTop - gap - bubbleH >= margin) {
                targetCx = faceCx;
                targetCy = faceTop - gap - halfH;
                tailDir = TAIL_DOWN;
            } else if (faceLeft - gap - bubbleW >= margin) {
                targetCx = faceLeft - gap - halfW;
                targetCy = Math.max(minCy, Math.min(maxCy, faceCy));
                tailDir = TAIL_RIGHT;
            } else if (faceRight + gap + bubbleW <= w - margin) {
                targetCx = faceRight + gap + halfW;
                targetCy = Math.max(minCy, Math.min(maxCy, faceCy));
                tailDir = TAIL_LEFT;
            } else {
                targetCx = faceCx;
                targetCy = Math.max(minCy, Math.min(maxCy, faceBottom + gap + halfH));
                tailDir = TAIL_UP;
            }
            targetCx = Math.max(halfW + margin, Math.min(w - halfW - margin, targetCx));
        }
        BubbleGeometry geometry = new BubbleGeometry();
        geometry.cx = targetCx;
        geometry.cy = targetCy;
        geometry.halfW = halfW;
        geometry.halfH = halfH;
        geometry.tailDir = tailDir;
        return geometry;
    }

    /** 画气泡底、尾巴和文字；缩放和平滑由调用方处理 */
    private static void drawBubble(Canvas canvas, BubbleGeometry geometry, String text,
                                   float density, Paint bubblePaint, Paint textPaint,
                                   Path bubblePath) {
        final float cx = geometry.cx;
        final float cy = geometry.cy;
        final float halfW = geometry.halfW;
        final float halfH = geometry.halfH;
        bubblePath.reset();
        RectF body = new RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH);
        bubblePath.addRoundRect(body, halfH, halfH, Path.Direction.CW);
        float tailW = 8f * density;
        float tailLen = 9f * density;
        switch (geometry.tailDir) {
            case TAIL_UP:
                bubblePath.moveTo(cx - tailW, body.top + 1f);
                bubblePath.lineTo(cx + tailW, body.top + 1f);
                bubblePath.lineTo(cx, body.top - tailLen);
                break;
            case TAIL_LEFT:
                bubblePath.moveTo(body.left - 1f, cy - tailW);
                bubblePath.lineTo(body.left - 1f, cy + tailW);
                bubblePath.lineTo(body.left - tailLen, cy);
                break;
            case TAIL_RIGHT:
                bubblePath.moveTo(body.right + 1f, cy - tailW);
                bubblePath.lineTo(body.right + 1f, cy + tailW);
                bubblePath.lineTo(body.right + tailLen, cy);
                break;
            default:
                bubblePath.moveTo(cx - tailW, body.bottom - 1f);
                bubblePath.lineTo(cx + tailW, body.bottom - 1f);
                bubblePath.lineTo(cx, body.bottom + tailLen);
                break;
        }
        bubblePath.close();
        canvas.drawPath(bubblePath, bubblePaint);
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baseline = body.centerY() - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(text, cx, baseline, textPaint);
    }

    /**
     * 拍照结果：按拍照瞬间的台词和人脸位置，把与取景页同样的气泡画进照片。
     * face 为归一化的人脸框（0..1），没有检出时传 hasFace=false 用默认位置。
     */
    public static void drawPhotoBubble(Canvas canvas, float w, float h, float density,
                                       String text, boolean hasFace,
                                       float faceLeft, float faceTop,
                                       float faceRight, float faceBottom) {
        Paint bubblePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bubblePaint.setColor(0xF2FFFFFF);
        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setTextSize(14f * density);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setColor(Color.rgb(30, 30, 36));
        textPaint.setFakeBoldText(true);
        BubbleGeometry geometry = computeBubble(w, h, density, textPaint, text,
                hasFace, faceLeft * w, faceTop * h, faceRight * w, faceBottom * h);
        drawBubble(canvas, geometry, text, density, bubblePaint, textPaint, new Path());
    }
}
