package com.misagi.jptracker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 端末再起動後に自動更新アラームを再設定する。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String a = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a)
                || "android.intent.action.QUICKBOOT_POWERON".equals(a)) {
            Context app = context.getApplicationContext();
            UpdateScheduler.ensureChannel(app);
            UpdateScheduler.schedule(app);
        }
    }
}
