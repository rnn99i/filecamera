package com.filecamera.apk;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 变焦滑轨：在相机底部变焦胶囊里同时提供「档位刻度」和「可拖动连续变焦」。
 *
 * <ul>
 *   <li>档位文字（0.5x / 1x / 2x ...）保留点击直达；</li>
 *   <li>在滑轨任意位置按下并左右拖动，即可连续变焦，手感对齐系统相机；</li>
 *   <li>松手时距离某个档位足够近会磁吸到该档位，否则停在当前位置；</li>
 *   <li>刻度按对数（log zoom）均匀分布，低倍率段更细腻，高倍率段不被 10x→100x 拉得没法点。</li>
 * </ul>
 */
public class ZoomSliderView extends View {

    /** 变焦回调：拖动中连续回调 onZoomChanging，松手/点击档位落定后回调 onZoomChangeEnd。 */
    public interface OnZoomChangeListener {
        void onZoomChanging(float zoom);

        void onZoomChangeEnd(float zoom);
    }

    /** 松手磁吸阈值：距离最近档位的对数刻度比例小于该值就吸附过去。 */
    private static final float SNAP_THRESHOLD = 0.05f;

    private final List<Float> stops = new ArrayList<>();
    private float minZoom = 1f;
    private float maxZoom = 1f;
    private float currentZoom = 1f;
    @Nullable
    private OnZoomChangeListener listener;

    private final Paint railPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint activePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint selectedTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final float density;
    private final int touchSlop;

    private int activePointerId = -1;
    private float downX = 0f;
    private boolean dragging = false;
    /** 按下时命中的档位（松手前未拖动则视为点击该档位），-1 表示没有命中。 */
    private float pressedStop = -1f;

    public ZoomSliderView(Context context) {
        this(context, null);
    }

    public ZoomSliderView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public ZoomSliderView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        density = getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();

        railPaint.setColor(0x4DFFFFFF);
        railPaint.setStrokeWidth(dp(3f));
        railPaint.setStrokeCap(Paint.Cap.ROUND);

        activePaint.setColor(0xFFFF9800);
        activePaint.setStrokeWidth(dp(3f));
        activePaint.setStrokeCap(Paint.Cap.ROUND);

        tickPaint.setColor(0x99FFFFFF);
        tickPaint.setStrokeWidth(dp(1.5f));

        thumbPaint.setColor(0xFFFF9800);
        thumbStrokePaint.setColor(0xFFFFFFFF);
        thumbStrokePaint.setStyle(Paint.Style.STROKE);
        thumbStrokePaint.setStrokeWidth(dp(1.6f));

        textPaint.setColor(0xCCF5F5F5);
        textPaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f,
                getResources().getDisplayMetrics()));
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        textPaint.setShadowLayer(dp(2f), 0f, dp(1f), 0x99000000);

        selectedTextPaint.set(textPaint);
        selectedTextPaint.setColor(0xFFFF9800);
    }

    private float dp(float value) {
        return value * density;
    }

    public void setOnZoomChangeListener(@Nullable OnZoomChangeListener l) {
        listener = l;
    }

    /**
     * 设置档位与变焦范围（每次镜头变化/刷新浮层时调用）。
     *
     * @param newStops 可用档位（升序）
     * @param min      逻辑最小倍率
     * @param max      逻辑最大倍率
     * @param current  当前倍率
     */
    public void setZoomConfig(List<Float> newStops, float min, float max, float current) {
        stops.clear();
        if (newStops != null) stops.addAll(newStops);
        minZoom = Math.max(0.01f, min);
        maxZoom = Math.max(minZoom, max);
        currentZoom = clamp(current);
        invalidate();
    }

    /** 外部（捏合缩放、切镜头等）更新当前倍率时同步游标位置。 */
    public void setCurrentZoom(float zoom) {
        float clamped = clamp(zoom);
        if (Math.abs(clamped - currentZoom) > 0.0001f) {
            currentZoom = clamped;
            invalidate();
        }
    }

    private float clamp(float zoom) {
        return Math.max(minZoom, Math.min(maxZoom, zoom));
    }

    // region --- 对数刻度映射 ---

    private float contentLeft() {
        return getPaddingLeft() + dp(16f);
    }

    private float contentRight() {
        return getWidth() - getPaddingRight() - dp(16f);
    }

    private float trackY() {
        return getHeight() * 0.30f;
    }

    private float labelBaselineY() {
        return getHeight() * 0.80f;
    }

    /** zoom → 0..1 的对数刻度位置。 */
    private float zoomToT(float zoom) {
        if (maxZoom <= minZoom + 0.001f) return 0f;
        double t = Math.log(zoom / minZoom) / Math.log(maxZoom / minZoom);
        return (float) Math.max(0, Math.min(1, t));
    }

    /** 0..1 对数刻度 → zoom。 */
    private float tToZoom(float t) {
        float tc = Math.max(0f, Math.min(1f, t));
        return (float) (minZoom * Math.pow(maxZoom / minZoom, tc));
    }

    private float xForZoom(float zoom) {
        return contentLeft() + zoomToT(zoom) * (contentRight() - contentLeft());
    }

    private float zoomForX(float x) {
        float span = contentRight() - contentLeft();
        if (span <= 0f) return currentZoom;
        return tToZoom((x - contentLeft()) / span);
    }

    // endregion

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float left = contentLeft();
        float right = contentRight();
        if (right <= left || maxZoom <= minZoom + 0.001f) return;

        float ty = trackY();
        float tx = xForZoom(currentZoom);

        // 轨道底线 + 已选段
        canvas.drawLine(left, ty, right, ty, railPaint);
        if (tx > left + 0.5f) {
            canvas.drawLine(left, ty, tx, ty, activePaint);
        }

        // 档位刻度与文字
        for (int i = 0; i < stops.size(); i++) {
            float stop = stops.get(i);
            float sx = xForZoom(stop);
            canvas.drawLine(sx, ty - dp(4f), sx, ty + dp(4f), tickPaint);
            boolean selected = Math.abs(zoomToT(stop) - zoomToT(currentZoom)) < 0.02f;
            canvas.drawText(formatZoom(stop), sx, labelBaselineY(),
                    selected ? selectedTextPaint : textPaint);
        }

        // 当前倍率游标（按下拖动时略放大）
        float radius = dp(7f) * (dragging ? 1.2f : 1f);
        canvas.drawCircle(tx, ty, radius, thumbPaint);
        canvas.drawCircle(tx, ty, radius, thumbStrokePaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (maxZoom <= minZoom + 0.001f) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                activePointerId = event.getPointerId(0);
                downX = event.getX();
                dragging = false;
                pressedStop = hitTestStop(downX);
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                int index = event.findPointerIndex(activePointerId);
                if (index < 0) return true;
                float x = event.getX(index);
                if (!dragging && Math.abs(x - downX) > touchSlop) {
                    dragging = true;
                    pressedStop = -1f;
                    invalidate();
                }
                if (dragging) {
                    float z = zoomForX(x);
                    if (Math.abs(z - currentZoom) > 0.0001f) {
                        currentZoom = z;
                        invalidate();
                        if (listener != null) listener.onZoomChanging(z);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                int index = event.findPointerIndex(activePointerId);
                float x = index >= 0 ? event.getX(index) : event.getX();
                if (dragging) {
                    float z = snapToNearestStop(zoomForX(x));
                    dragging = false;
                    activePointerId = -1;
                    currentZoom = clamp(z);
                    invalidate();
                    if (listener != null) listener.onZoomChangeEnd(currentZoom);
                    performClick();
                } else if (pressedStop > 0f) {
                    float z = pressedStop;
                    pressedStop = -1f;
                    activePointerId = -1;
                    currentZoom = clamp(z);
                    invalidate();
                    if (listener != null) listener.onZoomChangeEnd(currentZoom);
                    performClick();
                } else {
                    activePointerId = -1;
                }
                pressedStop = -1f;
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                boolean wasDragging = dragging;
                dragging = false;
                pressedStop = -1f;
                activePointerId = -1;
                invalidate();
                if (wasDragging && listener != null) listener.onZoomChangeEnd(currentZoom);
                return true;
            }
        }
        return super.onTouchEvent(event);
    }

    /** 命中的档位（按 x 距离判定，容差 ±16dp）。 */
    private float hitTestStop(float x) {
        float best = -1f;
        float bestDx = Float.MAX_VALUE;
        for (int i = 0; i < stops.size(); i++) {
            float s = stops.get(i);
            float dx = Math.abs(x - xForZoom(s));
            if (dx <= dp(16f) && dx < bestDx) {
                bestDx = dx;
                best = s;
            }
        }
        return best;
    }

    /** 松手时靠近某个档位就吸附过去（对数刻度下判定）。 */
    private float snapToNearestStop(float zoom) {
        float tz = zoomToT(zoom);
        float best = zoom;
        float bestDist = SNAP_THRESHOLD;
        for (int i = 0; i < stops.size(); i++) {
            float s = stops.get(i);
            float d = Math.abs(zoomToT(s) - tz);
            if (d < bestDist) {
                bestDist = d;
                best = s;
            }
        }
        return best;
    }

    /** 1.0 -> "1x"，0.6 -> "0.6x"，1.25 -> "1.3x"（与变焦按钮文案一致）。 */
    private static String formatZoom(float ratio) {
        return String.format(Locale.getDefault(), "%.1fx", ratio).replace(".0x", "x");
    }
}
