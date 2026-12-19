package com.example.screencast;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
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

/** Пульт: показывает экран другого телефона и отправляет касания и кнопки. */
public class ClientActivity extends Activity implements SurfaceHolder.Callback {
    static final int PORT = HostService.PORT;
    static final int[] RES = {640, 960, 1280, 1600};

    private String ip;
    private SurfaceView sv;
    private FrameLayout box;
    private TextView status;
    private SharedPreferences prefs;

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

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ip = getIntent().getStringExtra("ip");
        prefs = getSharedPreferences("cast", MODE_PRIVATE);
        mode = prefs.getInt("mode", 0);
        sx = prefs.getInt("sx", 100);
        sy = prefs.getInt("sy", 100);
        resLong = prefs.getInt("res", 1280);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        box = new FrameLayout(this);
        box.setBackgroundColor(Color.BLACK);
        root.addView(box, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        sv = new SurfaceView(this);
        sv.getHolder().addCallback(this);
        box.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));

        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(0x99000000);
        status.setPadding(24, 12, 24, 12);
        status.setText("Подключение…");
        box.addView(status, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        box.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> {
            if (r - l != or - ol || bt - t != ob - ot) layoutVideo();
        });

        sv.setOnTouchListener((v, e) -> {
            int a;
            switch (e.getActionMasked()) {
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
            float x = e.getX() / Math.max(1, v.getWidth());
            float y = e.getY() / Math.max(1, v.getHeight());
            send(ByteBuffer.allocate(10).put((byte) 1).put((byte) a).putFloat(x).putFloat(y).array());
            return true;
        });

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
        root.addView(r1);
        root.addView(r2);

        setContentView(root);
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
                .putInt("res", resLong).apply();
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
            } else {
                status.setText(s);
                status.setVisibility(View.VISIBLE);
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
        sender.shutdown();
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
                    byte[] d = new byte[len];
                    in.readFully(d);
                    handle(t, d);
                }
            } catch (Exception e) {
                if (alive) setStatus("Нет связи, повтор…");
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

    private void handle(int type, byte[] d) throws IOException {
        switch (type) {
            case 0: {
                ByteBuffer bb = ByteBuffer.wrap(d);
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
                if (dec != null) dec.feed(d, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
                break;
            case 2:
                if (dec != null && !dec.feed(d, 0)) requestKey();
                break;
            case 3: {
                final String msg = new String(d, StandardCharsets.UTF_8);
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
            } catch (Exception ignored) {
            }
            c.configure(f, s, null, 0);
            c.start();
            t = new Thread(() -> {
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                while (run) {
                    try {
                        int i = c.dequeueOutputBuffer(bi, 10000);
                        if (i >= 0) c.releaseOutputBuffer(i, true);
                    } catch (Exception e) {
                        break;
                    }
                }
            });
            t.start();
        }

        boolean feed(byte[] d, int flags) {
            try {
                int i = c.dequeueInputBuffer(15000);
                if (i < 0) return false;
                ByteBuffer b = c.getInputBuffer(i);
                b.clear();
                b.put(d);
                c.queueInputBuffer(i, 0, d.length, System.nanoTime() / 1000, flags);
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
