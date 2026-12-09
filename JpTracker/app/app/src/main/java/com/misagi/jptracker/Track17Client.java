package com.misagi.jptracker;

/**
 * ローカル追跡クライアント（外部API不要・FZ-N1E単体完結）
 *
 * 旧 17track API クライアントの完全差し替え版。
 * インターフェースは維持しているので MainActivity 側の変更は不要。
 *
 * 対応キャリア:
 *   - 日本郵便 (JapanPostScraper)
 *   - ヤマト運輸 (YamatoScraper)
 *   - 佐川急便 (SagawaScraper)
 *
 * ステータス文字列 (17track互換):
 *   "InTransit"          → IN_TRANSIT
 *   "OutForDelivery"     → IN_TRANSIT
 *   "Delivered"          → DELIVERED
 *   "AvailableForPickup" → DELIVERED
 *   "FailedAttempt"      → ALERT
 *   "Exception"          → ALERT
 *   "Expired"            → ALERT
 *   "NotFound"           → UNKNOWN
 */
public class Track17Client {

    public static class TrackResult {
        public final String statusStr;
        public final String statusLabel;
        public final String latestEvent;
        public final ScanHistoryManager.DeliveryStatus deliveryStatus;

        public TrackResult(String statusStr, String statusLabel, String latestEvent) {
            this.statusStr      = statusStr;
            this.statusLabel    = statusLabel;
            this.latestEvent    = latestEvent;
            this.deliveryStatus = mapStatus(statusStr);
        }
    }

    /** ステータス文字列 → DeliveryStatus 変換 */
    public static ScanHistoryManager.DeliveryStatus mapStatus(String status) {
        if (status == null) return ScanHistoryManager.DeliveryStatus.UNKNOWN;
        switch (status) {
            case "InTransit":
            case "OutForDelivery":
                return ScanHistoryManager.DeliveryStatus.IN_TRANSIT;
            case "Delivered":
            case "AvailableForPickup":
                return ScanHistoryManager.DeliveryStatus.DELIVERED;
            case "FailedAttempt":
            case "Exception":
            case "Expired":
                return ScanHistoryManager.DeliveryStatus.ALERT;
            default:
                return ScanHistoryManager.DeliveryStatus.UNKNOWN;
        }
    }

    /**
     * 追跡番号を「登録」する。
     * ローカル完結なので実際には何もしない（ScanHistoryManager が管理）。
     *
     * @param trackingNumber 追跡番号
     * @param apiKey         不使用（互換性のため残す）
     * @return 常に true
     */
    public static boolean registerTracking(String trackingNumber, String apiKey) {
        // ローカルスクレイパーなので事前登録は不要
        return true;
    }

    /**
     * 追跡情報を取得する。
     * キャリア自動判別 → 対応スクレイパーに委譲。
     *
     * @param trackingNumber 追跡番号
     * @param apiKey         不使用（互換性のため残す）
     * @return TrackResult、取得失敗時は null
     */
    public static TrackResult getStatus(String trackingNumber, String apiKey) {
        // キャリア判別
        String carrier = detectCarrier(trackingNumber);

        JapanPostScraper.TrackResult raw;
        switch (carrier) {
            case "yamato":
                raw = YamatoScraper.fetch(trackingNumber);
                break;
            case "sagawa":
                raw = SagawaScraper.fetch(trackingNumber);
                break;
            case "japanpost":
            default:
                raw = JapanPostScraper.fetch(trackingNumber);
                // NotFound なら他キャリアで試みる
                if ("NotFound".equals(raw.status) && raw.error == null) {
                    // ヤマト・佐川は12桁のみなので該当する場合だけ試みる
                    String clean = trackingNumber.replace("-", "");
                    if (clean.matches("\\d{12}")) {
                        JapanPostScraper.TrackResult r2 = YamatoScraper.fetch(trackingNumber);
                        if (!"NotFound".equals(r2.status)) raw = r2;
                    }
                }
                break;
        }

        if (raw == null) return null;

        // 最新イベント文字列を組み立てる（日本郵便は古い順→末尾が最新）
        String eventText = "";
        if (raw.events != null && !raw.events.isEmpty()) {
            JapanPostScraper.TrackEvent ev = raw.events.get(raw.events.size() - 1);
            String time = ev.timeIso;
            // ISO短縮: "2024-01-15T12:34:00+09:00" → "01/15 12:34"
            if (time != null && time.length() >= 16) {
                time = time.substring(5, 16).replace("T", " ");
            } else if (time == null) {
                time = "";
            }
            eventText = (time.isEmpty() ? "" : time + " ")
                    + ev.description
                    + (ev.location == null || ev.location.isEmpty() ? "" : " (" + ev.location + ")");
        }

        // エラーがあれば statusStr を上書きしない（そのまま使う）
        return new TrackResult(raw.status, raw.statusLabel, eventText);
    }

    // ── キャリア自動判別 ─────────────────────────────────────────

    private static String detectCarrier(String number) {
        if (number == null || number.isEmpty()) return "japanpost";
        String n = number.trim();

        // 日本郵便: 11桁 (簡易書留 4/6始まり、ゆうパック等)
        if (n.matches("[46]\\d{9}[0-9A-Z]")) return "japanpost";
        if (n.matches("[A-Z]{2}\\d{9}JP"))    return "japanpost";
        if (n.matches("[SV]\\d{9}JP"))         return "japanpost";
        if (n.matches("\\d{11}"))              return "japanpost";

        // ヤマト/佐川: 12桁 — 先頭桁で判定 (CarrierDetector.detect12と同ロジック)
        //   0〜5始まり → 佐川急便
        //   6〜8始まり → ヤマト運輸
        //   9始まり   → SBS即配 (フォールバック: japanpost)
        String clean = n.replace("-", "");
        if (clean.matches("\\d{12}")) {
            char first = clean.charAt(0);
            if (first >= '6' && first <= '8') return "yamato";
            if (first >= '0' && first <= '5') return "sagawa";
            // '9' = SBS即配 — Track17未対応なのでjapanpostへフォールバック
        }

        return "japanpost"; // フォールバック
    }
}
