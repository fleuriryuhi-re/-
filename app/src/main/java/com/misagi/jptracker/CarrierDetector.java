package com.misagi.jptracker;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 日本の主要物流キャリア 追跡番号検出 & URL生成
 *
 * 対応キャリア:
 *   - 日本郵便   (ゆうパック, EMS, 書留, 簡易書留, 国際小包)
 *   - ヤマト運輸 (宅急便, ネコポス, 宅急便コンパクト)
 *   - 佐川急便   (飛脚宅配便)
 *   - 西濃運輸   (カンガルー便)
 *   - 福山通運   (フクツー宅配便)
 *   - SBS即配    (SBSグループ 即配サービス)
 *   - NX日本通運 (Nippon Express / 旧ペリカン便系)
 *
 * GS1-128 / GS1 DataMatrix のアプリケーション識別子(AI)も解析する
 *
 * 【追跡番号 桁数マップ (概要)】
 *   12桁: ヤマト(6xx-8xx) / 佐川(0xx-5xx) / SBS即配(9xx) / 日本郵便(残)
 *   13桁: 日本郵便 (書留・簡易書留・レターパック等)
 *   11桁: 西濃運輸 / NX日本通運 (先頭桁で区別 — 要実機確認)
 *   国際: EMS/書留/小形包装物 — IPC S10 (アルファベット2+数字8+国コード2)
 *
 * ※ 11桁はキャリアが複数重なるため、実際にスキャンした伝票の先頭桁で
 *   seino/nx 判定を随時チューニングすること。
 */
public class CarrierDetector {

    public enum Carrier {
        JAPAN_POST     ("日本郵便",   "🏣"),
        YAMATO         ("ヤマト運輸", "🐱"),
        SAGAWA         ("佐川急便",   "🚐"),
        SEINO          ("西濃運輸",   "🦘"),
        FUKUYAMA       ("福山通運",   "🐳"),
        SBS_SOKUHAI    ("SBS即配",    "🟢"),
        NIPPON_EXPRESS ("NX日本通運", "🔷"),
        SF_EXPRESS     ("SF Express",   "🌐"),
        AMAZON         ("Amazon",      "📦"),
        UNKNOWN        ("不明",        "❓");

        public final String displayName;
        public final String emoji;

        Carrier(String displayName, String emoji) {
            this.displayName = displayName;
            this.emoji = emoji;
        }
    }

    /** 追跡先候補 (キャリア選択ダイアログ用) */
    public static class TrackingOption {
        public final String label;   // 表示名 (例: "🐱 ヤマト運輸")
        public final String url;
        public TrackingOption(String label, String url) {
            this.label = label;
            this.url = url;
        }
    }

    public static class DetectionResult {
        public final Carrier carrier;
        public final String trackingNumber;   // 正規化後の追跡番号
        public final String trackingUrl;
        public final String rawInput;
        public final String description;

        public DetectionResult(Carrier carrier, String trackingNumber,
                               String trackingUrl, String rawInput, String description) {
            this.carrier = carrier;
            this.trackingNumber = trackingNumber;
            this.trackingUrl = trackingUrl;
            this.rawInput = rawInput;
            this.description = description;
        }
    }

    /**
     * 追跡番号から全キャリアの追跡先候補リストを生成する
     * (TrackingActivityの「キャリア選択」ダイアログ用)
     */
    public static List<TrackingOption> buildOptions(String trackingNumber) {
        List<TrackingOption> opts = new ArrayList<>();
        if (trackingNumber == null || trackingNumber.isEmpty()) return opts;

        // SF Express (SFで始まる番号)
        if (trackingNumber.toUpperCase().startsWith("SF") && trackingNumber.length() >= 12) {
            opts.add(new TrackingOption("🌐 SF Express", sfExpressUrl(trackingNumber)));
            return opts;
        }

        // Amazon DA番号はそのまま処理
        if (trackingNumber.toUpperCase().startsWith("DA") && trackingNumber.length() >= 12) {
            opts.add(new TrackingOption("📦 Amazon (注文履歴)", amazonUrl()));
            return opts;
        }

        String d = trackingNumber.replaceAll("[^0-9]", "");
        // 数字部分が12桁ならヤマト・佐川・日本郵便を候補に
        // a数字a バーコードで来た場合も含め、西濃・NX・福山も末尾に追加
        if (d.length() == 12) {
            opts.add(new TrackingOption("🐱 ヤマト運輸", yamatoUrl(d)));
            opts.add(new TrackingOption("🚐 佐川急便",   sagawaUrl(d)));
            opts.add(new TrackingOption("🏣 日本郵便",   jpPostUrl(d)));
            opts.add(new TrackingOption("🟢 SBS即配",
                    "http://www.saqura-web.com/SBS_LTRC/"));
            opts.add(new TrackingOption("🦘 西濃運輸",
                    "https://track.seino.co.jp/cgi-bin/gnpquery.pgm?GNPNO1=" + d));
            opts.add(new TrackingOption("🔷 NX日本通運",
                    "https://lp-trace.nittsu.co.jp/web/webarpaa702.srv?denpyoNo1=" + d));
            opts.add(new TrackingOption("🐳 福山通運",   fukuyamaUrl(d)));
        } else if (d.length() == 11) {
            if (d.charAt(0) == '4' || d.charAt(0) == '6') {
                // 先頭4,6 = 簡易書留 (確認済)
                opts.add(new TrackingOption("🏣 日本郵便 (簡易書留)", jpPostUrl(d)));
            } else {
                opts.add(new TrackingOption("🏣 日本郵便",   jpPostUrl(d)));
            }
            opts.add(new TrackingOption("🦘 西濃運輸",
                    "https://track.seino.co.jp/cgi-bin/gnpquery.pgm?GNPNO1=" + d));
            opts.add(new TrackingOption("🔷 NX日本通運",
                    "https://lp-trace.nittsu.co.jp/web/webarpaa702.srv?denpyoNo1=" + d));
            opts.add(new TrackingOption("🐳 福山通運",  fukuyamaUrl(d)));
        } else if (d.length() == 10) {
            opts.add(new TrackingOption("🐳 福山通運",  fukuyamaUrl(d)));
            opts.add(new TrackingOption("🦘 西濃運輸",
                    "https://track.seino.co.jp/cgi-bin/gnpquery.pgm?GNPNO1=" + d));
            opts.add(new TrackingOption("🏣 日本郵便",  jpPostUrl(d)));
        } else if (d.length() == 13) {
            opts.add(new TrackingOption("🏣 日本郵便",   jpPostUrl(d)));
            opts.add(new TrackingOption("🔷 NX日本通運",
                    "https://lp-trace.nittsu.co.jp/web/webarpaa702.srv?denpyoNo1=" + d));
            opts.add(new TrackingOption("🐳 福山通運",   fukuyamaUrl(d)));
        } else if (d.length() == 14) {
            // NX日本通運 大口・14桁、ヤマト14桁(先頭0以外)、日本郵便EMSなど
            opts.add(new TrackingOption("🔷 NX日本通運",
                    "https://lp-trace.nittsu.co.jp/web/webarpaa702.srv?denpyoNo1=" + d));
            opts.add(new TrackingOption("🏣 日本郵便",   jpPostUrl(d)));
            opts.add(new TrackingOption("🐱 ヤマト運輸", yamatoUrl(d)));
            opts.add(new TrackingOption("🐳 福山通運",   fukuyamaUrl(d)));
            opts.add(new TrackingOption("🦘 西濃運輸",
                    "https://track.seino.co.jp/cgi-bin/gnpquery.pgm?GNPNO1=" + d));
        } else {
            // 国際・その他
            opts.add(new TrackingOption("🏣 日本郵便",   jpPostUrl(trackingNumber)));
            opts.add(new TrackingOption("🔷 NX日本通運",
                    "https://lp-trace.nittsu.co.jp/web/webarpaa702.srv?denpyoNo1=" + trackingNumber));
            opts.add(new TrackingOption("🐳 福山通運",   fukuyamaUrl(trackingNumber)));
        }
        // 国際番号を含む場合は17trackも追加
        if (trackingNumber.matches("(?i)[A-Z]{2}[0-9]+[A-Z]{2}")) {
            opts.add(new TrackingOption("🌐 17track (国際)",
                    "https://t.17track.net/ja#nums=" + trackingNumber));
        }
        return opts;
    }

    // ===== 追跡番号パターン =====

    // 国際郵便 / EMS / 書留 / 小形包装物 — IPC S10 フォーマット
    //   標準 12文字: [A-Z]{2} + \d{8} + [A-Z]{2}
    //   中国郵政系 13文字: [A-Z]{2} + \d{9} + [A-Z]{2}  ← 9桁シリアルを使う
    //   例: EA12345678JP  (日本→海外 EMS, 8桁)
    //       CN123456789JP (中国郵政 EMS → 日本着荷, 9桁)
    //       RA12345678CN  (中国→日本 書留, 8桁)
    // サービス識別子: E=EMS, R=Registered, V=Value, C=Insured, L=Letter(Air), S=Surface小包 等
    private static final Pattern IPC_S10 =
            Pattern.compile("\\b([A-Z]{2}\\d{8,9}[A-Z]{2})\\b");

    // CN + 数字 + JP 形式 (中国郵政EMS / 中国から日本向け国際郵便の典型フォーマット)
    //   例: CN123456789JP  (8〜11桁の数字)
    //   IPC S10 より先にマッチさせる
    private static final Pattern CN_JP_EXACT =
            Pattern.compile("(?i)\\b(CN[0-9]{8,11}JP)\\b");

    // 中国→日本 路線プレフィックス付き追跡番号
    //   CNJP + 数字: Cainiao / AliExpress / タオバオ 系の独自フォーマット
    //   例: CNJP12345678901234  (14〜18桁)
    //   日本国内は日本郵便が最終配送を担うケースが多い
    private static final Pattern CN_JP_ROUTE =
            Pattern.compile("(?i)\\b(CNJP[0-9]{6,18})\\b");

    // 文字 + 数字 + 文字 (Code128 モード切り替え文字が前後に付くバーコード)
    // ヤマト運輸・佐川急便の一部バーコードで見られる形式
    // 例: A123456789012B → 内側12桁で detect12() に渡す
    private static final Pattern ALPHA_DIGITS_ALPHA =
            Pattern.compile("(?i)^[A-Z](\\d{10,14})[A-Z]$");

    // SF Express 追跡番号 (SF + 10〜13桁の数字)
    // 順豊エクスプレス — 中国系国際物流
    private static final Pattern SF_EXPRESS =
            Pattern.compile("(?i)\\b(SF[0-9]{10,13})\\b");

    // Amazon DA追跡番号 (DA + 10〜20桁の英数字)
    private static final Pattern AMAZON_DA =
            Pattern.compile("(?i)\\b(DA[0-9A-Z]{10,20})\\b");

    // GS1-128 AI パーサー (FNC1 = \x1D)
    private static final Pattern GS1_AI00 =
            Pattern.compile("(?:\\(00\\)|00)([0-9]{18})");

    /**
     * バーコードテキストからキャリアを検出して追跡URLを返す
     */
    public static DetectionResult detect(String rawText) {
        if (rawText == null || rawText.trim().isEmpty()) {
            return new DetectionResult(Carrier.UNKNOWN, rawText, null, rawText, "空のバーコード");
        }

        String text = rawText.trim();

        // ---- 0. 文字+数字+文字 (a数字a 形式) ----
        // ヤマト・佐川の一部バーコードでスキャン時に前後に文字が付く
        Matcher mAlpha = ALPHA_DIGITS_ALPHA.matcher(text);
        if (mAlpha.matches()) {
            String inner = mAlpha.group(1);
            if (inner.length() == 12) return detect12(inner, text);
            if (inner.length() == 11) return detect11(inner, text);
            if (inner.length() == 13) return detect13(inner, text);
        }

        // ---- 0b. SF Express 追跡番号 ----
        Matcher mSF = SF_EXPRESS.matcher(text);
        if (mSF.find()) {
            String num = mSF.group(1).toUpperCase();
            return new DetectionResult(
                    Carrier.SF_EXPRESS, num, sfExpressUrl(num), text,
                    "SF Express（順豊エクスプレス）国際物流");
        }

        // ---- 0c. Amazon DA追跡番号 ----
        Matcher mDA = AMAZON_DA.matcher(text);
        if (mDA.find()) {
            String num = mDA.group(1).toUpperCase();
            return new DetectionResult(
                    Carrier.AMAZON, num, amazonUrl(), text,
                    "Amazon 配送");
        }

        // ---- 1. GS1-128 / SSCC (AI 00) 解析 ----
        DetectionResult gs1Result = tryParseGS1(text);
        if (gs1Result != null) return gs1Result;

        // ---- 2a. CN+数字+JP 形式 (中国郵政EMS → 日本着荷) ----
        //  IPC S10 として処理する前に先に捕捉する。
        //  日本郵便の国際追跡URLで追跡する。
        Matcher mcnjp = CN_JP_EXACT.matcher(text);
        if (mcnjp.find()) {
            String num = mcnjp.group(1).toUpperCase();
            return new DetectionResult(
                    Carrier.JAPAN_POST, num,
                    jpPostUrl(num), text,
                    "EMS / 国際小包 (CN→JP) 中国郵政");
        }

        // ---- 2b. 中国→日本 CNJP プレフィックス (Cainiao / 中国通販系) ----
        Matcher mc = CN_JP_ROUTE.matcher(text);
        if (mc.find()) {
            String num = mc.group(1).toUpperCase();
            return new DetectionResult(
                    Carrier.JAPAN_POST, num,
                    jpPostUrl(num), text,
                    "EMS / 国際小包 (CN→JP) ※Cainiao系");
        }

        // ---- 2c. 国際郵便 / EMS (IPC S10 標準フォーマット) ----
        Matcher m = IPC_S10.matcher(text);
        if (m.find()) {
            String num = m.group(1);
            String desc = ipcS10Description(num);
            return new DetectionResult(
                    Carrier.JAPAN_POST, num,
                    jpPostUrl(num), text, desc);
        }

        // ---- 3. 桁数で振り分け ----
        // 数字のみ抽出（ハイフン・スペース等を除去）
        String digits = text.replaceAll("[^0-9]", "");

        switch (digits.length()) {

            case 13:
                // 日本郵便: 書留・簡易書留・レターパック・ゆうメール等
                return detect13(digits, text);

            case 12:
                return detect12(digits, text);

            case 11:
                return detect11(digits, text);

            default:
                // 10〜14桁: 日本郵便でフォールバック検索
                if (digits.length() >= 10 && digits.length() <= 14) {
                    return new DetectionResult(
                            Carrier.JAPAN_POST, digits, jpPostUrl(digits), text,
                            "追跡番号 (キャリア自動判定)");
                }
                return new DetectionResult(Carrier.UNKNOWN, text, null, text,
                        "認識できない形式 (桁数: " + digits.length() + ")");
        }
    }

    // ========================================================================
    // 12桁 振り分け
    // ========================================================================
    //   先頭桁  キャリア
    //   0〜5    佐川急便
    //   6〜8    ヤマト運輸
    //   9       SBS即配  ← 追加
    //   その他  日本郵便（ゆうパック）
    // ========================================================================
    private static DetectionResult detect12(String digits, String raw) {
        char first = digits.charAt(0);
        if (first >= '6' && first <= '8') {
            return yamato(digits, raw);
        } else if (first >= '0' && first <= '5') {
            return sagawa(digits, raw);
        } else if (first == '9') {
            return sbsSokuhai(digits, raw);
        } else {
            return jpPost12(digits, raw);
        }
    }

    // ========================================================================
    // 13桁 振り分け (日本郵便のみ)
    // ========================================================================
    //   先頭2桁  サービス種別 (日本郵便公式バーコード仕様より)
    //   00〜09   書留（一般書留 / 現金書留）
    //   10〜19   簡易書留
    //   20〜29   特定記録 / ゆうメール書留
    //   31〜39   レターパックプラス (370円)
    //   41〜49   レターパックライト (310円)
    //   その他   書留 / ゆうメール等 (フォールバック)
    // ※ 上記は実機スキャン実績ベースの暫定分類。
    //   公式資料で確認でき次第チューニングすること。
    // ========================================================================
    private static DetectionResult detect13(String digits, String raw) {
        int prefix2 = Integer.parseInt(digits.substring(0, 2));
        String desc;
        if (prefix2 <= 9) {
            desc = "書留（一般書留 / 現金書留）";
        } else if (prefix2 <= 19) {
            desc = "簡易書留";
        } else if (prefix2 <= 29) {
            desc = "特定記録 / ゆうメール書留";
        } else if (prefix2 >= 31 && prefix2 <= 39) {
            desc = "レターパックプラス";
        } else if (prefix2 >= 41 && prefix2 <= 49) {
            desc = "レターパックライト";
        } else {
            desc = "書留 / レターパック / ゆうメール";
        }
        return new DetectionResult(Carrier.JAPAN_POST, digits, jpPostUrl(digits), raw, desc);
    }

    // ========================================================================
    // 11桁 振り分け
    // ========================================================================
    //   先頭桁  キャリア（実機スキャンで要確認・調整）
    //   4,6     日本郵便 簡易書留（実機スキャン確認済 2026-11）
    //   1〜3    NX日本通運（旧ペリカン便系）
    //   5,7〜9  西濃運輸（カンガルー便）
    //   0       西濃運輸（デフォルト）
    // ========================================================================
    private static DetectionResult detect11(String digits, String raw) {
        char first = digits.charAt(0);
        if (first == '4' || first == '6') {
            // 実機スキャンで先頭4,6 = 日本郵便 簡易書留を確認
            return new DetectionResult(
                    Carrier.JAPAN_POST, digits, jpPostUrl(digits), raw,
                    "簡易書留");
        } else if (first >= '1' && first <= '3') {
            return nipponExpress(digits, raw);
        } else {
            return seino(digits, raw);
        }
    }

    // ========================================================================
    // GS1-128 SSCC (AI 00) 解析
    // ========================================================================
    private static DetectionResult tryParseGS1(String text) {
        // FNC1 or '(' がAIの目印
        if (!text.contains("(") && !text.contains("\u001D")
                && !text.startsWith("00") && !text.startsWith("01")) {
            return null;
        }

        Matcher m00 = GS1_AI00.matcher(text);
        if (!m00.find()) return null;

        String sscc = m00.group(1);

        // ── GS1 プレフィックス別キャリア判定 ──────────────────────────
        // プレフィックスはGS1 Japan 登録情報に基づく (要更新)

        if (sscc.startsWith("0049")) {
            // 日本郵便 (GS1プレフィックス 4902370 系)
            String trackNum = sscc.substring(1, 13);
            return new DetectionResult(
                    Carrier.JAPAN_POST, trackNum, jpPostUrl(trackNum),
                    text, "GS1-128 SSCC (ゆうパック)");
        }

        if (sscc.startsWith("0456") || sscc.startsWith("0457")
                || sscc.startsWith("04961318")) {
            // 佐川急便 / SGホールディングス系
            String trackNum = sscc.substring(1, 13);
            return new DetectionResult(
                    Carrier.SAGAWA, trackNum, sagawaUrl(trackNum),
                    text, "GS1-128 SSCC (佐川急便)");
        }

        if (sscc.startsWith("04994167") || sscc.startsWith("04994163")) {
            // ヤマト運輸
            String trackNum = sscc.substring(1, 13);
            return new DetectionResult(
                    Carrier.YAMATO, trackNum, yamatoUrl(trackNum),
                    text, "GS1-128 SSCC (ヤマト運輸)");
        }

        // SBS即配 (GS1プレフィックス要確認 — スキャン時に "0049xx" が出たらここへ)
        // if (sscc.startsWith("04967...")) → sbsSokuhai

        // NX日本通運 (GS1プレフィックス要確認)
        // if (sscc.startsWith("04987099...")) → nipponExpress

        return new DetectionResult(
                Carrier.UNKNOWN, sscc, null, text,
                "GS1-128 SSCC: " + sscc + " (キャリア未登録)");
    }

    // ========================================================================
    // キャリア別 URL & Result 生成
    // ========================================================================

    private static DetectionResult yamato(String digits, String raw) {
        String formatted = digits.substring(0, 4) + "-"
                + digits.substring(4, 8) + "-"
                + digits.substring(8, 12);
        return new DetectionResult(Carrier.YAMATO, formatted, yamatoUrl(digits), raw,
                "宅急便 / ネコポス / 宅急便コンパクト");
    }

    private static DetectionResult sagawa(String digits, String raw) {
        return new DetectionResult(Carrier.SAGAWA, digits, sagawaUrl(digits), raw,
                "飛脚宅配便");
    }

    private static DetectionResult sbsSokuhai(String digits, String raw) {
        // SBS即配サービス — 12桁、先頭9
        // 追跡URL: http://www.saqura-web.com/SBS_LTRC/ (JS注入で自動入力)
        String url = "http://www.saqura-web.com/SBS_LTRC/";
        return new DetectionResult(Carrier.SBS_SOKUHAI, digits, url, raw,
                "SBS即配サービス");
    }

    private static DetectionResult nipponExpress(String digits, String raw) {
        // NX日本通運 国内小口 / 旧ペリカン便
        // 追跡URL: https://lp-trace.nittsu.co.jp/web/webarpaa702.srv?denpyoNo1=NUMBER
        String url = "https://lp-trace.nittsu.co.jp/web/webarpaa702.srv?denpyoNo1=" + digits;
        return new DetectionResult(Carrier.NIPPON_EXPRESS, digits, url, raw,
                "NX日本通運 国内小口");
    }

    private static DetectionResult seino(String digits, String raw) {
        String url = "https://track.seino.co.jp/cgi-bin/gnpquery.pgm?GNPNO1=" + digits;
        return new DetectionResult(Carrier.SEINO, digits, url, raw,
                "カンガルー便");
    }

    private static DetectionResult jpPost12(String digits, String raw) {
        return new DetectionResult(Carrier.JAPAN_POST, digits, jpPostUrl(digits), raw,
                "ゆうパック");
    }

    // ========================================================================
    // URL ヘルパー
    // ========================================================================

    // ========================================================================
    // IPC S10 国際郵便 サービス識別子 → 説明文
    // ========================================================================
    private static String ipcS10Description(String s10) {
        if (s10 == null || s10.length() < 2) return "国際郵便";

        char svc = s10.charAt(0); // サービス識別子
        // 標準S10=12文字(末尾2文字), 中国郵政系=13文字(末尾2文字)
        String country = s10.length() >= 12 ? s10.substring(s10.length() - 2) : "??";
        boolean isJpOutbound = "JP".equals(country);

        String direction = isJpOutbound ? "日本→" + country : country + "→日本";
        String serviceType;
        switch (svc) {
            case 'E': serviceType = "EMS（国際スピード郵便）"; break;
            case 'R': serviceType = "書留（Registered）"; break;
            case 'V': serviceType = "保険付書留（Value Declared）"; break;
            case 'C': serviceType = "保険付（Insured）"; break;
            case 'L': serviceType = "航空書状・小形包装物"; break;
            case 'S': serviceType = "SAL / 船便小包"; break;
            case 'P': serviceType = "小形包装物"; break;
            case 'U': serviceType = "航空小包"; break;
            case 'A': serviceType = "航空小包（速達）"; break;
            default:  serviceType = "国際郵便"; break;
        }

        return serviceType + " (" + direction + ")";
    }

    private static String jpPostUrl(String num) {
        // search.x/y を付けることで検索ボタン押下済み扱いになり、照会結果に直接遷移する
        return "https://trackings.post.japanpost.jp/services/srv/search/?requestNo1=" + num
                + "&search.x=1&search.y=1";
    }

    /** 17track — 中国郵政EMS / Cainiao など日本郵便URLで追跡できない国際荷物向け */
    private static String track17Url(String num) {
        return "https://t.17track.net/ja#nums=" + num;
    }

    private static String yamatoUrl(String num) {
        // jizen URL は XXXX-XXXX-XXXX 形式で渡すと照会結果に直接遷移する
        String formatted = (num.length() == 12)
                ? num.substring(0, 4) + "-" + num.substring(4, 8) + "-" + num.substring(8, 12)
                : num;
        return "https://jizen.kuronekoyamato.co.jp/jizen/servlet/crjz.b.NQ0010?id=" + formatted;
    }

    private static String sagawaUrl(String num) {
        return "https://k2k.sagawa-exp.co.jp/p/sagawa/web/okurijosearch.do?okurijoNo=" + num;
    }

    /**
     * 福山通運 — フォームはPOST＋CSRFトークン必須のため直接GETで結果表示できない。
     * TrackingActivity の onPageFinished でJavaScriptを注入して自動送信する。
     * autoNo= パラメータはサーバー側では無視されるが、JS注入のトリガーに使用する。
     */
    private static String amazonUrl() {
        return "https://www.amazon.co.jp/gp/css/order-history";
    }

    private static String fukuyamaUrl(String num) {
        return "https://seikyu.fukuyama-tsuun.com/corp/tracking_no_hunt?autoNo=" + num;
    }

    /** SF Express（順豊エクスプレス）— 17track経由で追跡（公式は登録必要） */
    private static String sfExpressUrl(String num) {
        return "https://t.17track.net/ja#nums=" + num;
    }
}
