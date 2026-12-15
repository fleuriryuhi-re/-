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
 * 佐川急便 追跡照会スクレイパー
 * 追跡番号: 12桁数字
 */
public class SagawaScraper {

    public static final String PUBLIC_URL =
            "https://k2k.sagawa-exp.co.jp/p/sagawa/web/okurijosearch.do?okurijoNo=%s";

    private static final String UA =
            "Mozilla/5.0 (Linux; Android 9; FZ-N1) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36";

    private static final Map<String, String[]> STATUS_MAP = new LinkedHashMap<>();
    static {
        STATUS_MAP.put("配達完了",   new String[]{"Delivered",         "配達完了"});
        STATUS_MAP.put("お届け済み", new String[]{"Delivered",         "配達済み"});
        STATUS_MAP.put("配達中",     new String[]{"OutForDelivery",    "配達中"});
        STATUS_MAP.put("不在",       new String[]{"FailedAttempt",     "不在"});
        STATUS_MAP.put("持戻",       new String[]{"FailedAttempt",     "持ち戻り"});
        STATUS_MAP.put("保管",       new String[]{"AvailableForPickup","保管中"});
        STATUS_MAP.put("返送",       new String[]{"Exception",         "返送中"});
        STATUS_MAP.put("調査",       new String[]{"Exception",         "調査中"});
        STATUS_MAP.put("集荷",       new String[]{"InTransit",         "集荷済み"});
        STATUS_MAP.put("仕分",       new String[]{"InTransit",         "仕分け中"});
        STATUS_MAP.put("輸送中",     new String[]{"InTransit",         "輸送中"});
        STATUS_MAP.put("到着",       new String[]{"InTransit",         "到着"});
    }

    private static final String INPUT_URL =
            "https://k2k.sagawa-exp.co.jp/p/sagawa/web/okurijoinput.jsp";

    public static JapanPostScraper.TrackResult fetch(String trackingNumber) {
        String url = String.format(PUBLIC_URL, trackingNumber);

        Document doc;
        try {
            // Step 1: 入力ページでセッションクッキーを取得
            org.jsoup.Connection.Response inputResp = SslHelper.apply(Jsoup.connect(INPUT_URL)
                    .userAgent(UA)
                    .header("Accept-Language", "ja,en;q=0.9")
                    .timeout(15_000)
                    .followRedirects(false))
                    .execute();

            java.util.Map<String, String> cookies = inputResp.cookies();
            android.util.Log.d("Sagawa", "input status=" + inputResp.statusCode()
                    + " cookies=" + cookies.keySet());

            // sys_sorry へのリダイレクト = メンテナンス中
            if (inputResp.statusCode() == 302 || inputResp.statusCode() == 301) {
                String loc = inputResp.header("Location");
                if (loc != null && loc.contains("sys_sorry")) {
                    android.util.Log.d("Sagawa", "maintenance redirect -> " + loc);
                    return new JapanPostScraper.TrackResult("Exception", "メンテナンス中",
                            new ArrayList<>(), url, "佐川急便の追跡システムは現在メンテナンス中です");
                }
            }

            // Step 2: クッキー付きで追跡検索
            org.jsoup.Connection.Response resp = SslHelper.apply(Jsoup.connect(url)
                    .userAgent(UA)
                    .header("Accept-Language", "ja,en;q=0.9")
                    .header("Referer", INPUT_URL)
                    .cookies(cookies)
                    .timeout(20_000)
                    .followRedirects(false))
                    .execute();

            android.util.Log.d("Sagawa", "search status=" + resp.statusCode());

            if (resp.statusCode() == 302 || resp.statusCode() == 301) {
                String loc = resp.header("Location");
                if (loc != null && loc.contains("sys_sorry")) {
                    return new JapanPostScraper.TrackResult("Exception", "メンテナンス中",
                            new ArrayList<>(), url, "佐川急便の追跡システムは現在メンテナンス中です");
                }
            }

            doc = resp.parse();
        } catch (IOException e) {
            return new JapanPostScraper.TrackResult("NotFound", "情報なし",
                    new ArrayList<>(), url, "通信エラー: " + e.getMessage());
        }

        String bodyText = doc.text();
        android.util.Log.d("Sagawa", "body snippet: " + bodyText.substring(0, Math.min(200, bodyText.length())));

        if (bodyText.contains("システムメンテナンス") || bodyText.contains("sys_sorry") ||
            bodyText.contains("一時的に停止")) {
            return new JapanPostScraper.TrackResult("Exception", "メンテナンス中",
                    new ArrayList<>(), url, "佐川急便の追跡システムは現在メンテナンス中です");
        }

        if (bodyText.contains("該当する荷物はありません") ||
            bodyText.contains("伝票番号未登録") ||
            bodyText.contains("お問い合わせ番号")) {
            return new JapanPostScraper.TrackResult("NotFound", "情報なし",
                    new ArrayList<>(), url, null);
        }

        List<JapanPostScraper.TrackEvent> events = parseEvents(doc);

        if (events.isEmpty()) {
            return new JapanPostScraper.TrackResult("NotFound", "情報なし",
                    new ArrayList<>(), url, "追跡データが見つかりませんでした");
        }

        // 佐川は古い順→末尾が最新イベント
        JapanPostScraper.TrackEvent latest = events.get(events.size() - 1);
        String[] mapped = mapStatus(latest.description);
        return new JapanPostScraper.TrackResult(mapped[0], mapped[1], events, url, null);
    }

    private static List<JapanPostScraper.TrackEvent> parseEvents(Document doc) {
        List<JapanPostScraper.TrackEvent> events = new ArrayList<>();
        Elements tables = doc.select("table");
        Element bestTable = null;
        int maxRows = 0;
        for (Element t : tables) {
            int r = t.select("tr").size();
            if (r > maxRows) { maxRows = r; bestTable = t; }
        }
        if (bestTable == null) return events;

        for (Element row : bestTable.select("tr")) {
            Elements cols = row.select("td");
            if (cols.size() < 2) continue;
            String detail   = cols.get(0).text().trim();
            String location = cols.size() > 1 ? cols.get(1).text().trim() : "";
            String dateStr  = cols.size() > 2 ? cols.get(2).text().trim() : "";
            if (detail.isEmpty()) continue;
            events.add(new JapanPostScraper.TrackEvent(detail, location, dateStr));
        }
        return events;
    }

    private static String[] mapStatus(String detail) {
        return mapStatusPublic(detail);
    }

    /** MainActivity の WebView パスからも呼べるよう public に公開 */
    public static String[] mapStatusPublic(String detail) {
        for (Map.Entry<String, String[]> e : STATUS_MAP.entrySet()) {
            if (detail.contains(e.getKey())) return e.getValue();
        }
        return new String[]{"InTransit", detail.length() > 15 ? detail.substring(0, 15) : detail};
    }
}
