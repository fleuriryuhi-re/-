package com.misagi.jptracker;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * バックグラウンド自動更新のスケジューリングと通知チャンネル管理。
 * 運送会社はプッシュを出さないため、1時間ごとにポーリングして差分を検知する。
 */
public class UpdateScheduler {

    public static final String CHANNEL_ID = "tracking_updates";
    public static final String ACTION_AUTO_UPDATE = "com.misagi.jptracker.AUTO_UPDATE";
    private static final int REQ_CODE = 7701;

    /** ポーリング間隔（1時間） */
    public static final long INTERVAL_MS = 60L * 60L * 1000L;
    /** 初回発火までの遅延（動作確認しやすいよう短め・1分） */
    public static final long FIRST_DELAY_MS = 60L * 1000L;

    /** 通知チャンネルを用意（API26+） */
    public static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm =
                    (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "配送ステータス更新",
                        NotificationManager.IMPORTANCE_DEFAULT);
                ch.setDescription("追跡中の荷物のステータスが更新されたとき通知します");
                nm.createNotificationChannel(ch);
            }
        }
    }

    private static PendingIntent buildPendingIntent(Context ctx) {
        Intent i = new Intent(ctx, UpdateReceiver.class).setAction(ACTION_AUTO_UPDATE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(ctx, REQ_CODE, i, flags);
    }

    /** 初回アラームを設定（1分後）。以降は発火のたびに scheduleNext() で自己再設定する。 */
    public static void schedule(Context ctx) {
        armAt(ctx, System.currentTimeMillis() + FIRST_DELAY_MS);
    }

    /** 次回（1時間後）のアラームを設定。UpdateReceiver が発火後に呼ぶ。 */
    public static void scheduleNext(Context ctx) {
        armAt(ctx, System.currentTimeMillis() + INTERVAL_MS);
    }

    /**
     * 単発アラームを設定。setAndAllowWhileIdle を使い Doze（画面オフ放置）中でも概ね定刻に発火させる。
     * リピートではなく毎回単発＋自己再設定にすることで、Doze での間引き/停止を回避する。
     */
    private static void armAt(Context ctx, long triggerAtMs) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = buildPendingIntent(ctx);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
        } else {
            am.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
        }
    }

    public static void cancel(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am != null) am.cancel(buildPendingIntent(ctx));
    }
}
