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
 * ヤマト運輸 追跡照会スクレイパー
 * 追跡番号: 12桁数字
 *
 * POST: https://toi.kuronekoyamato.co.jp/cgi-bin/tneko
 * params: number00=1, number01=<追跡番号>
 * 応答: div.tracking-box-area > div.data.state にステータステキスト
 */
public class YamatoScraper {

    private static final String POST_URL =
            "https://toi.kuronekoyamato.co.jp/cgi-bin/tneko";

    public static final String PUBLIC_URL =
            "https://toi.kuronekoyamato.co.jp/cgi-bin/tneko";

    private static final String UA =
            "Mozilla/5.0 (Linux; Android 9; FZ-N1) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36";

    private static final Map<String, String[]> STATUS_MAP = new LinkedHashMap<>();
    static {
        STATUS_MAP.put("配達完了",   new String[]{"Delivered",         "配達完了"});
        STATUS_MAP.put("お届け済み", new String[]{"Delivered",         "配達済み"});
        STATUS_MAP.put("配達中",     new String[]{"OutForDelivery",    "配達中"});
        STATUS_MAP.put("不在",       new String[]{"FailedAttempt",     "不在持ち戻り"});
        STATUS_MAP.put("持ち戻り",   new String[]{"FailedAttempt",     "持ち戻り"});
        STATUS_MAP.put("保管中",     new String[]{"AvailableForPickup","保管中"});
        STATUS_MAP.put("返送",       new String[]{"Exception",         "返送中"});
        STATUS_MAP.put("荷物受付",   new String[]{"InTransit",         "荷物受付"});
        STATUS_MAP.put("発送",       new String[]{"InTransit",         "発送"});
        STATUS_MAP.put("輸送中",     new String[]{"InTransit",         "輸送中"});
        STATUS_MAP.put("作業店到着", new String[]{"InTransit",         "作業店到着"});
        STATUS_MAP.put("到着",       new String[]{"InTransit",         "到着"});
    }

    public static JapanPostScraper.TrackResult fetch(String trackingNumber) {
        String numClean = trackingNumber.replace("-", "");

        Document doc;
        try {
            doc = SslHelper.apply(Jsoup.connect(POST_URL)
                    .userAgent(UA)
                    .header("Accept-Language", "ja,en;q=0.9")
                    .header("Referer", POST_URL)
                    .data("number00", "1")
                    .data("number01", numClean)
                    .timeout(20_000))
                    .post();
        } catch (IOException e) {
            return new JapanPostScraper.TrackResult("NotFound", "情報なし",
                    new ArrayList<>(), PUBLIC_URL, "通信エラー: " + e.getMessage());
        }

        // ── 1) 詳細履歴セクション (tracking-invoice-block-detail ol li) を優先パース ──
        //    全イベントがタイムスタンプ付きで並ぶので、最新ステータスを正確に取得できる
        List<JapanPostScraper.TrackEvent> events = new ArrayList<>();
        String currentStatusText = null;

        // 詳細セクションのヘッダーから現在ステータスを取得
        // h4.tracking-invoice-block-state-title = "配達中" / "配達完了" 等
        Element stateTitle = doc.selectFirst("h4.tracking-invoice-block-state-title");
        if (stateTitle != null) {
            currentStatusText = stateTitle.text().trim();
            android.util.Log.d("Yamato", "detail header status=[" + currentStatusText + "]");
        }

        // 詳細履歴リスト: ol > li (時系列順、上が古い→下が新しい)
        Elements detailItems = doc.select("div.tracking-invoice-block-detail ol li");
        for (Element li : detailItems) {
            Element itemDiv = li.selectFirst("div.item");
            Element dateDiv = li.selectFirst("div.date");
            if (itemDiv == null) continue;

            String itemText = itemDiv.text().trim();
            String dateText = dateDiv != null ? dateDiv.text().trim() : "";
            String desc = itemText + (dateText.isEmpty() ? "" : " " + dateText);

            android.util.Log.d("Yamato", "detail event: [" + itemText + "] date=[" + dateText + "]");
            events.add(new JapanPostScraper.TrackEvent(desc, numClean, dateText));
        }

        // ── 2) 詳細がなければサマリーボックスにフォールバック ──
        if (events.isEmpty()) {
            Elements boxes = doc.select("div.tracking-box-area");
            for (Element box : boxes) {
                if (box.hasClass("no-item")) continue;

                Element stateDiv = box.selectFirst("div.data.state");
                if (stateDiv == null) continue;
                String stateText = stateDiv.text().trim();
                if (stateText.isEmpty()) continue;

                Element dateDiv = box.selectFirst("div.data.date");
                String dateText = dateDiv != null ? dateDiv.text().trim() : "";

                android.util.Log.d("Yamato", "summary box: state=[" + stateText + "]");

                String cleanState = stateText.replaceAll("^[▶►▷\\s]+", "").trim();
                if (currentStatusText == null) currentStatusText = cleanState;
                String desc = cleanState + (dateText.isEmpty() ? "" : " " + dateText);
                events.add(new JapanPostScraper.TrackEvent(desc, numClean, dateText));
            }
        }

        if (events.isEmpty()) {
            return new JapanPostScraper.TrackResult("NotFound", "情報なし",
                    new ArrayList<>(), PUBLIC_URL, "追跡データが見つかりませんでした");
        }

        // ── 3) ステータス判定: 詳細ヘッダー > 最新イベント(末尾) > 先頭イベント ──
        String statusSource;
        if (currentStatusText != null && !currentStatusText.isEmpty()) {
            // 詳細ヘッダーの現在ステータスが最も信頼性が高い
            statusSource = currentStatusText;
        } else {
            // 最後のイベント（最新）のdescriptionを使用
            statusSource = events.get(events.size() - 1).description;
        }
        String[] mapped = mapStatus(statusSource);
        android.util.Log.d("Yamato", "final status=[" + mapped[0] + "] label=[" + mapped[1]
                + "] from=[" + statusSource + "]");
        return new JapanPostScraper.TrackResult(mapped[0], mapped[1], events, PUBLIC_URL, null);
    }

    private static String[] mapStatus(String detail) {
        for (Map.Entry<String, String[]> e : STATUS_MAP.entrySet()) {
            if (detail.contains(e.getKey())) return e.getValue();
        }
        String label = detail.length() > 15 ? detail.substring(0, 15) : detail;
        return new String[]{"InTransit", label};
    }
}
