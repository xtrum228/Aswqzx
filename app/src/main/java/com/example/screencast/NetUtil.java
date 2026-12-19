package com.example.screencast;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;

/** Привязка приложения к Wi-Fi (в обход VPN) и режим низкой задержки Wi-Fi. */
public class NetUtil {

    static Network wifi(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        && !nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return n;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    static boolean bindWifi(Context c) {
        try {
            Network n = wifi(c);
            if (n == null) return false;
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm.bindProcessToNetwork(n);
        } catch (Exception e) {
            return false;
        }
    }

    static WifiManager.WifiLock wifiLock(Context c) {
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            int mode = Build.VERSION.SDK_INT >= 29
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            WifiManager.WifiLock l = wm.createWifiLock(mode, "screencast");
            l.setReferenceCounted(false);
            l.acquire();
            return l;
        } catch (Exception e) {
            return null;
        }
    }
}
