package com.example.screencast;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.projection.MediaProjectionManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

public class MainActivity extends Activity {
    static final int REQ = 1;
    TextView hostInfo, ctrlInfo;
    EditText ipField;
    CheckBox autoBox;
    SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            ui.postDelayed(this, 1000);
        }
    };

    private TextView text(String s, int size) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setPadding(0, 16, 0, 16);
        return t;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("cast", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 64, 48, 48);

        TextView title = text("ScreenCast", 28);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        // ----- Источник -----
        root.addView(text("1. Этот телефон показывает экран (Honor 20)", 18));
        hostInfo = text("", 15);
        root.addView(hostInfo);

        Button start = new Button(this);
        start.setText("Показывать экран");
        start.setOnClickListener(v -> {
            StandbyService.shutdown(this);
            MediaProjectionManager m =
                    (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            startActivityForResult(m.createScreenCaptureIntent(), REQ);
        });
        root.addView(start);

        Button stop = new Button(this);
        stop.setText("Остановить показ");
        stop.setOnClickListener(v -> {
            autoBox.setChecked(false);
            stopService(new Intent(this, HostService.class));
            hostInfo.setText("Показ остановлен.");
        });
        root.addView(stop);

        autoBox = new CheckBox(this);
        autoBox.setText("Автозапуск показа, когда подключается пульт");
        autoBox.setChecked(prefs.getBoolean("auto", false));
        autoBox.setOnCheckedChangeListener((c, on) -> {
            prefs.edit().putBoolean("auto", on).apply();
            if (on) {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "Разреши «Поверх других окон» для ScreenCast",
                            Toast.LENGTH_LONG).show();
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName())));
                }
                armStandby();
            } else {
                StandbyService.shutdown(this);
            }
        });
        root.addView(autoBox);

        ctrlInfo = text("", 15);
        root.addView(ctrlInfo);

        Button acc = new Button(this);
        acc.setText("Включить управление (Специальные возможности)");
        acc.setOnClickListener(v -> {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            Toast.makeText(this, "Найди ScreenCast управление и включи", Toast.LENGTH_LONG).show();
        });
        root.addView(acc);

        // ----- Пульт -----
        root.addView(text("2. Этот телефон управляет (Honor 7A)", 18));
        ipField = new EditText(this);
        ipField.setHint("IP телефона-источника, например 192.168.1.5");
        ipField.setInputType(InputType.TYPE_CLASS_TEXT);
        ipField.setText(prefs.getString("ip", ""));
        root.addView(ipField);

        Button go = new Button(this);
        go.setText("Управлять");
        go.setOnClickListener(v -> {
            String ip = ipField.getText().toString().trim();
            if (ip.isEmpty()) {
                Toast.makeText(this, "Введи IP", Toast.LENGTH_SHORT).show();
                return;
            }
            prefs.edit().putString("ip", ip).apply();
            Intent i = new Intent(this, ClientActivity.class);
            i.putExtra("ip", ip);
            startActivity(i);
        });
        root.addView(go);

        ScrollView sc = new ScrollView(this);
        sc.addView(root);
        setContentView(sc);

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2);
        }
        if (prefs.getBoolean("auto", false)) armStandby();
    }

    private void armStandby() {
        if (!HostService.isRunning && !StandbyService.isRunning) {
            try {
                startForegroundService(new Intent(this, StandbyService.class));
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(tick);
        super.onPause();
    }

    void refresh() {
        if (HostService.isRunning) {
            showUrl();
        } else if (StandbyService.isRunning) {
            String ip = ip();
            hostInfo.setText("Автозапуск включён. Жду подключения пульта.\nIP этого телефона: "
                    + (ip == null ? "Wi-Fi не найден" : ip));
        } else if (!HostService.lastError.isEmpty()) {
            hostInfo.setText("Показ остановился. Причина:\n" + HostService.lastError);
        } else {
            hostInfo.setText("Нажми кнопку, чтобы начать. Оба телефона должны быть в одной Wi-Fi сети.");
        }
        if (vpnActive()) {
            hostInfo.append("\n\n⚠ Включён VPN. Он может рвать связь между телефонами. "
                    + "В настройках VPN-приложения исключи ScreenCast из VPN "
                    + "(раздельное туннелирование / обход для приложений).");
        }

        String c = ControlService.inst != null
                ? "Управление: включено ✓"
                : "Управление: выключено. Без него другой телефон сможет только смотреть.";
        if (autoBox.isChecked() && !Settings.canDrawOverlays(this)) {
            c += "\nДля автозапуска нужно разрешение «Поверх других окон»: сними и поставь галочку заново.";
        }
        ctrlInfo.setText(c);
    }

    private boolean vpnActive() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ && res == RESULT_OK && data != null) {
            Intent i = new Intent(this, HostService.class);
            i.putExtra("code", res);
            i.putExtra("data", data);
            startForegroundService(i);
            hostInfo.setText("Запуск…");
        } else if (req == REQ && prefs.getBoolean("auto", false)) {
            armStandby();
        }
    }

    void showUrl() {
        String ip = ip();
        hostInfo.setText(ip == null
                ? "Показ идёт, но Wi-Fi не найден."
                : "Показ идёт. IP этого телефона:\n" + ip + "\nВведи его на втором телефоне.");
    }

    static String ip() {
        String found = null;
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String n = ni.getName();
                        if (n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan")) {
                            return a.getHostAddress();
                        }
                        if (found == null) found = a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return found;
    }
}
