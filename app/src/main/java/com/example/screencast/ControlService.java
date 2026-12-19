package com.example.screencast;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;

/** Выполняет нажатия, свайпы и системные кнопки на телефоне-источнике. */
public class ControlService extends AccessibilityService {
    static volatile ControlService inst;

    private final Handler h = new Handler(Looper.getMainLooper());
    private GestureDescription.StrokeDescription cur;
    private boolean active, busy, ending;
    private float lx, ly, px, py;
    private long lastDispatch;
    private int session = 0;

    @Override
    protected void onServiceConnected() {
        inst = this;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        inst = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    void global(int action) {
        performGlobalAction(action);
    }

    /** action: 0 = палец вниз, 1 = движение, 2 = палец вверх. Координаты в пикселях. */
    void touch(final int action, final float x, final float y) {
        h.post(() -> {
            switch (action) {
                case 0: {
                    session++;
                    active = true;
                    ending = false;
                    busy = true;
                    lx = px = x;
                    ly = py = y;
                    lastDispatch = SystemClock.uptimeMillis();
                    Path p = new Path();
                    p.moveTo(x, y);
                    cur = new GestureDescription.StrokeDescription(p, 0, 50, true);
                    run(cur);
                    break;
                }
                case 1:
                    if (active) {
                        px = x;
                        py = y;
                        flush();
                    }
                    break;
                case 2:
                    if (active) {
                        px = x;
                        py = y;
                        ending = true;
                        flush();
                    }
                    break;
            }
        });
    }

    private void flush() {
        if (!active || busy) return;
        boolean move = px != lx || py != ly;
        if (!move && !ending) return;

        Path p = new Path();
        p.moveTo(lx, ly);
        if (move) p.lineTo(px, py);

        long now = SystemClock.uptimeMillis();
        long dur = Math.max(5, Math.min(80, now - lastDispatch));
        try {
            cur = cur.continueStroke(p, 0, dur, !ending);
        } catch (Exception e) {
            active = false;
            return;
        }
        lx = px;
        ly = py;
        lastDispatch = now;
        busy = true;
        if (ending) active = false;
        run(cur);
    }

    private void run(GestureDescription.StrokeDescription s) {
        final int id = session;
        boolean ok;
        try {
            ok = dispatchGesture(new GestureDescription.Builder().addStroke(s).build(),
                    new GestureResultCallback() {
                        @Override
                        public void onCompleted(GestureDescription g) {
                            if (id != session) return;
                            busy = false;
                            flush();
                        }

                        @Override
                        public void onCancelled(GestureDescription g) {
                            if (id != session) return;
                            busy = false;
                            active = false;
                        }
                    }, h);
        } catch (Exception e) {
            ok = false;
        }
        if (!ok) {
            busy = false;
            active = false;
        }
    }
}
