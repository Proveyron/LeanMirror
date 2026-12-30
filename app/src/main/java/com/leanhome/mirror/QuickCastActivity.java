package com.leanhome.mirror;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Invisible trampoline activity for the Quick Settings tile: starts casting with the saved
 * preferences without opening the LeanMirror UI. Only the Android screen-capture consent dialog
 * (and, on first use, permission dialogs) is shown; the activity finishes as soon as
 * MirrorService is started (or the user cancels).
 */
public class QuickCastActivity extends Activity {
    private static final int REQ_PROJECTION = 2001;
    private static final int REQ_PERMS = 2002;

    private SharedPreferences prefs;
    private String host;
    private int bitrateMbps = 24;
    private boolean highLatency = true;
    private int scaleMode = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) return; // recreated (should not happen: configChanges handled)
        prefs = getSharedPreferences("leanmirror", MODE_PRIVATE);
        if (MirrorService.running) {
            finishQuietly();
            return;
        }
        host = prefs.getString("last_host", "");
        host = host == null ? "" : host.trim();
        if (host.isEmpty()) {
            // First-time setup: open the app once so a TV can be picked.
            Toast.makeText(this, R.string.toast_pick_tv, Toast.LENGTH_LONG).show();
            try {
                startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable ignored) {
            }
            finishQuietly();
            return;
        }
        loadPrefs();
        List<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMS);
            return;
        }
        requestProjection();
    }

    private void loadPrefs() {
        boolean gameMode = prefs.getBoolean("pref_game_mode", false);
        int saved = prefs.getInt("pref_bitrate_mbps", gameMode ? 24 : 30);
        // Game floor 18 Mbps (target 24), movie floor 24 Mbps (target 30).
        int floor = gameMode ? 18 : 24;
        bitrateMbps = Math.max(floor, saved > 0 ? saved : (gameMode ? 24 : 30));
        highLatency = !gameMode;
        scaleMode = prefs.getInt("mirror_scale_v3", 0);
        if (scaleMode < 0 || scaleMode > 2) scaleMode = 0;
    }

    private void requestProjection() {
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            if (mpm == null) {
                finishQuietly();
                return;
            }
            Intent capture;
            if (Build.VERSION.SDK_INT >= 34) {
                capture = mpm.createScreenCaptureIntent(
                        android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay());
            } else {
                capture = mpm.createScreenCaptureIntent();
            }
            startActivityForResult(capture, REQ_PROJECTION);
        } catch (Throwable t) {
            finishQuietly();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) requestProjection();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PROJECTION) return;
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, R.string.status_capture_denied, Toast.LENGTH_SHORT).show();
            finishQuietly();
            return;
        }
        boolean audio = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        try {
            Intent svc = new Intent(this, MirrorService.class)
                    .setAction(MirrorService.ACTION_START)
                    .putExtra(MirrorService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(MirrorService.EXTRA_RESULT_DATA, data)
                    .putExtra(MirrorService.EXTRA_HOST, host)
                    .putExtra(MirrorService.EXTRA_BITRATE_MBPS, bitrateMbps)
                    .putExtra(MirrorService.EXTRA_HIGH_LATENCY, highLatency)
                    .putExtra(MirrorService.EXTRA_AUDIO, audio)
                    .putExtra(MirrorService.EXTRA_SCALE_MODE, scaleMode);
            startForegroundService(svc);
            Toast.makeText(this, R.string.toast_mirroring_started, Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, getString(R.string.status_start_failed, String.valueOf(t)), Toast.LENGTH_SHORT).show();
        }
        finishQuietly();
    }

    private void finishQuietly() {
        finish();
        try {
            overridePendingTransition(0, 0);
        } catch (Throwable ignored) {
        }
    }
}
