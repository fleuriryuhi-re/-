package com.misagi.jptracker;

import android.content.Context;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * ヘッドレス（UIなし）で全追跡レコードを再スクレイプし、差分を検出する。
 * BroadcastReceiver から呼ばれるため WebView は使わず jsoup 経路のみ。
 * （佐川の JS 必須ページは背景更新では取得不可＝スキップ。前景の更新ボタンでは従来どおり WebView フォールバックが働く）
 */
public class TrackerUpdater {

    private static final String TAG = "TrackerUpdater";

    public static class Change {
        public final String trackingNumber;
        public final String carrierName;
        public final String oldLabel;
        public final String newLabel;
        public final String event;
        public final ScanHistoryManager.DeliveryStatus status;

        Change(String trackingNumber, String carrierName, String oldLabel,
               String newLabel, String event, ScanHistoryManager.DeliveryStatus status) {
            this.trackingNumber = trackingNumber;
            this.carrierName    = carrierName;
            this.oldLabel       = oldLabel;
            this.newLabel       = newLabel;
            this.event          = event;
            this.status         = status;
        }
    }

    /** 配達済み以外を全て再取得し、変化したレコードの一覧を返す（保存も行う） */
    public static List<Change> updateAll(Context ctx) {
        ScanHistoryManager hm = new ScanHistoryManager(ctx);
        List<Change> changes = new ArrayList<>();

        for (ScanHistoryManager.ScanRecord rec : hm.loadAll()) {
            if (rec.deliveryStatus == ScanHistoryManager.DeliveryStatus.DELIVERED) continue;
            if (rec.trackingNumber == null || rec.trackingNumber.isEmpty()) continue;

            try {
                JapanPostScraper.TrackResult result = scrape(rec);
                if (result == null || "NotFound".equals(result.status)) continue;

                ScanHistoryManager.DeliveryStatus ds = Track17Client.mapStatus(result.status);
                String event = (result.events != null && !result.events.isEmpty())
                        ? result.events.get(result.events.size() - 1).description : "";

                String oldLabel = rec.statusLabel != null ? rec.statusLabel : "";
                String oldEvent = rec.latestEvent != null ? rec.latestEvent : "";
                boolean changed = rec.deliveryStatus != ds
                        || !oldLabel.equals(result.statusLabel)
                        || !oldEvent.equals(event);

                hm.updateStatus(rec.trackingNumber, ds, result.statusLabel, event);

                if (changed) {
                    changes.add(new Change(rec.trackingNumber, rec.carrierName,
                            oldLabel, result.statusLabel, event, ds));
                }
            } catch (Throwable t) {
                Log.w(TAG, "update failed: " + rec.trackingNumber + " / " + t.getMessage());
            }
        }
        return changes;
    }

    private static JapanPostScraper.TrackResult scrape(ScanHistoryManager.ScanRecord rec) {
        String num  = rec.trackingNumber;
        String name = rec.carrierName != null ? rec.carrierName : "";

        if (name.contains("ヤマト") || name.contains("yamato")) {
            return YamatoScraper.fetch(num);
        } else if (name.contains("佐川") || name.contains("sagawa")) {
            return SagawaScraper.fetch(num); // 背景ではjsoupのみ（WebView不可）
        } else if (name.contains("日本郵便") || name.contains("japanpost")) {
            return JapanPostScraper.fetch(num);
        } else if (name.contains("日本通運") || name.contains("NX") || name.contains("nipponexpress")) {
            return nipponExpress(num);
        } else {
            CarrierDetector.DetectionResult det = CarrierDetector.detect(num);
            switch (det.carrier) {
                case YAMATO:         return YamatoScraper.fetch(det.trackingNumber);
                case SAGAWA:         return SagawaScraper.fetch(det.trackingNumber);
                case JAPAN_POST:     return JapanPostScraper.fetch(det.trackingNumber);
                case NIPPON_EXPRESS: return nipponExpress(det.trackingNumber);
                default:             return null;
            }
        }
    }

    private static JapanPostScraper.TrackResult nipponExpress(String num) {
        String clean = num.replaceAll("[^0-9]", "");
        JapanPostScraper.TrackResult r = NipponExpressScraper.fetch(clean);
        if (r != null && !"NotFound".equals(r.status)
                && r.events != null && !r.events.isEmpty()) {
            return r;
        }
        return NipponExpressScraper.fetchAir(clean);
    }
}
