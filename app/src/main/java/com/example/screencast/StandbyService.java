package com.example.screencast;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** Ждёт подключения пульта. Когда пульт подключился, запускает показ экрана. */
public class StandbyService extends Service {
    static volatile boolean isRunning = false;
    private static volatile ServerSocket sServer;

    static void shutdown(Context c) {
        isRunning = false;
        try {
            ServerSocket s = sServer;
            if (s != null) s.close();
        } catch (Exception ignored) {
        }
        c.stopService(new Intent(c, StandbyService.class));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                "cast", "Показ экрана", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "cast")
                .setContentTitle("ScreenCast ждёт пульт")
                .setContentText("Показ включится при подключении")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(2, n);
        }
        if (isRunning) return START_NOT_STICKY;
        isRunning = true;
        new Thread(this::listen).start();
        return START_NOT_STICKY;
    }

    private void listen() {
        boolean connected = false;
        ServerSocket server = null;
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(HostService.PORT));
            sServer = server;
            Socket s = server.accept();
            s.close();
            connected = true;
        } catch (Exception ignored) {
        }
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
        sServer = null;

        if (connected && isRunning) {
            trigger();
        } else {
            isRunning = false;
            stopSelf();
        }
    }

    private void trigger() {
        isRunning = false;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "screencast:auto").acquire(5000);
        } catch (Exception ignored) {
        }
        try {
            Intent i = new Intent(this, ProjectionActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception ignored) {
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        try {
            ServerSocket s = sServer;
            if (s != null) s.close();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}
