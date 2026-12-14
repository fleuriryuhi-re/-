package com.misagi.jptracker;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import androidx.documentfile.provider.DocumentFile;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * スキャン履歴のバックアップ／復元（SDカード等、ユーザーが選んだフォルダへJSON保存）。
 * 保存先はストレージアクセスフレームワークで選ぶため権限不要・アンインストール後も残る。
 * 課金状態（jptracker_billing）はバックアップ対象に含めない。
 */
public class BackupHelper {

    public static final int KEEP_COUNT = 14;
    public static final long INTERVAL_MS = 24L * 60 * 60 * 1000;
    private static final int JOB_ID = 7302;
    private static final String PREFIX = "jptracker_";
    private static final String HISTORY_PREF = "scan_history";

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("backup", Context.MODE_PRIVATE);
    }

    public static Uri getTreeUri(Context c) {
        String s = prefs(c).getString("tree_uri", null);
        return s == null ? null : Uri.parse(s);
    }

    public static void setTreeUri(Context c, Uri uri) {
        prefs(c).edit().putString("tree_uri", uri.toString()).apply();
    }

    public static boolean isAutoEnabled(Context c) {
        return prefs(c).getBoolean("auto", true);
    }

    public static void setAutoEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean("auto", on).apply();
        if (on) schedule(c); else cancel(c);
    }

    public static long getLastBackup(Context c) {
        return prefs(c).getLong("last", 0L);
    }

    public static String getFolderLabel(Context c) {
        Uri u = getTreeUri(c);
        if (u == null) return "未設定";
        DocumentFile d = DocumentFile.fromTreeUri(c, u);
        return d != null && d.getName() != null ? d.getName() : u.getLastPathSegment();
    }

    public static void schedule(Context c) {
        if (getTreeUri(c) == null || !isAutoEnabled(c)) return;
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        js.schedule(new JobInfo.Builder(JOB_ID,
                new ComponentName(c, BackupJobService.class))
                .setPeriodic(INTERVAL_MS)
                .setPersisted(false)
                .build());
    }

    public static void cancel(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js != null) js.cancel(JOB_ID);
    }

    /** 前回から24時間以上経っていれば実行（アプリ終了時の保険） */
    public static void backupIfDue(Context c) {
        if (getTreeUri(c) == null || !isAutoEnabled(c)) return;
        if (System.currentTimeMillis() - getLastBackup(c) < INTERVAL_MS) return;
        try { backupNow(c); } catch (Exception ignored) {}
    }

    /** 履歴データをJSON化 */
    private static String serialize(Context c) throws Exception {
        SharedPreferences sp = c.getSharedPreferences(HISTORY_PREF, Context.MODE_PRIVATE);
        JSONObject data = new JSONObject();
        for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
            Object v = e.getValue();
            JSONObject o = new JSONObject();
            if (v instanceof String) { o.put("t", "s"); o.put("v", v); }
            else if (v instanceof Boolean) { o.put("t", "b"); o.put("v", v); }
            else if (v instanceof Integer) { o.put("t", "i"); o.put("v", v); }
            else if (v instanceof Long) { o.put("t", "l"); o.put("v", v); }
            else if (v instanceof Float) { o.put("t", "f"); o.put("v", (double) (Float) v); }
            else continue;
            data.put(e.getKey(), o);
        }
        JSONObject root = new JSONObject();
        root.put("app", "jptracker");
        root.put("format", 1);
        root.put("saved_at", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.JAPAN)
                .format(new Date()));
        root.put("prefs", data);
        return root.toString();
    }

    public static synchronized String backupNow(Context c) throws Exception {
        Uri tree = getTreeUri(c);
        if (tree == null) throw new IllegalStateException("保存先が未設定です");
        DocumentFile dir = DocumentFile.fromTreeUri(c, tree);
        if (dir == null || !dir.canWrite()) {
            throw new IllegalStateException("保存先フォルダに書き込めません（SDカードが外れている？）");
        }
        byte[] bytes = serialize(c).getBytes(StandardCharsets.UTF_8);
        String name = PREFIX + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.JAPAN)
                .format(new Date()) + ".json";
        DocumentFile out = dir.createFile("application/json", name);
        if (out == null) throw new IllegalStateException("ファイルを作成できません");
        try (OutputStream os = c.getContentResolver().openOutputStream(out.getUri())) {
            if (os == null) throw new IllegalStateException("書き込みを開始できません");
            os.write(bytes);
            os.flush();
        }
        if (out.length() != bytes.length) {
            out.delete();
            throw new IllegalStateException("バックアップのサイズが一致しません");
        }
        prefs(c).edit().putLong("last", System.currentTimeMillis()).apply();
        prune(dir);
        return out.getName();
    }

    private static List<DocumentFile> backupsIn(DocumentFile dir) {
        List<DocumentFile> list = new ArrayList<>();
        for (DocumentFile f : dir.listFiles()) {
            String n = f.getName();
            if (n != null && n.startsWith(PREFIX) && n.endsWith(".json")) list.add(f);
        }
        Collections.sort(list, new Comparator<DocumentFile>() {
            @Override public int compare(DocumentFile a, DocumentFile b) {
                return b.getName().compareTo(a.getName());
            }
        });
        return list;
    }

    public static List<DocumentFile> listBackups(Context c) {
        Uri tree = getTreeUri(c);
        if (tree == null) return new ArrayList<>();
        DocumentFile dir = DocumentFile.fromTreeUri(c, tree);
        return dir == null ? new ArrayList<DocumentFile>() : backupsIn(dir);
    }

    private static void prune(DocumentFile dir) {
        List<DocumentFile> all = backupsIn(dir);
        for (int i = KEEP_COUNT; i < all.size(); i++) all.get(i).delete();
    }

    /** 復元。現在の履歴は上書きされる（確認ダイアログは呼び出し側） */
    public static void restore(Context c, DocumentFile backup) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (InputStream in = c.getContentResolver().openInputStream(backup.getUri())) {
            if (in == null) throw new IllegalStateException("読み込めません");
            byte[] buf = new byte[16 * 1024];
            int n;
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            sb.append(new String(bos.toByteArray(), StandardCharsets.UTF_8));
        }
        JSONObject root = new JSONObject(sb.toString());
        if (!"jptracker".equals(root.optString("app")) || !root.has("prefs")) {
            throw new IllegalStateException("JpTrackerのバックアップではありません");
        }
        JSONObject data = root.getJSONObject("prefs");
        SharedPreferences.Editor ed = c.getSharedPreferences(HISTORY_PREF, Context.MODE_PRIVATE).edit();
        ed.clear();
        java.util.Iterator<String> it = data.keys();
        while (it.hasNext()) {
            String k = it.next();
            JSONObject o = data.getJSONObject(k);
            switch (o.getString("t")) {
                case "s": ed.putString(k, o.getString("v")); break;
                case "b": ed.putBoolean(k, o.getBoolean("v")); break;
                case "i": ed.putInt(k, o.getInt("v")); break;
                case "l": ed.putLong(k, o.getLong("v")); break;
                case "f": ed.putFloat(k, (float) o.getDouble("v")); break;
                default: break;
            }
        }
        if (!ed.commit()) throw new IllegalStateException("復元の書き込みに失敗しました");
    }
}
