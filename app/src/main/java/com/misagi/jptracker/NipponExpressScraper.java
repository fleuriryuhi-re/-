package com.misagi.jptracker;

import android.util.Log;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * NX日本通運（Nippon Express）追跡スクレイパー
 * 追跡URL: https://lp-trace.nittsu.co.jp/web/webarpaa702.srv?denpyoNo1=NUMBER
 * 航空便URL: https://tracking.nittsu.co.jp/ (別系統)
 */
public class NipponExpressScraper {

    private static final String TAG = "NipponExpress";

    // 国内小口・宅配便追跡
    static final String TRACK_URL =
        "https://lp-trace.nittsu.co.jp/web/webarpaa702.srv?denpyoNo1=%s";

    // 航空貨物追跡 (A数字A バーコード形式)
    private static final String AIR_URL =
        "https://tracking.nittsu.co.jp/web/tracking?trackingNumber=%s";

    private static final String UA =
        "Mozilla/5.0 (Linux; Android 9; FZ-N1) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/120.0.0.0 Mobile Safari/537.36";

    // ステータスキーワードマッピング
    private static final Map<String, String[]> STATUS_MAP = new LinkedHashMap<>();
    static {
        STATUS_MAP.put("配達完了",   new String[]{"Delivered",          "配達完了"});
        STATUS_MAP.put("お届け済み", new String[]{"Delivered",          "配達済み"});
        STATUS_MAP.put("配達中",     new String[]{"OutForDelivery",     "配達中"});
        STATUS_MAP.put("配達予定",   new String[]{"OutForDelivery",     "配達予定"});
        STATUS_MAP.put("不在",       new String[]{"FailedAttempt",      "不在"});
        STATUS_MAP.put("持戻",       new String[]{"FailedAttempt",      "持ち戻り"});
        STATUS_MAP.put("保管",       new String[]{"AvailableForPickup", "保管中"});
        STATUS_MAP.put("返送",       new String[]{"Exception",          "返送中"});
        STATUS_MAP.put("調査",       new String[]{"Exception",          "調査中"});
        STATUS_MAP.put("集荷済み",   new String[]{"InTransit",          "集荷済み"});
        STATUS_MAP.put("集荷",       new String[]{"InTransit",          "集荷済み"});
        STATUS_MAP.put("輸送中",     new String[]{"InTransit",          "輸送中"});
        STATUS_MAP.put("到着",       new String[]{"InTransit",          "到着"});
        STATUS_MAP.put("積込",       new String[]{"InTransit",          "積込み"});
    }

    public static String[] mapStatus(String text) {
        for (Map.Entry<String, String[]> e : STATUS_MAP.entrySet()) {
            if (text.contains(e.getKey())) return e.getValue();
        }
        return new String[]{"InTransit", text.length() > 15 ? text.substring(0, 15) : text};
    }

    /** 国内小口追跡 */
    public static JapanPostScraper.TrackResult fetch(String trackingNumber) {
        String url = String.format(TRACK_URL, trackingNumber);
        try {
            Document doc = SslHelper.apply(Jsoup.connect(url)
                .userAgent(UA)
                .header("Accept-Language", "ja,en;q=0.9")
                .timeout(15_000))
                .execute()
                .charset("Shift_JIS")
                .parse();

            String bodyText = doc.body().text();
            Log.d(TAG, "body(200): " + bodyText.substring(0, Math.min(200, bodyText.length())));

            // noscript / JS必須ページチェック
            if (bodyText.contains("JavaScript") && bodyText.length() < 500) {
                Log.w(TAG, "JS-only page");
                return null;
            }

            // テーブル行を抽出
            List<JapanPostScraper.TrackEvent> events = new ArrayList<>();
            Elements rows = doc.select("table tr");
            for (Element row : rows) {
                Elements cells = row.select("td");
                // NX テーブル: 連番(c0) | 伝票番号(c1) | 最新状況(c2) | 受付日(c3) | ...
                if (cells.size() >= 3) {
                    String statusCell = cells.get(2).text().trim(); // 最新状況
                    String trackCell  = cells.get(1).text().trim(); // 伝票番号
                    Log.d(TAG, "row: status=[" + statusCell + "] track=[" + trackCell + "]");
                    if (!statusCell.isEmpty() && !statusCell.equals("最新状況")) {
                        // description=最新状況, location=伝票番号
                        events.add(new JapanPostScraper.TrackEvent(statusCell, trackCell, ""));
                    }
                }
            }

            Log.d(TAG, "events: " + events.size());

            if (!events.isEmpty()) {
                JapanPostScraper.TrackEvent latest = events.get(events.size() - 1);
                String detail = latest.description.isEmpty() ? latest.location : latest.description;
                String[] mapped = mapStatus(detail);
                return new JapanPostScraper.TrackResult(mapped[0], mapped[1], events, url, null);
            }

            // テーブルがなければ body テキストから
            String[] mapped = mapStatus(bodyText);
            if (!"InTransit".equals(mapped[0]) || bodyText.contains("配達完了")) {
                List<JapanPostScraper.TrackEvent> ev = new ArrayList<>();
                ev.add(new JapanPostScraper.TrackEvent("", mapped[1], ""));
                return new JapanPostScraper.TrackResult(mapped[0], mapped[1], ev, url, null);
            }

            return null;

        } catch (Exception e) {
            Log.w(TAG, "fetch failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * 航空便追跡 (tracking.nittsu.co.jp)
     * スクリーンショットに表示されていた航空便ページ用
     */
    public static JapanPostScraper.TrackResult fetchAir(String trackingNumber) {
        String url = String.format(AIR_URL, trackingNumber);
        try {
            Document doc = SslHelper.apply(Jsoup.connect(url)
                .userAgent(UA)
                .header("Accept-Language", "ja,en;q=0.9")
                .timeout(15_000))
                .execute()
                .charset("Shift_JIS")
                .parse();

            String bodyText = doc.body().text();
            Log.d(TAG, "air body(200): " + bodyText.substring(0, Math.min(200, bodyText.length())));

            if (bodyText.contains("JavaScript") && bodyText.length() < 500) {
                Log.w(TAG, "air: JS-only page");
                return null;
            }

            List<JapanPostScraper.TrackEvent> events = new ArrayList<>();
            Elements rows = doc.select("table tr");
            for (Element row : rows) {
                Elements cells = row.select("td");
                if (cells.size() >= 3) {
                    String statusCell = cells.get(2).text().trim();
                    String trackCell  = cells.get(1).text().trim();
                    if (!statusCell.isEmpty() && !statusCell.equals("最新状況")) {
                        events.add(new JapanPostScraper.TrackEvent(statusCell, trackCell, ""));
                    }
                }
            }

            Log.d(TAG, "air events: " + events.size());

            if (!events.isEmpty()) {
                JapanPostScraper.TrackEvent latest = events.get(events.size() - 1);
                String detail = latest.description.isEmpty() ? latest.location : latest.description;
                String[] mapped = mapStatus(detail);
                return new JapanPostScraper.TrackResult(mapped[0], mapped[1], events, url, null);
            }

            // body テキストフォールバック
            String[] mapped = mapStatus(bodyText);
            List<JapanPostScraper.TrackEvent> ev = new ArrayList<>();
            ev.add(new JapanPostScraper.TrackEvent("", mapped[1], ""));
            return new JapanPostScraper.TrackResult(mapped[0], mapped[1], ev, url, null);

        } catch (Exception e) {
            Log.w(TAG, "fetchAir failed: " + e.getMessage());
            return null;
        }
    }
}
