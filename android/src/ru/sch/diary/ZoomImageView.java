package ru.sch.diary;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;

/** Картинка с масштабом: щипок, двойное нажатие и перетаскивание. */
final class ZoomImageView extends ImageView {

    private static final float MAX_SCALE = 4f;

    private final Matrix matrix = new Matrix();
    private final RectF rect = new RectF();
    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private float scale = 1f;
    private float lastX, lastY;
    private boolean dragging;

    ZoomImageView(Context c) {
        super(c);
        setScaleType(ScaleType.MATRIX);
        setClickable(true);
        scaleDetector = new ScaleGestureDetector(c,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override public boolean onScale(ScaleGestureDetector d) {
                        float factor = d.getScaleFactor();
                        float next = Math.max(1f, Math.min(MAX_SCALE, scale * factor));
                        factor = next / scale;
                        if (Math.abs(factor - 1f) > 0.0001f) {
                            matrix.postScale(factor, factor, d.getFocusX(), d.getFocusY());
                            scale = next;
                            fixBounds();
                            setImageMatrix(matrix);
                        }
                        return true;
                    }
                });
        gestureDetector = new GestureDetector(c,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDoubleTap(MotionEvent e) {
                        float next = scale > 1.5f ? 1f : 2.5f;
                        float factor = next / scale;
                        matrix.postScale(factor, factor, e.getX(), e.getY());
                        scale = next;
                        fixBounds();
                        setImageMatrix(matrix);
                        return true;
                    }

                    @Override public boolean onDown(MotionEvent e) {
                        return true;
                    }
                });
    }

    @Override public void setImageBitmap(Bitmap bm) {
        super.setImageBitmap(bm);
        reset();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        reset();
    }

    /** Вписать картинку в экран по центру. */
    private void reset() {
        Drawable d = getDrawable();
        if (d == null || getWidth() == 0 || getHeight() == 0) return;
        float vw = getWidth(), vh = getHeight();
        float dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
        if (dw <= 0 || dh <= 0) return;
        float s = Math.min(vw / dw, vh / dh);
        float dx = (vw - dw * s) / 2f;
        float dy = (vh - dh * s) / 2f;
        matrix.reset();
        matrix.postScale(s, s);
        matrix.postTranslate(dx, dy);
        scale = 1f;
        setImageMatrix(matrix);
    }

    /** Не даёт утащить картинку за край и центрирует, если она меньше экрана. */
    private void fixBounds() {
        Drawable d = getDrawable();
        if (d == null) return;
        float vw = getWidth(), vh = getHeight();
        rect.set(0, 0, d.getIntrinsicWidth(), d.getIntrinsicHeight());
        matrix.mapRect(rect);
        float dx = 0f, dy = 0f;
        if (rect.width() <= vw) {
            dx = (vw - rect.width()) / 2f - rect.left;
        } else if (rect.left > 0f) {
            dx = -rect.left;
        } else if (rect.right < vw) {
            dx = vw - rect.right;
        }
        if (rect.height() <= vh) {
            dy = (vh - rect.height()) / 2f - rect.top;
        } else if (rect.top > 0f) {
            dy = -rect.top;
        } else if (rect.bottom < vh) {
            dy = vh - rect.bottom;
        }
        if (dx != 0f || dy != 0f) matrix.postTranslate(dx, dy);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        scaleDetector.onTouchEvent(e);
        gestureDetector.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                lastX = e.getX();
                lastY = e.getY();
                dragging = true;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                dragging = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (dragging && !scaleDetector.isInProgress() && scale > 1f
                        && e.getPointerCount() == 1) {
                    float x = e.getX(), y = e.getY();
                    matrix.postTranslate(x - lastX, y - lastY);
                    fixBounds();
                    setImageMatrix(matrix);
                    lastX = x;
                    lastY = y;
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                break;
        }
        return true;
    }
}
