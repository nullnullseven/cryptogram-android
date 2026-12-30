package org.cryptogram;

import static org.cryptogram.Lang.t;
import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.ui.Components.LayoutHelper;

import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

final class PictureViewer extends Dialog {

    private static final float MAX_ZOOM = 6f, TAP_ZOOM = 2.5f;

    private final Pictures pictures;
    private final List<String> list;
    private final int side;
    private final HashSet<Integer> loading = new HashSet<>(), failed = new HashSet<>();
    private final Screen screen;
    private final TextView status, counter;
    private volatile int number;

    PictureViewer(Context context, Pictures pictures, List<String> list, int number, int side) {
        super(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        this.pictures = pictures;
        this.list = list;
        this.number = number;
        this.side = side;
        final FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(0xFF000000);
        screen = new Screen(context);
        frame.addView(screen, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        status = text(context, 16);
        frame.addView(status, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
        counter = text(context, 16);
        final int top = (int) (AndroidUtilities.statusBarHeight / AndroidUtilities.density) + 8;
        frame.addView(counter, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 48, Gravity.TOP | Gravity.LEFT, 12, top, 0, 0));
        final TextView close = text(context, 24);
        close.setText("✕");
        close.setContentDescription(LocaleController.getString(R.string.Close));
        close.setOnClickListener(v -> dismiss());
        frame.addView(close, LayoutHelper.createFrame(48, 48, Gravity.TOP | Gravity.RIGHT, 0, top, 12, 0));
        setContentView(frame);
    }

    private static TextView text(Context context, int size) {
        final TextView view = new TextView(context);
        view.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
        view.setTextColor(0xFFFFFFFF);
        view.setShadowLayer(dp(3), 0, 0, 0xFF000000);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(8), 0, dp(8), 0);
        return view;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!SharedConfig.passcodeHash.isEmpty() && !SharedConfig.allowScreenCapture) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    @Override
    public void show() {
        Duress.opened(this);
        super.show();
        open(number);
    }

    @Override
    public void dismiss() {
        pictures.forgetBig();
        super.dismiss();
    }

    private void open(int next) {
        number = next;
        screen.set(null);
        update();
    }

    private void step(int by) {
        if (list.size() > 1) {
            open((number + by + list.size()) % list.size());
        }
    }

    static boolean isWhole(int width, int height, int side) {
        return Math.max(width, height) < side - 2;
    }

    private void update() {
        final String address = list.get(number);
        final Bitmap small = pictures.ready(address), big = pictures.readyBig(address);
        final Bitmap best = big != null ? big : small;
        if (best != null && best != screen.picture) {
            screen.set(best);
        }
        counter.setText(list.size() > 1 ? (number + 1) + " / " + list.size() : "");
        final boolean enough = big != null || small != null && isWhole(small.getWidth(), small.getHeight(), side);
        status.setVisibility(best == null ? View.VISIBLE : View.GONE);
        status.setText(t(failed.contains(number) ? "pic.again" : "feed.loading"));
        final int wanted = number;
        if (enough || failed.contains(wanted) || !loading.add(wanted)) {
            return;
        }
        final AtomicBoolean tried = new AtomicBoolean();
        pictures.loadBig(address, () -> {
            tried.set(isShowing() && number == wanted);
            return tried.get();
        }, bitmap -> {
            loading.remove(wanted);
            if (bitmap == null && tried.get()) {
                failed.add(wanted);
            }
            if (isShowing()) {
                update();
            }
        });
    }

    private final class Screen extends View {

        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final Matrix matrix = new Matrix();
        private final ScaleGestureDetector scales;
        private final GestureDetector gestures;
        private Bitmap picture;
        private float zoom = 1f, moveX, moveY;
        private boolean pinched;

        Screen(Context context) {
            super(context);
            scales = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(ScaleGestureDetector detector) {
                    pinched = true;
                    zoomTo(zoom * detector.getScaleFactor(), detector.getFocusX(), detector.getFocusY());
                    return true;
                }
            });
            gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onDown(MotionEvent e) {
                    return true;
                }

                @Override
                public boolean onSingleTapConfirmed(MotionEvent e) {
                    if (picture == null && failed.remove(number)) {
                        update();
                    }
                    return true;
                }

                @Override
                public boolean onDoubleTap(MotionEvent e) {
                    zoomTo(zoom > 1.05f ? 1f : TAP_ZOOM, e.getX(), e.getY());
                    return true;
                }

                @Override
                public boolean onScroll(MotionEvent from, MotionEvent to, float x, float y) {
                    if (zoom > 1f) {
                        moveX -= x;
                        moveY -= y;
                        place();
                    }
                    return true;
                }

                @Override
                public boolean onFling(MotionEvent from, MotionEvent to, float x, float y) {
                    if (zoom <= 1.05f && !pinched && Math.abs(x) > Math.abs(y) && Math.abs(x) > dp(300)) {
                        step(x < 0 ? 1 : -1);
                    }
                    return true;
                }
            });
        }

        void set(Bitmap bitmap) {
            if (picture == null || bitmap == null) {
                zoom = 1f;
                moveX = moveY = 0;
            }
            picture = bitmap;
            place();
        }

        private float fit() {
            return Math.min(getWidth() / (float) picture.getWidth(), getHeight() / (float) picture.getHeight());
        }

        private void zoomTo(float wanted, float x, float y) {
            if (picture == null) {
                return;
            }
            final float next = Math.max(1f, Math.min(MAX_ZOOM, wanted)), by = next / zoom;
            final float centerX = x - getWidth() / 2f, centerY = y - getHeight() / 2f;
            moveX = centerX - (centerX - moveX) * by;
            moveY = centerY - (centerY - moveY) * by;
            zoom = next;
            place();
        }

        private void place() {
            if (picture != null && getWidth() > 0) {
                final float spareX = Math.max(0, (picture.getWidth() * fit() * zoom - getWidth()) / 2f);
                final float spareY = Math.max(0, (picture.getHeight() * fit() * zoom - getHeight()) / 2f);
                moveX = Math.max(-spareX, Math.min(spareX, moveX));
                moveY = Math.max(-spareY, Math.min(spareY, moveY));
            }
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            place();
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                pinched = false;
            }
            scales.onTouchEvent(event);
            if (!scales.isInProgress()) {
                gestures.onTouchEvent(event);
            }
            return true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (picture == null) {
                return;
            }
            final float scale = fit() * zoom;
            matrix.setScale(scale, scale);
            matrix.postTranslate((getWidth() - picture.getWidth() * scale) / 2f + moveX, (getHeight() - picture.getHeight() * scale) / 2f + moveY);
            canvas.drawBitmap(picture, matrix, paint);
        }
    }
}
