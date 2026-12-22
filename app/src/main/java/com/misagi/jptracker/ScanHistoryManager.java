package com.misagi.jptracker;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * スキャン履歴の保存・読み込み（SharedPreferences + JSON）
 * 最大 MAX_RECORDS 件保持。超えたら古い順に削除。
 */
public class ScanHistoryManager {

    private static final String PREF_NAME   = "scan_history";
    private static final String KEY_RECORDS = "records";
    private static final int    MAX_RECORDS = 100;

    /** 配送ステータス */
    public enum DeliveryStatus {
        UNKNOWN,      // 未確認 / 情報なし
        IN_TRANSIT,   // 配送中
        DELIVERED,    // 配達済み
        ALERT         // 警告（遅延・不在等）
    }

    public static class ScanRecord {
        public final String timestamp;        // MM/dd HH:mm
        public final String carrierEmoji;
        public final String carrierName;
        public final String trackingNumber;
        public final String trackingUrl;
        public final String rawText;
        public final String symbology;

        // 17track で取得した配送ステータス (mutable)
        public DeliveryStatus deliveryStatus = DeliveryStatus.UNKNOWN;
        public String         statusLabel    = "";   // 例: "配達済み", "配送中"
        public String         latestEvent    = "";   // 最新イベント文字列
        public boolean        pinned         = false; // ピン止め
        public String         tag            = "";    // "personal" or "customer"（空=未分類）
        public String         itemName       = "";   // 品名（個人用・顧客用で記載可）

        public ScanRecord(String timestamp, String carrierEmoji, String carrierName,
                          String trackingNumber, String trackingUrl,
                          String rawText, String symbology) {
            this.timestamp      = timestamp;
            this.carrierEmoji   = carrierEmoji;
            this.carrierName    = carrierName;
            this.trackingNumber = trackingNumber;
            this.trackingUrl    = trackingUrl;
            this.rawText        = rawText;
            this.symbology      = symbology;
        }
    }

    private final SharedPreferences prefs;
    private static final SimpleDateFormat DATE_FMT =
            new SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN);

    public ScanHistoryManager(Context context) {
        prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    /** 現在時刻の文字列を返す */
    public static String nowTimestamp() {
        return DATE_FMT.format(new Date());
    }

    /** スキャン結果を履歴に追加 */
    public void add(CarrierDetector.DetectionResult detection, String rawText, String symbology) {
        ScanRecord rec = new ScanRecord(
                DATE_FMT.format(new Date()),
                detection.carrier.emoji,
                detection.carrier.displayName,
                detection.trackingNumber != null ? detection.trackingNumber : rawText,
                detection.trackingUrl,
                rawText,
                symbology != null ? symbology : ""
        );
        add(rec);
    }

    /** ScanRecord を直接追加 */
    public void add(ScanRecord rec) {
        List<ScanRecord> list = loadAll();
        // 同一追跡番号が既にあれば先頭に移動（重複しない）
        list.removeIf(r -> r.trackingNumber != null
                && r.trackingNumber.equals(rec.trackingNumber));
        list.add(0, rec);
        while (list.size() > MAX_RECORDS) {
            list.remove(list.size() - 1);
        }
        saveAll(list);
    }

    /** ステータスだけ更新して保存 */
    public void updateStatus(String trackingNumber, DeliveryStatus status,
                             String statusLabel, String latestEvent) {
        List<ScanRecord> list = loadAll();
        for (ScanRecord r : list) {
            if (trackingNumber.equals(r.trackingNumber)) {
                r.deliveryStatus = status;
                r.statusLabel    = statusLabel != null ? statusLabel : "";
                r.latestEvent    = latestEvent != null ? latestEvent : "";
            }
        }
        saveAll(list);
    }

    /** 全履歴を取得（新しい順） */
    public List<ScanRecord> loadAll() {
        List<ScanRecord> result = new ArrayList<>();
        String json = prefs.getString(KEY_RECORDS, "[]");
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                ScanRecord r = new ScanRecord(
                        o.optString("ts"),
                        o.optString("emoji"),
                        o.optString("carrier"),
                        o.optString("num"),
                        o.optString("url"),
                        o.optString("raw"),
                        o.optString("sym")
                );
                String ds = o.optString("ds", "UNKNOWN");
                try { r.deliveryStatus = DeliveryStatus.valueOf(ds); }
                catch (Exception e) { r.deliveryStatus = DeliveryStatus.UNKNOWN; }
                r.statusLabel = o.optString("sl", "");
                r.latestEvent = o.optString("le", "");
                r.pinned = o.optBoolean("pin", false);
                r.tag = o.optString("tag", "");
                r.itemName = o.optString("item", "");
                result.add(r);
            }
        } catch (Exception e) {
            // ignore
        }
        return result;
    }

    /** 全履歴を削除 */
    public void remove(String trackingNumber) {
        List<ScanRecord> list = loadAll();
        list.removeIf(r -> trackingNumber.equals(r.trackingNumber));
        saveAll(list);
    }

    /** タグ更新（personal / customer） */
    public void updateTag(String trackingNumber, String tag) {
        List<ScanRecord> list = loadAll();
        for (ScanRecord r : list) {
            if (trackingNumber.equals(r.trackingNumber)) {
                r.tag = tag != null ? tag : "";
                break;
            }
        }
        saveAll(list);
    }

    /** 品名更新 */
    public void updateItemName(String trackingNumber, String itemName) {
        List<ScanRecord> list = loadAll();
        for (ScanRecord r : list) {
            if (trackingNumber.equals(r.trackingNumber)) {
                r.itemName = itemName != null ? itemName : "";
                break;
            }
        }
        saveAll(list);
    }

    /** ピン止めトグル */
    public void togglePin(String trackingNumber) {
        List<ScanRecord> list = loadAll();
        for (ScanRecord r : list) {
            if (trackingNumber.equals(r.trackingNumber)) {
                r.pinned = !r.pinned;
                break;
            }
        }
        saveAll(list);
    }

    public void clear() {
        prefs.edit().putString(KEY_RECORDS, "[]").apply();
    }

    // ======== private ========

    private void saveAll(List<ScanRecord> list) {
        try {
            JSONArray arr = new JSONArray();
            for (ScanRecord r : list) {
                JSONObject o = new JSONObject();
                o.put("ts",      r.timestamp);
                o.put("emoji",   r.carrierEmoji);
                o.put("carrier", r.carrierName);
                o.put("num",     r.trackingNumber);
                o.put("url",     r.trackingUrl != null ? r.trackingUrl : "");
                o.put("raw",     r.rawText);
                o.put("sym",     r.symbology);
                o.put("ds",      r.deliveryStatus.name());
                o.put("sl",      r.statusLabel);
                o.put("le",      r.latestEvent);
                o.put("pin",     r.pinned);
                o.put("tag",     r.tag != null ? r.tag : "");
                o.put("item",    r.itemName != null ? r.itemName : "");
                arr.put(o);
            }
            prefs.edit().putString(KEY_RECORDS, arr.toString()).apply();
        } catch (Exception e) {
            // ignore
        }
    }
}
