package com.example.screencast;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.SystemClock;

/** Прозрачное окно: просит разрешение на захват экрана и запускает показ. */
public class ProjectionActivity extends Activity {

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        // 20 секунд ControlService сам нажмёт «Начать» в системном окне
        ControlService.consentUntil = SystemClock.uptimeMillis() + 20000;
        MediaProjectionManager m =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(m.createScreenCaptureIntent(), 1);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        ControlService.consentUntil = 0;
        try {
            if (res == RESULT_OK && data != null) {
                Intent i = new Intent(this, HostService.class);
                i.putExtra("code", res);
                i.putExtra("data", data);
                startForegroundService(i);
            } else if (getSharedPreferences("cast", MODE_PRIVATE).getBoolean("auto", false)) {
                startForegroundService(new Intent(this, StandbyService.class));
            }
        } catch (Exception ignored) {
        }
        finish();
    }
}
