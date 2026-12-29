package com.leanhome.mirror;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the always-on TV receiver after boot (TV devices only; no-op on phones). */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            ReceiverService.ensureStarted(context);
            if (!ReceiverService.isTvDevice(context)) {
                AudioCapture.restoreStaleMute(context);
            }
        }
    }
}
