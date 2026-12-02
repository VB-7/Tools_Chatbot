package com.norvex.komik;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;

import androidx.appcompat.widget.AppCompatImageView;

/**
 * ImageView tepat: pinch-zoom + drag + double-tap toggle, batas tepi dikunci.
 * Dipakai slider baca komik (satu tangan, tanpa lib luar).
 */
public class ZoomImageView extends AppCompatImageView {

    private final Matrix matrix = new Matrix();
    private final float[] m = new float[9];
    private float minScale = 1f;
    private float maxScale = 6f;
    private final PointF last = new PointF();
    private int viewW, viewH;
    private float dX, dY;
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private int activePointer = -1;

    public ZoomImageView(Context ctx) { this(ctx, null); }

    public ZoomImageView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        setScaleType(ScaleType.MATRIX);
        scaleDetector = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                float cur = getScale();
                float next = cur * factor;
                if (next < minScale) factor = minScale / cur;
                if (next > maxScale) factor = maxScale / cur;
                matrix.postScale(factor, factor, detector.getFocusX(), detector.getFocusY());
                fixBounds();
                setImageMatrix(matrix);
                return true;
            }
        });
        gestureDetector = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDoubleTap(MotionEvent e) {
                float cur = getScale();
                float target = cur > minScale * 1.5f ? minScale : minScale * 3f;
                float f = target / cur;
                matrix.postScale(f, f, e.getX(), e.getY());
                fixBounds();
                setImageMatrix(matrix);
                return true;
            }
        });
        setOnTouchListener((v, e) -> {
            scaleDetector.onTouchEvent(e);
            gestureDetector.onTouchEvent(e);
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                last.set(e.getX(), e.getY());
                activePointer = e.getPointerId(0);
                dX = dY = 0;
            } else if (action == MotionEvent.ACTION_MOVE && !scaleDetector.isInProgress()) {
                int idx = e.findPointerIndex(activePointer);
                if (idx >= 0) {
                    float x = e.getX(idx), y = e.getY(idx);
                    float dx = x - last.x, dy = y - last.y;
                    dX += Math.abs(dx); dY += Math.abs(dy);
                    if (getScale() > minScale + 0.01f) {
                        matrix.postTranslate(dx, dy);
                        fixBounds();
                        setImageMatrix(matrix);
                    }
                    last.set(x, y);
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                activePointer = -1;
                // tap tanpa gerak = serahkan ke click listener (next page)
                if (dX < 8 && dY < 8) {
                    // jangan consume, biarkan performClick
                    v.performClick();
                }
            } else if (action == MotionEvent.ACTION_POINTER_UP) {
                int idx = e.getActionIndex();
                if (e.getPointerId(idx) == activePointer && e.getPointerCount() > 1) {
                    int ni = idx == 0 ? 1 : 0;
                    last.set(e.getX(ni), e.getY(ni));
                    activePointer = e.getPointerId(ni);
                }
            }
            // consume hanya bila sedang zoom agar ViewPager2 tetap bisa swipe saat minScale
            return getScale() > minScale + 0.01f;
        });
    }

    private float getScale() {
        matrix.getValues(m);
        return m[Matrix.MSCALE_X];
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        viewW = r - l; viewH = b - t;
        fitCenter();
    }

    @Override
    public void setImageDrawable(Drawable d) {
        super.setImageDrawable(d);
        fitCenter();
    }

    private void fitCenter() {
        Drawable d = getDrawable();
        if (d == null || viewW == 0 || viewH == 0) return;
        float dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
        if (dw <= 0 || dh <= 0) return;
        matrix.reset();
        float scale = Math.min(viewW / dw, viewH / dh);
        minScale = scale;
        matrix.postScale(scale, scale);
        matrix.postTranslate((viewW - dw * scale) / 2f, (viewH - dh * scale) / 2f);
        setImageMatrix(matrix);
    }

    private void fixBounds() {
        Drawable d = getDrawable();
        if (d == null) return;
        matrix.getValues(m);
        float scale = m[Matrix.MSCALE_X];
        float dw = d.getIntrinsicWidth() * scale;
        float dh = d.getIntrinsicHeight() * scale;
        float tx = m[Matrix.MTRANS_X], ty = m[Matrix.MTRANS_Y];
        float fixX = 0, fixY = 0;
        if (dw <= viewW) fixX = (viewW - dw) / 2f - tx;
        else if (tx > 0) fixX = -tx;
        else if (tx + dw < viewW) fixX = viewW - dw - tx;
        if (dh <= viewH) fixY = (viewH - dh) / 2f - ty;
        else if (ty > 0) fixY = -ty;
        else if (ty + dh < viewH) fixY = viewH - dh - ty;
        if (fixX != 0 || fixY != 0) matrix.postTranslate(fixX, fixY);
    }

    public void resetZoom() {
        fitCenter();
    }
}
