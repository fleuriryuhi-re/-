package com.misagi.jptracker;

import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.core.app.NotificationCompat;

import java.util.List;

/**
 * 1時間ごとのアラームで起動。全追跡を再取得し、変化があれば通知を出す。
 * アプリが閉じていてもバックグラウンドで動作する。発火のたびに次回アラームを再設定する。
 */
public class UpdateReceiver extends BroadcastReceiver {

    private static final int NOTIF_ID = 8801;

    @Override
    public void onReceive(Context context, Intent intent) {
        final Context app = context.getApplicationContext();
        // Premium限定 — 未課金なら何もせず次回も設定しない
        if (!BillingManager.isPremium(app)) {
            return;
        }
        final PendingResult pr = goAsync(); // 非同期処理の間プロセスを生かす
        new Thread(() -> {
            try {
                runOnce(app, false); // 変化があった時だけ通知
            } catch (Throwable ignored) {
                // 背景処理の失敗は握り潰す
            } finally {
                // Doze対応の単発アラーム方式なので毎回次回を再設定
                try { UpdateScheduler.scheduleNext(app); } catch (Throwable ignored) {}
                pr.finish();
            }
        }, "jptracker-auto-update").start();
    }

    /**
     * 全追跡を更新し通知を出す。呼び出し側のスレッドで同期実行する。
     * @param alwaysNotify true なら変化0件でも通知（動作確認用）
     * @return 変化件数
     */
    public static int runOnce(Context ctx, boolean alwaysNotify) {
        UpdateScheduler.ensureChannel(ctx);
        List<TrackerUpdater.Change> changes = TrackerUpdater.updateAll(ctx);
        int n = (changes == null) ? 0 : changes.size();
        if (n > 0) {
            notifyChanges(ctx, changes);
        } else if (alwaysNotify) {
            notifyNoChange(ctx);
        }
        return n;
    }

    private static PendingIntent openAppPendingIntent(Context ctx) {
        Intent open = new Intent(ctx, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getActivity(ctx, 0, open, flags);
    }

    private static void notifyChanges(Context ctx, List<TrackerUpdater.Change> changes) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        String title = "📦 " + changes.size() + "件のステータス更新";
        StringBuilder sb = new StringBuilder();
        for (TrackerUpdater.Change c : changes) {
            String carrier = c.carrierName != null ? c.carrierName : "";
            sb.append(carrier).append(" ").append(c.trackingNumber)
              .append(" → ").append(c.newLabel).append("\n");
        }

        TrackerUpdater.Change first = changes.get(0);
        String firstLine = (first.carrierName != null ? first.carrierName : "")
                + " " + first.newLabel;

        NotificationCompat.Builder b =
                new NotificationCompat.Builder(ctx, UpdateScheduler.CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setContentTitle(title)
                        .setContentText(firstLine)
                        .setStyle(new NotificationCompat.BigTextStyle().bigText(sb.toString().trim()))
                        .setAutoCancel(true)
                        .setContentIntent(openAppPendingIntent(ctx));

        nm.notify(NOTIF_ID, b.build());
    }

    /** 動作確認用：変化なしでも通知を出す */
    private static void notifyNoChange(Context ctx) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationCompat.Builder b =
                new NotificationCompat.Builder(ctx, UpdateScheduler.CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setContentTitle("✅ 自動更新テスト")
                        .setContentText("更新チェック完了：ステータス変化はありませんでした")
                        .setAutoCancel(true)
                        .setContentIntent(openAppPendingIntent(ctx));
        nm.notify(NOTIF_ID, b.build());
    }
}
