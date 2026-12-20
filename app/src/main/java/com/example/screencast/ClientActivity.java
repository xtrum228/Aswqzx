package com.example.screencast;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntConsumer;

/** Пульт: показывает экран другого телефона и отправляет касания, жесты и кнопки. */
public class ClientActivity extends Activity implements SurfaceHolder.Callback {
    static final int PORT = HostService.PORT;
    static final int[] RES = {640, 960, 1280, 1600};

    private String ip;
    private SurfaceView sv;
    private FrameLayout box;
    private LinearLayout bars;
    private LinearLayout island;
    private HorizontalScrollView islandPanel;
    private TextView dot, status;
    private View homeBar;
    private SharedPreferences prefs;
    private float d;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private WifiManager.WifiLock wifiLock;

    private volatile Socket sock;
    private volatile DataOutputStream out;
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private volatile boolean alive = false;
    private Thread net;
    private Dec dec;
    private long lastKeyReq = 0;

    private int vw = 9, vh = 16;
    private int mode = 0;      // 0 вписать, 1 растянуть, 2 оригинал
    private int sx = 100, sy = 100;
    private int resLong = 1280;
    private boolean fullscreen = false;
    private boolean gestures = true;

    // жесты от краёв
    private int gz = 0;        // 0 нет, 1 низ, 2 лево, 3 право, 4 верх
    private float gx0, gy0, glx, gly;
    private long gMoveT;

    private final Runnable hidePanel = new Runnable() {
        @Override
        public void run() {
            islandPanel.setVisibility(View.GONE);
        }
    };

    private int dp(float v) {
        return Math.round(v * d);
    }

    private GradientDrawable rounded(int fill, int stroke, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        d = getResources().getDisplayMetrics().density;

        NetUtil.bindWifi(this);
        wifiLock = NetUtil.wifiLock(this);

        ip = getIntent().getStringExtra("ip");
        prefs = getSharedPreferences("cast", MODE_PRIVATE);
        mode = prefs.getInt("mode", 0);
        sx = prefs.getInt("sx", 100);
        sy = prefs.getInt("sy", 100);
        resLong = prefs.getInt("res", 1280);
        gestures = prefs.getBoolean("gest", true);
        fullscreen = prefs.getBoolean("full", false);

        FrameLayout rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(Color.BLACK);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        rootFrame.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        box = new FrameLayout(this);
        box.setBackgroundColor(Color.BLACK);
        content.addView(box, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        sv = new SurfaceView(this);
        sv.getHolder().addCallback(this);
        box.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));

        homeBar = new View(this);
        homeBar.setBackground(rounded(0x66FFFFFF, 0, 3));
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(dp(120), dp(5),
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hp.bottomMargin = dp(5);
        box.addView(homeBar, hp);
        homeBar.setVisibility(gestures ? View.VISIBLE : View.GONE);

        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(0x99000000);
        status.setPadding(24, 12, 24, 12);
        status.setText("Подключение…");
        box.addView(status, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        box.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> {
            if (r - l != or - ol || bt - t != ob - ot) layoutVideo();
        });

        sv.setOnTouchListener((v, e) -> onVideoTouch(v, e));

        // ----- нижние кнопки (обычный режим) -----
        bars = new LinearLayout(this);
        bars.setOrientation(LinearLayout.VERTICAL);
        LinearLayout r1 = row();
        r1.addView(btn("Назад", () -> key(0)));
        r1.addView(btn("Домой", () -> key(1)));
        r1.addView(btn("Задачи", () -> key(2)));
        r1.addView(btn("Шторка", () -> key(7)));
        r1.addView(btn("Питание", () -> key(8)));
        LinearLayout r2 = row();
        r2.addView(btn("Громче", () -> key(4)));
        r2.addView(btn("Тише", () -> key(5)));
        r2.addView(btn("Выкл. экран", () -> key(3)));
        r2.addView(btn("Вкл. экран", () -> key(6)));
        r2.addView(btn("Настройки", this::showSettings));
        LinearLayout r3 = row();
        r3.addView(btn("На весь экран", () -> setFullscreen(true)));
        r3.addView(btn("Завершить показ", () -> key(9)));
        bars.addView(r1);
        bars.addView(r2);
        bars.addView(r3);
        content.addView(bars);

        // ----- островок (полноэкранный режим) -----
        island = new LinearLayout(this);
        island.setOrientation(LinearLayout.VERTICAL);
        island.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        ilp.setMargins(dp(10), dp(6), dp(10), 0);
        rootFrame.addView(island, ilp);

        dot = new TextView(this);
        dot.setText("● ▾");
        dot.setTextSize(12);
        dot.setTextColor(0xFFFFA000);
        dot.setGravity(Gravity.CENTER);
        dot.setBackground(rounded(0xFF000000, 0xFF555555, 14));
        dot.setOnClickListener(v -> togglePanel());
        island.addView(dot, new LinearLayout.LayoutParams(dp(84), dp(28)));

        islandPanel = new HorizontalScrollView(this);
        islandPanel.setBackground(rounded(0xE6202020, 0xFF444444, 16));
        islandPanel.setHorizontalScrollBarEnabled(false);
        islandPanel.setVisibility(View.GONE);
        LinearLayout pl = new LinearLayout(this);
        pl.setOrientation(LinearLayout.HORIZONTAL);
        pl.setPadding(dp(6), dp(4), dp(6), dp(4));
        pl.addView(panelBtn("Назад", () -> key(0)));
        pl.addView(panelBtn("Домой", () -> key(1)));
        pl.addView(panelBtn("Задачи", () -> key(2)));
        pl.addView(panelBtn("Шторка", () -> key(7)));
        pl.addView(panelBtn("Громче", () -> key(4)));
        pl.addView(panelBtn("Тише", () -> key(5)));
        pl.addView(panelBtn("Выкл. экран", () -> key(3)));
        pl.addView(panelBtn("Вкл. экран", () -> key(6)));
        pl.addView(panelBtn("Питание", () -> key(8)));
        pl.addView(panelBtn("Настройки", this::showSettings));
        pl.addView(panelBtn("Завершить показ", () -> key(9)));
        pl.addView(panelBtn("Свернуть", () -> setFullscreen(false)));
        islandPanel.addView(pl);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(6);
        island.addView(islandPanel, plp);

        setContentView(rootFrame);
        applyFullscreenState();
    }

    // ---------------- Полный экран и островок ----------------

    private void setFullscreen(boolean f) {
        fullscreen = f;
        prefs.edit().putBoolean("full", f).apply();
        applyFullscreenState();
    }

    private void applyFullscreenState() {
        bars.setVisibility(fullscreen ? View.GONE : View.VISIBLE);
        island.setVisibility(fullscreen ? View.VISIBLE : View.GONE);
        islandPanel.setVisibility(View.GONE);
        applySystemUi();
    }

    private void applySystemUi() {
        int flags = View.SYSTEM_UI_FLAG_VISIBLE;
        if (fullscreen) {
            flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        }
        getWindow().getDecorView().setSystemUiVisibility(flags);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applySystemUi();
    }

    @Override
    public void onBackPressed() {
        if (fullscreen) setFullscreen(false);
        else super.onBackPressed();
    }

    private void togglePanel() {
        boolean show = islandPanel.getVisibility() != View.VISIBLE;
        islandPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) schedulePanelHide();
    }

    private void schedulePanelHide() {
        ui.removeCallbacks(hidePanel);
        ui.postDelayed(hidePanel, 5000);
    }

    private Button panelBtn(String text, Runnable r) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(12);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setOnClickListener(v -> {
            r.run();
            schedulePanelHide();
        });
        b.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
        return b;
    }

    // ---------------- Касания и жесты ----------------

    private boolean onVideoTouch(View v, MotionEvent e) {
        int act = e.getActionMasked();
        float w = Math.max(1, v.getWidth()), h = Math.max(1, v.getHeight());
        float x = e.getX() / w, y = e.getY() / h;
        long now = SystemClock.uptimeMillis();

        if (act == MotionEvent.ACTION_DOWN) {
            gz = 0;
            if (gestures) {
                if (y > 0.93f) gz = 1;
                else if (y < 0.05f) gz = 4;
                else if (x < 0.06f) gz = 2;
                else if (x > 0.94f) gz = 3;
            }
            if (gz != 0) {
                gx0 = glx = x;
                gy0 = gly = y;
                gMoveT = now;
                return true;
            }
        }

        if (gz != 0) {
            if (act == MotionEvent.ACTION_MOVE) {
                if (Math.hypot((x - glx) * w, (y - gly) * h) > 8 * d) {
                    glx = x;
                    gly = y;
                    gMoveT = now;
                }
            } else if (act == MotionEvent.ACTION_UP) {
                finishGesture(v, x, y, now);
                gz = 0;
            } else if (act == MotionEvent.ACTION_CANCEL) {
                gz = 0;
            }
            return true;
        }

        int a;
        switch (act) {
            case MotionEvent.ACTION_DOWN:
                a = 0;
                break;
            case MotionEvent.ACTION_MOVE:
                a = 1;
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                a = 2;
                break;
            default:
                return true;
        }
        send(ByteBuffer.allocate(10).put((byte) 1).put((byte) a).putFloat(x).putFloat(y).array());
        return true;
    }

    private void finishGesture(View v, float x, float y, long now) {
        boolean fired = false;
        switch (gz) {
            case 1:   // вверх от низа: домой, с задержкой в конце: задачи
                if (gy0 - y > 0.10f) {
                    key(now - gMoveT > 350 ? 2 : 1);
                    fired = true;
                }
                break;
            case 2:   // от левого края внутрь: назад
                if (x - gx0 > 0.12f) {
                    key(0);
                    fired = true;
                }
                break;
            case 3:   // от правого края внутрь: назад
                if (gx0 - x > 0.12f) {
                    key(0);
                    fired = true;
                }
                break;
            case 4:   // вниз от верха: шторка
                if (y - gy0 > 0.10f) {
                    key(7);
                    fired = true;
                }
                break;
            default:
                break;
        }
        if (fired) v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
    }

    // ---------------- UI ----------------

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private Button btn(String text, Runnable r) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(11);
        b.setAllCaps(false);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(v -> r.run());
        b.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return b;
    }

    private void layoutVideo() {
        int cw = box.getWidth(), ch = box.getHeight();
        if (cw == 0 || ch == 0) return;
        float w, h;
        if (mode == 1) {
            w = cw;
            h = ch;
        } else if (mode == 2) {
            w = vw;
            h = vh;
        } else {
            float s = Math.min((float) cw / vw, (float) ch / vh);
            w = vw * s;
            h = vh * s;
        }
        w *= sx / 100f;
        h *= sy / 100f;
        sv.setLayoutParams(new FrameLayout.LayoutParams(
                Math.max(1, (int) w), Math.max(1, (int) h), Gravity.CENTER));
    }

    private void save() {
        prefs.edit().putInt("mode", mode).putInt("sx", sx).putInt("sy", sy)
                .putInt("res", resLong).putBoolean("gest", gestures).apply();
    }

    private TextView label(String t) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(15);
        v.setPadding(0, 24, 0, 8);
        return v;
    }

    private RadioGroup radios(String[] labels, int sel, IntConsumer cb) {
        RadioGroup rg = new RadioGroup(this);
        for (String s : labels) {
            RadioButton rb = new RadioButton(this);
            rb.setText(s);
            rb.setId(View.generateViewId());
            rg.addView(rb);
        }
        ((RadioButton) rg.getChildAt(sel)).setChecked(true);
        rg.setOnCheckedChangeListener((g, id) -> cb.accept(g.indexOfChild(g.findViewById(id))));
        return rg;
    }

    private LinearLayout seek(String name, int min, int max, int val, IntConsumer cb) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        final TextView t = new TextView(this);
        t.setText(name + ": " + val + "%");
        t.setPadding(0, 24, 0, 0);
        SeekBar s = new SeekBar(this);
        s.setMax(max - min);
        s.setProgress(val - min);
        s.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int p, boolean user) {
                t.setText(name + ": " + (p + min) + "%");
                cb.accept(p + min);
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
            }
        });
        l.addView(t);
        l.addView(s);
        return l;
    }

    private void showSettings() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(40, 10, 40, 10);

        CheckBox cb = new CheckBox(this);
        cb.setText("Жесты как на iPhone (свайп от краёв экрана)");
        cb.setChecked(gestures);
        cb.setOnCheckedChangeListener((c, on) -> {
            gestures = on;
            homeBar.setVisibility(on ? View.VISIBLE : View.GONE);
            save();
        });
        l.addView(cb);

        l.addView(label("Режим картинки"));
        l.addView(radios(new String[]{"Вписать", "Растянуть на весь экран", "Оригинальный размер"},
                mode, i -> {
                    mode = i;
                    save();
                    layoutVideo();
                }));

        l.addView(label("Разрешение (длинная сторона, px)"));
        int idx = 2;
        for (int i = 0; i < RES.length; i++) if (RES[i] == resLong) idx = i;
        l.addView(radios(new String[]{"640 (быстро)", "960", "1280", "1600 (чётко)"}, idx, i -> {
            resLong = RES[i];
            save();
            sendRes();
        }));

        l.addView(seek("Растяжение по ширине", 50, 300, sx, v -> {
            sx = v;
            save();
            layoutVideo();
        }));
        l.addView(seek("Растяжение по высоте", 50, 300, sy, v -> {
            sy = v;
            save();
            layoutVideo();
        }));

        ScrollView sc = new ScrollView(this);
        sc.addView(l);
        new AlertDialog.Builder(this).setTitle("Настройки").setView(sc)
                .setPositiveButton("Готово", null).show();
    }

    private void setStatus(final String s) {
        runOnUiThread(() -> {
            if (s == null) {
                status.setVisibility(View.GONE);
                dot.setTextColor(0xFF4CAF50);
            } else {
                status.setText(s);
                status.setVisibility(View.VISIBLE);
                dot.setTextColor(0xFFFFA000);
            }
        });
    }

    // ---------------- Отправка команд ----------------

    private void send(final byte[] data) {
        sender.execute(() -> {
            DataOutputStream o = out;
            if (o == null) return;
            try {
                o.write(data);
                o.flush();
            } catch (Exception ignored) {
            }
        });
    }

    private void key(int code) {
        send(new byte[]{2, (byte) code});
    }

    private void sendRes() {
        send(ByteBuffer.allocate(5).put((byte) 3).putInt(resLong).array());
    }

    private void requestKey() {
        long now = System.currentTimeMillis();
        if (now - lastKeyReq < 1000) return;
        lastKeyReq = now;
        send(new byte[]{4});
    }

    // ---------------- Surface и сеть ----------------

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        alive = true;
        net = new Thread(this::netLoop);
        net.start();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int f, int w, int h) {
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        alive = false;
        try {
            Socket s = sock;
            if (s != null) s.close();
        } catch (Exception ignored) {
        }
        try {
            if (net != null) net.join(1500);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        alive = false;
        ui.removeCallbacks(hidePanel);
        sender.shutdown();
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    private void netLoop() {
        while (alive) {
            Socket s = null;
            try {
                setStatus("Подключение к " + ip + "…");
                s = new Socket();
                s.connect(new InetSocketAddress(ip, PORT), 4000);
                s.setTcpNoDelay(true);
                sock = s;
                out = new DataOutputStream(s.getOutputStream());
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 16));
                setStatus(null);
                sendRes();

                while (alive) {
                    int t = in.readUnsignedByte();
                    int len = in.readInt();
                    if (len < 0 || len > 8000000) throw new IOException("bad length");
                    byte[] data = new byte[len];
                    in.readFully(data);
                    handle(t, data);
                }
            } catch (Exception e) {
                if (alive) setStatus("Нет связи, повтор…\n(Если на втором телефоне включён VPN, исключи в нём ScreenCast)");
            } finally {
                out = null;
                closeDec();
                try {
                    if (s != null) s.close();
                } catch (Exception ignored) {
                }
            }
            if (alive) {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    private void handle(int type, byte[] data) throws IOException {
        switch (type) {
            case 0: {
                ByteBuffer bb = ByteBuffer.wrap(data);
                final int w = bb.getInt(), h = bb.getInt();
                closeDec();
                dec = new Dec(w, h, sv.getHolder().getSurface());
                runOnUiThread(() -> {
                    vw = w;
                    vh = h;
                    layoutVideo();
                });
                break;
            }
            case 1:
                if (dec != null) dec.feed(data, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
                break;
            case 2:
                if (dec != null && !dec.feed(data, 0)) requestKey();
                break;
            case 3: {
                final String msg = new String(data, StandardCharsets.UTF_8);
                runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
                break;
            }
            default:
                break;
        }
    }

    private void closeDec() {
        if (dec != null) {
            dec.close();
            dec = null;
        }
    }

    /** Аппаратный H.264-декодер, который сразу выводит кадры на экран. */
    static class Dec {
        final MediaCodec c;
        final Thread t;
        volatile boolean run = true;

        Dec(int w, int h, Surface s) throws IOException {
            c = MediaCodec.createDecoderByType("video/avc");
            MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 << 20);
            try {
                f.setInteger("low-latency", 1);
                f.setInteger("vendor.qti-ext-dec-low-latency.enable", 1);
                f.setInteger("vendor.rtc-ext-dec-low-latency.enable", 1);
                f.setInteger(MediaFormat.KEY_OPERATING_RATE, 120);
            } catch (Exception ignored) {
            }
            c.configure(f, s, null, 0);
            c.start();
            t = new Thread(() -> {
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                while (run) {
                    try {
                        int i = c.dequeueOutputBuffer(bi, 10000);
                        if (i >= 0) c.releaseOutputBuffer(i, System.nanoTime());
                    } catch (Exception e) {
                        break;
                    }
                }
            });
            t.start();
        }

        boolean feed(byte[] data, int flags) {
            try {
                int i = c.dequeueInputBuffer(15000);
                if (i < 0) return false;
                ByteBuffer b = c.getInputBuffer(i);
                b.clear();
                b.put(data);
                c.queueInputBuffer(i, 0, data.length, System.nanoTime() / 1000, flags);
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        void close() {
            run = false;
            try {
                t.join(300);
            } catch (Exception ignored) {
            }
            try {
                c.stop();
            } catch (Exception ignored) {
            }
            try {
                c.release();
            } catch (Exception ignored) {
            }
        }
    }
}
