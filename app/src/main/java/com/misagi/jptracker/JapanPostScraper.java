package com.misagi.jptracker;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 日本郵便 追跡照会スクレイパー
 *
 * 追跡URL: https://trackings.post.japanpost.jp/services/srv/search/
 * POST: locale=ja & reqCodeNo1=<追跡番号>
 */
public class JapanPostScraper {

    private static final String TRACKING_URL =
            "https://trackings.post.japanpost.jp/services/srv/search/";
    public static final String PUBLIC_URL =
            "https://trackings.post.japanpost.jp/services/srv/search/?requestNo1=%s&locale=ja";

    private static final String UA =
            "Mozilla/5.0 (Linux; Android 9; FZ-N1) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36";

    // ステータスキーワード → (17track互換ステータス, 日本語ラベル)
    private static final Map<String, String[]> STATUS_MAP = new LinkedHashMap<>();
    static {
        STATUS_MAP.put("配達完了",   new String[]{"Delivered",         "配達済み"});
        STATUS_MAP.put("お届け先に", new String[]{"Delivered",         "配達済み"});
        STATUS_MAP.put("お届け済み", new String[]{"Delivered",         "配達済み"});
        STATUS_MAP.put("配達済み",   new String[]{"Delivered",         "配達済み"});
        STATUS_MAP.put("受け取り",   new String[]{"Delivered",         "配達済み"});
        STATUS_MAP.put("配達中",     new String[]{"OutForDelivery",    "配達中"});
        STATUS_MAP.put("持ち出し",   new String[]{"OutForDelivery",    "配達中"});
        STATUS_MAP.put("不在",       new String[]{"FailedAttempt",     "不在持ち戻り"});
        STATUS_MAP.put("持戻",       new String[]{"FailedAttempt",     "持ち戻り"});
        STATUS_MAP.put("窓口",       new String[]{"AvailableForPickup","窓口受け取り"});
        STATUS_MAP.put("留置",       new String[]{"AvailableForPickup","留置中"});
        STATUS_MAP.put("還付",       new String[]{"Exception",         "差出人へ返送"});
        STATUS_MAP.put("返送",       new String[]{"Exception",         "返送中"});
        STATUS_MAP.put("調査",       new String[]{"Exception",         "調査中"});
        STATUS_MAP.put("廃棄",       new String[]{"Expired",           "廃棄"});
        STATUS_MAP.put("引受",       new String[]{"InTransit",         "引受済み"});
        STATUS_MAP.put("差出",       new String[]{"InTransit",         "差出済み"});
        STATUS_MAP.put("国際交換局", new String[]{"InTransit",         "国際発送"});
        STATUS_MAP.put("通過",       new String[]{"InTransit",         "輸送中"});
        STATUS_MAP.put("到着",       new String[]{"InTransit",         "到着"});
        STATUS_MAP.put("保管",       new String[]{"InTransit",         "保管中"});
        STATUS_MAP.put("輸送",       new String[]{"InTransit",         "輸送中"});
    }

    // ── 公開データクラス ─────────────────────────────────────────

    public static class TrackEvent {
        public final String description;
        public final String location;
        public final String timeIso;

        TrackEvent(String description, String location, String timeIso) {
            this.description = description;
            this.location    = location;
            this.timeIso     = timeIso;
        }
    }

    public static class TrackResult {
        public final String        status;       // 17track互換
        public final String        statusLabel;  // 日本語表示用
        public final List<TrackEvent> events;
        public final String        trackingUrl;
        public final String        error;        // nullなら成功

        TrackResult(String status, String statusLabel,
                    List<TrackEvent> events, String trackingUrl, String error) {
            this.status      = status;
            this.statusLabel = statusLabel;
            this.events      = events;
            this.trackingUrl = trackingUrl;
            this.error       = error;
        }
    }

    // ── メイン取得メソッド ───────────────────────────────────────

    public static TrackResult fetch(String trackingNumber) {
        // ハイフン・空白を除去（日本郵便の照会は数字のみを受け付ける）
        trackingNumber = trackingNumber == null ? "" : trackingNumber.replaceAll("[^0-9A-Za-z]", "");
        // GETパラメータ付きURL (requestNo1 が正しいパラメータ名)
        String url = TRACKING_URL
                + "?requestNo1=" + trackingNumber
                + "&search=%E9%96%8B%E5%A7%8B"   // "開始" URLエンコード
                + "&locale=ja";

        Document doc;
        try {
            doc = SslHelper.apply(Jsoup.connect(url)
                    .userAgent(UA)
                    .header("Accept-Language", "ja,en;q=0.9")
                    .header("Referer", "https://trackings.post.japanpost.jp/services/srv/search/input")
                    .timeout(20_000))
                    .get();
        } catch (IOException e) {
            return new TrackResult("NotFound", "情報なし",
                    new ArrayList<>(), url, "通信エラー: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }

        // ── 該当なし判定 ──
        String bodyText = doc.text();
        if (bodyText.contains("該当する荷物はありません") ||
            bodyText.contains("お問い合わせ番号が正しくない") ||
            bodyText.contains("追跡番号が見つかりません")) {
            return new TrackResult("NotFound", "情報なし",
                    new ArrayList<>(), url, null);
        }

        // ── テーブル行を探す ──
        List<TrackEvent> events = new ArrayList<>();

        // 日本郵便の追跡結果テーブルを探す
        // 日付セル (YYYY/MM/DD形式 または 年を含む) が一番多いテーブルを追跡テーブルと判定する
        Elements tables = doc.select("table");
        Element bestTable = null;
        int maxDateCells = 0;
        for (Element t : tables) {
            if (t.select("table").size() > 1) continue;  // レイアウト用の外側テーブルは除外
            int dateCells = 0;
            for (Element td : t.select("td")) {
                String txt = td.text();
                if (txt.matches("\\d{4}/\\d{2}/\\d{2}.*") || txt.contains("年")) dateCells++;
            }
            if (dateCells > maxDateCells) {
                maxDateCells = dateCells;
                bestTable = t;
            }
        }
        // フォールバック: 日付セルが見つからない場合は最大行数のテーブル
        if (bestTable == null) {
            int maxRows2 = 0;
            for (Element t : tables) {
                int rows = t.select("tr").size();
                if (rows > maxRows2) { maxRows2 = rows; bestTable = t; }
            }
        }
        int maxRows = bestTable != null ? bestTable.select("tr").size() : 0;

        if (bestTable != null && maxRows > 1) {
            Elements rows = bestTable.select("tr");
            for (Element row : rows) {
                Elements cols = row.select("td");
                if (cols.size() < 3) continue;  // 郵便番号行(1列)やヘッダ(th)をスキップ

                String col0 = cols.get(0).text().trim();
                String col1 = cols.size() > 1 ? cols.get(1).text().trim() : "";
                String col3 = cols.size() > 3 ? cols.get(3).text().trim() : "";

                // 日付形式チェック: YYYY/MM/DD HH:MM または YYYY年MM月DD日
                boolean isSlashDate = col0.matches("\\d{4}/\\d{2}/\\d{2}.*");
                boolean isKanjiDate = col0.contains("年");

                if (!isSlashDate && !isKanjiDate) continue;  // ヘッダ行・無関係行スキップ

                // 列構成:
                // 現在形式: [状態発生日(YYYY/MM/DD HH:MM)][配送履歴][詳細(空)][取扱局][県名等]
                // 旧形式:   [日付(年)][時刻][状態][取扱局][県名]
                String dateStr = col0;
                String detail, location;
                if (isSlashDate) {
                    // 新形式: col1=ステータス, col3=取扱局
                    detail   = col1;
                    location = col3;
                } else {
                    // 旧形式(年含む): col1=時刻, col2=ステータス, col3=取扱局
                    String col2 = cols.size() > 2 ? cols.get(2).text().trim() : "";
                    detail   = col2;
                    location = col3;
                }

                if (detail.isEmpty()) continue;  // ステータスが空の行はスキップ

                String timeIso = parseDateTime(dateStr, "");
                // descriptionに日時も付けてリスト表示で見えるようにする
                // dateStr例: "2024/09/11 11:59" → "引受 2024/09/11 11:59"
                String descWithDate = detail + (dateStr.isEmpty() ? "" : " " + dateStr);
                events.add(new TrackEvent(descWithDate, location, timeIso));
            }
        }

        if (events.isEmpty()) {
            // デバッグ情報を収集
            int tableCount = tables.size();
            int bestRows = bestTable != null ? bestTable.select("tr").size() : 0;
            String snippet = bodyText.length() > 200 ? bodyText.substring(0, 200) : bodyText;
            return new TrackResult("NotFound", "情報なし",
                    new ArrayList<>(), url,
                    "テーブル解析失敗 (tables=" + tableCount + " bestRows=" + bestRows
                    + " body=" + snippet + ")");
        }

        // 日本郵便は古い順で並ぶ→末尾が最新イベント
        TrackEvent latest = events.get(events.size() - 1);
        android.util.Log.d("JpPost", "events=" + events.size()
                + " latest.desc=[" + latest.description + "]"
                + " latest.loc=[" + latest.location + "]");
        String[] mapped = mapStatus(latest.description);
        android.util.Log.d("JpPost", "mapped status=[" + mapped[0] + "] label=[" + mapped[1] + "]");

        return new TrackResult(mapped[0], mapped[1], events, url, null);
    }

    // ── ユーティリティ ──────────────────────────────────────────

    private static String[] mapStatus(String detail) {
        for (Map.Entry<String, String[]> entry : STATUS_MAP.entrySet()) {
            if (detail.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        String label = detail.length() > 15 ? detail.substring(0, 15) : detail;
        return new String[]{"InTransit", label};
    }

    /**
     * 以下の形式をパース:
     *   "2026/11/22 13:56"        → "2026-11-22T13:56:00+09:00"  (新形式)
     *   "2024年01月15日", "12時34分" → "2024-01-15T12:34:00+09:00" (旧形式)
     */
    private static String parseDateTime(String dateStr, String timeStr) {
        try {
            String y, mo, d, h = "00", mi = "00";

            // 新形式: YYYY/MM/DD HH:MM
            java.util.regex.Matcher sm =
                java.util.regex.Pattern.compile("(\\d{4})/(\\d{2})/(\\d{2})(?:\\s+(\\d{2}):(\\d{2}))?")
                    .matcher(dateStr);
            if (sm.find()) {
                y  = sm.group(1);
                mo = sm.group(2);
                d  = sm.group(3);
                if (sm.group(4) != null) { h = sm.group(4); mi = sm.group(5); }
                return y + "-" + mo + "-" + d + "T" + h + ":" + mi + ":00+09:00";
            }

            // 旧形式: YYYY年MM月DD日
            java.util.regex.Matcher dm =
                java.util.regex.Pattern.compile("(\\d{4})年(\\d{1,2})月(\\d{1,2})日")
                    .matcher(dateStr);
            if (!dm.find()) return "";
            y  = dm.group(1);
            mo = String.format("%02d", Integer.parseInt(dm.group(2)));
            d  = String.format("%02d", Integer.parseInt(dm.group(3)));

            if (timeStr != null && !timeStr.isEmpty()) {
                java.util.regex.Matcher tm =
                    java.util.regex.Pattern.compile("(\\d{1,2})時(\\d{2})分")
                        .matcher(timeStr);
                if (tm.find()) {
                    h  = String.format("%02d", Integer.parseInt(tm.group(1)));
                    mi = tm.group(2);
                }
            }
            return y + "-" + mo + "-" + d + "T" + h + ":" + mi + ":00+09:00";
        } catch (Exception e) {
            return "";
        }
    }
}
