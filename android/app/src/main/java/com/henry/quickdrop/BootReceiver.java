package com.henry.quickdrop;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 手机重启后，如果开启了静音后台收件，自动拉起后台监听服务。
 */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent != null && Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            if (Prefs.isBackgroundEnabled(context)) {
                DropReceiverService.ensureStarted(context);
            }
        }
    }
}
