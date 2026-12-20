package com.example.screencast;

import android.accessibilityservice.AccessibilityService;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioManager;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Телефон-источник: кодирует экран в H.264 и отправляет по TCP,
 * принимает команды управления.
 *
 * Сервер -> клиент: [тип:1][длина:4][данные]
 *   0 = размер (w:int, h:int), 1 = SPS/PPS, 2 = кадр, 3 = текст-сообщение
 * Клиент -> сервер:
 *   1 = касание [действие:1][x:float][y:float] (x, y от 0 до 1)
 *   2 = кнопка [код:1]
 *   3 = разрешение [длинная сторона:int]
 *   4 = запросить ключевой кадр
 */
public class HostService extends Service {
    static final int PORT = 8765;
    static volatile boolean isRunning = false;
    static volatile String lastError = "";
    static volatile boolean noRearm = false;

    private static String describe(Throwable t) {
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    private MediaProjection projection;
    private VirtualDisplay vdisplay;
    private HandlerThread ht;
    private Handler handler;

    private MediaCodec enc;
    private Surface encSurface;
    private Thread encThread;
    private volatile int gen = 0;
    private int curLong = 1280;
    private volatile int realW, realH;
    private int dpi;
    private volatile int encW, encH;
    private volatile byte[] csd;

    private ServerSocket server;
    private volatile boolean running = false;
    private volatile DataOutputStream out;
    private volatile Socket clientSock;
    private final Object wlock = new Object();
    private volatile boolean dropUntilKey = true;
    private WifiManager.WifiLock wifiLock;
    private ConnectivityManager.NetworkCallback netCb;
    private Network boundNet;
    private long lastWarn = 0;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !intent.hasExtra("data")) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (isRunning) return START_NOT_STICKY;
        lastError = "";
        noRearm = false;

        goForeground();

        try {
            int code = intent.getIntExtra("code", 0);
            Intent data = intent.getParcelableExtra("data");

            ht = new HandlerThread("cast");
            ht.start();
            handler = new Handler(ht.getLooper());

            MediaProjectionManager mpm =
                    (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(code, data);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    if (lastError.isEmpty()) lastError = "Система остановила захват экрана";
                    stopSelf();
                }
            }, handler);

            running = true;
            NetUtil.bindWifi(this);
            boundNet = NetUtil.wifi(this);
            wifiLock = NetUtil.wifiLock(this);
            watchNetwork();
            startEncoder(curLong);
            StandbyService.shutdown(this);
            startServer();

            ((DisplayManager) getSystemService(DISPLAY_SERVICE))
                    .registerDisplayListener(displayListener, handler);
            isRunning = true;
        } catch (Throwable e) {
            lastError = describe(e);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void goForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                "cast", "Показ экрана", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "cast")
                .setContentTitle("Экран транслируется")
                .setContentText("Порт " + PORT)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    // ---------------- Поворот экрана ----------------

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int id) {
        }

        @Override
        public void onDisplayRemoved(int id) {
        }

        @Override
        public void onDisplayChanged(int id) {
            if (id != Display.DEFAULT_DISPLAY) return;
            DisplayMetrics m = realMetrics();
            if (m.widthPixels != realW || m.heightPixels != realH) {
                try {
                    startEncoder(curLong);
                } catch (Exception ignored) {
                }
            }
        }
    };

    private DisplayMetrics realMetrics() {
        DisplayMetrics m = new DisplayMetrics();
        ((WindowManager) getSystemService(WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(m);
        return m;
    }

    // ---------------- Кодер ----------------

    private static int align(int v, int a) {
        return Math.max(a, (v / a) * a);
    }

    private synchronized void startEncoder(int longSide) {
        curLong = longSide;
        stopEncoder();

        DisplayMetrics m = realMetrics();
        realW = m.widthPixels;
        realH = m.heightPixels;
        dpi = m.densityDpi;

        float k = Math.min(1f, (float) longSide / Math.max(realW, realH));
        MediaCodec e = null;
        Surface surf = null;
        int w = 0, h = 0;
        int[] aligns = {2, 16};
        Exception lastEx = null;
        outer:
        for (int variant = 0; variant < 2; variant++) {
            for (int a : aligns) {
                w = align(Math.round(realW * k), a);
                h = align(Math.round(realH * k), a);
                try {
                    MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
                    f.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                    f.setInteger(MediaFormat.KEY_BIT_RATE,
                            Math.max(1500000, Math.min(12000000, w * h * 5)));
                    f.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
                    f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                    if (variant == 0) {
                        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
                        f.setInteger(MediaFormat.KEY_PROFILE,
                                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                        f.setLong("repeat-previous-frame-after", 300000);
                        f.setInteger(MediaFormat.KEY_BITRATE_MODE,
                                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                        f.setInteger("max-bframes", 0);
                        f.setInteger("latency", 0);
                        f.setInteger("low-latency", 1);
                        f.setInteger("vendor.qti-ext-enc-low-latency.enable", 1);
                        f.setInteger("vendor.hisi-ext-low-latency-video-enc.video-scene-for-low-latency-req", 1);
                    }
                    e = MediaCodec.createEncoderByType("video/avc");
                    e.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    surf = e.createInputSurface();
                    break outer;
                } catch (Exception ex) {
                    lastEx = ex;
                    if (e != null) {
                        try {
                            e.release();
                        } catch (Exception ignored) {
                        }
                    }
                    e = null;
                }
            }
        }
        if (e == null) throw new RuntimeException("Кодер: " + lastEx);
        e.start();

        if (vdisplay == null) {
            vdisplay = projection.createVirtualDisplay("cast", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surf, null, handler);
        } else {
            vdisplay.resize(w, h, dpi);
            vdisplay.setSurface(surf);
        }

        enc = e;
        encSurface = surf;
        encW = w;
        encH = h;
        csd = null;

        gen++;
        final int g = gen;
        final MediaCodec ec = e;
        encThread = new Thread(() -> drain(ec, g));
        encThread.start();

        sendSize();
    }

    private void stopEncoder() {
        gen++;
        if (encThread != null) {
            try {
                encThread.join(300);
            } catch (Exception ignored) {
            }
            encThread = null;
        }
        if (vdisplay != null) {
            try {
                vdisplay.setSurface(null);
            } catch (Exception ignored) {
            }
        }
        if (enc != null) {
            try {
                enc.stop();
            } catch (Exception ignored) {
            }
            try {
                enc.release();
            } catch (Exception ignored) {
            }
            enc = null;
        }
        if (encSurface != null) {
            encSurface.release();
            encSurface = null;
        }
    }

    private void drain(MediaCodec e, int g) {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        while (running && g == gen) {
            try {
                int i = e.dequeueOutputBuffer(bi, 10000);
                if (i < 0) continue;
                byte[] d = new byte[bi.size];
                ByteBuffer b = e.getOutputBuffer(i);
                if (b != null && bi.size > 0) {
                    b.position(bi.offset);
                    b.limit(bi.offset + bi.size);
                    b.get(d);
                }
                e.releaseOutputBuffer(i, false);
                if (bi.size == 0) continue;
                if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    csd = d;
                    send(1, d);
                } else {
                    boolean key = (bi.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (dropUntilKey && !key) continue;
                    if (key) dropUntilKey = false;
                    long t0 = SystemClock.uptimeMillis();
                    send(2, d);
                    if (!key && SystemClock.uptimeMillis() - t0 > 100) {
                        // сеть не успевает: выкидываем старые кадры и ждём свежий ключевой
                        dropUntilKey = true;
                        requestSync();
                    }
                }
            } catch (Exception ex) {
                if (running && g == gen) lastError = "Кодер: " + describe(ex);
                break;
            }
        }
    }

    private void requestSync() {
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            MediaCodec e = enc;
            if (e != null) e.setParameters(b);
        } catch (Exception ignored) {
        }
    }

    // ---------------- Сеть ----------------

    private void watchNetwork() {
        try {
            final ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            netCb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network n) {
                    if (n.equals(boundNet)) return;
                    boundNet = n;
                    try {
                        cm.bindProcessToNetwork(n);
                        if (running) {
                            if (server != null) server.close();
                            startServer();
                        }
                    } catch (Exception ignored) {
                    }
                }
            };
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), netCb);
        } catch (Exception ignored) {
        }
    }

    private void send(int type, byte[] data) {
        DataOutputStream o = out;
        if (o == null) return;
        synchronized (wlock) {
            try {
                o.writeByte(type);
                o.writeInt(data.length);
                o.write(data, 0, data.length);
                o.flush();
            } catch (Exception e) {
                out = null;
                try {
                    Socket s = clientSock;
                    if (s != null) s.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void sendSize() {
        send(0, ByteBuffer.allocate(8).putInt(encW).putInt(encH).array());
    }

    private void startServer() throws Exception {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(PORT));
        new Thread(() -> {
            while (running) {
                try {
                    final Socket s = server.accept();
                    new Thread(() -> serveClient(s)).start();
                } catch (Exception e) {
                    break;
                }
            }
        }).start();
    }

    private void serveClient(Socket s) {
        try {
            s.setTcpNoDelay(true);
            Socket old = clientSock;
            clientSock = s;
            if (old != null) {
                try {
                    old.close();
                } catch (Exception ignored) {
                }
            }
            DataOutputStream o = new DataOutputStream(
                    new BufferedOutputStream(s.getOutputStream(), 1 << 16));
            synchronized (wlock) {
                out = o;
            }
            sendSize();
            byte[] c = csd;
            if (c != null) send(1, c);
            dropUntilKey = true;
            requestSync();

            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            while (running) {
                int t = in.readUnsignedByte();
                switch (t) {
                    case 1: {
                        int a = in.readUnsignedByte();
                        float x = in.readFloat();
                        float y = in.readFloat();
                        onTouch(a, x, y);
                        break;
                    }
                    case 2:
                        onKey(in.readUnsignedByte());
                        break;
                    case 3: {
                        final int ls = in.readInt();
                        handler.post(() -> {
                            try {
                                startEncoder(Math.max(320, Math.min(2000, ls)));
                            } catch (Exception ignored) {
                            }
                        });
                        break;
                    }
                    case 4:
                        requestSync();
                        break;
                    default:
                        break;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (clientSock == s) {
                synchronized (wlock) {
                    out = null;
                }
                clientSock = null;
            }
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    // ---------------- Управление ----------------

    private void warnNoControl() {
        long now = System.currentTimeMillis();
        if (now - lastWarn < 5000) return;
        lastWarn = now;
        send(3, "На телефоне-источнике не включено управление. Открой ScreenCast там и нажми «Включить управление»."
                .getBytes(StandardCharsets.UTF_8));
    }

    private void onTouch(int action, float x, float y) {
        ControlService c = ControlService.inst;
        if (c == null) {
            warnNoControl();
            return;
        }
        x = Math.max(0f, Math.min(1f, x));
        y = Math.max(0f, Math.min(1f, y));
        c.touch(action, x * (realW - 1), y * (realH - 1));
    }

    private void onKey(int code) {
        try {
            if (code == 4 || code == 5) {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        code == 4 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                        AudioManager.FLAG_SHOW_UI);
                return;
            }
            if (code == 6) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "screencast:wake");
                wl.acquire(3000);
                return;
            }
            if (code == 9) {
                noRearm = true;
                stopSelf();
                return;
            }
            ControlService c = ControlService.inst;
            if (c == null) {
                warnNoControl();
                return;
            }
            switch (code) {
                case 0:
                    c.global(AccessibilityService.GLOBAL_ACTION_BACK);
                    break;
                case 1:
                    c.global(AccessibilityService.GLOBAL_ACTION_HOME);
                    break;
                case 2:
                    c.global(AccessibilityService.GLOBAL_ACTION_RECENTS);
                    break;
                case 3:
                    if (Build.VERSION.SDK_INT >= 28) {
                        c.global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN);
                    }
                    break;
                case 7:
                    c.global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS);
                    break;
                case 8:
                    c.global(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG);
                    break;
                default:
                    break;
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        isRunning = false;
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (netCb != null) cm.unregisterNetworkCallback(netCb);
            cm.bindProcessToNetwork(null);
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        try {
            ((DisplayManager) getSystemService(DISPLAY_SERVICE))
                    .unregisterDisplayListener(displayListener);
        } catch (Exception ignored) {
        }
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
        try {
            Socket s = clientSock;
            if (s != null) s.close();
        } catch (Exception ignored) {
        }
        try {
            stopEncoder();
            if (vdisplay != null) vdisplay.release();
            if (projection != null) projection.stop();
        } catch (Exception ignored) {
        }
        if (ht != null) ht.quitSafely();
        try {
            if (!noRearm && lastError.isEmpty()
                    && getSharedPreferences("cast", MODE_PRIVATE).getBoolean("auto", false)) {
                startForegroundService(new Intent(this, StandbyService.class));
            }
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}
