package com.misagi.jptracker;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;

import androidx.appcompat.app.AppCompatActivity;

/**
 * 追跡結果表示アクティビティ
 * 各キャリアの追跡ページをWebViewで表示
 */
public class TrackingActivity extends AppCompatActivity {

    public static final String EXTRA_TRACKING_URL = "tracking_url";
    public static final String EXTRA_CARRIER       = "carrier";
    public static final String EXTRA_TRACKING_NUM  = "tracking_num";
    public static final String EXTRA_RAW           = "raw";

    // savedInstanceState 復元用キー
    private static final String KEY_URL     = "saved_url";
    private static final String KEY_CARRIER = "saved_carrier";

    private WebView webView;
    private ProgressBar progressBar;
    private TextView tvCarrier;
    private TextView tvNum;
    private Button btnBrowser;
    private Button btnBack;
    private Button btnCopy;
    private Button btnSelectCarrier;

    private String trackingUrl;
    private String carrier;
    private String trackingNum;

    // 各キャリア自動入力は1回のみ（onPageFinished無限ループ防止）
    private boolean sbsAutoFilled   = false;
    private boolean seinoAutoFilled = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_tracking);

        webView          = findViewById(R.id.webView);
        progressBar      = findViewById(R.id.progressBarTracking);
        tvCarrier        = findViewById(R.id.tvCarrier);
        tvNum            = findViewById(R.id.tvTrackingNum);
        btnBrowser       = findViewById(R.id.btnOpenBrowser);
        btnBack          = findViewById(R.id.btnBack);
        btnCopy          = findViewById(R.id.btnCopyNum);
        btnSelectCarrier = findViewById(R.id.btnSelectCarrier);

        // Intent から基本値を取得
        trackingUrl  = getIntent().getStringExtra(EXTRA_TRACKING_URL);
        carrier      = getIntent().getStringExtra(EXTRA_CARRIER);
        trackingNum  = getIntent().getStringExtra(EXTRA_TRACKING_NUM);

        // 画面回転・プロセス復帰時は savedInstanceState を優先
        if (savedInstanceState != null) {
            String savedUrl     = savedInstanceState.getString(KEY_URL);
            String savedCarrier = savedInstanceState.getString(KEY_CARRIER);
            if (savedUrl     != null) trackingUrl = savedUrl;
            if (savedCarrier != null) carrier      = savedCarrier;
        }

        tvCarrier.setText(carrier != null ? carrier : "");
        tvNum.setText("追跡番号: " + (trackingNum != null ? trackingNum : ""));

        // WebView設定
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        // モバイルUA — 各サイトがスマホ版レイアウトを返す
        ws.setUserAgentString(
                "Mozilla/5.0 (Linux; Android 10; K) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36");
        // SBS即配: saqura-web.com が HTTPS→HTTP 302 リダイレクトするため許可
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedSslError(WebView view,
                    android.webkit.SslErrorHandler handler, android.net.http.SslError error) {
                // SSL証明書エラーを無視して続行（saqura-web.com等対応）
                handler.proceed();
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (progressBar != null) {
                    progressBar.setVisibility(View.GONE);
                }
                // 福山通運: フォームページが開いたら追跡番号を自動入力して送信
                // autoNo= パラメータが URL に含まれている場合のみ実行（1回限り）
                if (url != null
                        && url.contains("fukuyama-tsuun.com/corp/tracking_no_hunt")
                        && url.contains("autoNo=")) {
                    int idx = url.indexOf("autoNo=") + "autoNo=".length();
                    String autoNo = url.substring(idx);
                    view.evaluateJavascript(
                        "(function(){" +
                        "  var inp = document.getElementById('tracking_no_hunt');" +
                        "  var frm = document.getElementById('tracking_no_huntForm');" +
                        "  if(inp && frm){" +
                        "    inp.value='" + autoNo + "';" +
                        "    frm.submit();" +
                        "  }" +
                        "})();", null);
                }
                // SBS即配: saqura-web.com ページが開いたら trackingNum を最初の入力欄に注入
                // (リダイレクトでURLパラメータが消えるためアプリ変数から取得)
                if (url != null
                        && url.contains("saqura-web.com/SBS_LTRC")
                        && trackingNum != null && !trackingNum.isEmpty()
                        && !sbsAutoFilled) {
                    sbsAutoFilled = true;
                    final String no = trackingNum;
                    view.postDelayed(() -> view.evaluateJavascript(
                        "(function(){" +
                        "  var inp = document.querySelectorAll('input[type=\"text\"]')[0];" +
                        "  if(inp){ inp.value='" + no + "'; }" +
                        "  var btn = document.querySelector('input[value=\"検索開始\"]')" +
                        "         || document.querySelector('input[type=\"submit\"]')" +
                        "         || document.querySelector('button[type=\"submit\"]');" +
                        "  if(btn) btn.click();" +
                        "})();", null), 800);
                }
                // 西濃運輸: GNPNO1パラメータを取得してフォームに自動入力→検索実行
                if (url != null
                        && url.contains("track.seino.co.jp/cgi-bin/gnpquery.pgm")
                        && url.contains("GNPNO1=")
                        && !seinoAutoFilled) {
                    seinoAutoFilled = true;
                    int idx = url.indexOf("GNPNO1=") + "GNPNO1=".length();
                    String gnpNo = url.substring(idx);
                    int amp = gnpNo.indexOf('&');
                    if (amp >= 0) gnpNo = gnpNo.substring(0, amp);
                    final String no = gnpNo;
                    view.postDelayed(() -> view.evaluateJavascript(
                        "(function(){" +
                        "  var inp = document.querySelector('input[name=\"GNPNO1\"]')" +
                        "         || document.querySelector('input[placeholder*=\"10\"]')" +
                        "         || document.querySelector('input[type=\"text\"]');" +
                        "  if(inp){" +
                        "    inp.value='" + no + "';" +
                        "    var frm = inp.form;" +
                        "    if(frm) frm.submit();" +
                        "  }" +
                        "})();", null), 500);
                }
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (progressBar == null) return;
                if (newProgress < 100) {
                    progressBar.setVisibility(View.VISIBLE);
                    progressBar.setProgress(newProgress);
                } else {
                    progressBar.setVisibility(View.GONE);
                }
            }
        });

        // 画面復帰時は WebView の状態を復元、初回はURLをロード
        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            if (trackingUrl != null) {
                webView.loadUrl(trackingUrl);
            } else {
                webView.loadData(
                    "<html><body><p>追跡URLが取得できませんでした</p></body></html>",
                    "text/html", "utf-8");
            }
        }

        // 📋 追跡番号コピーボタン
        btnCopy.setOnClickListener(v -> {
            String toCopy = (trackingNum != null && !trackingNum.isEmpty())
                    ? trackingNum
                    : getIntent().getStringExtra(EXTRA_RAW);
            if (toCopy != null && !toCopy.isEmpty()) {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("tracking", toCopy));
                    Toast.makeText(this, "📋 コピーしました: " + toCopy, Toast.LENGTH_SHORT).show();
                }
            }
        });

        // 🔄 キャリア切り替えダイアログ
        btnSelectCarrier.setOnClickListener(v -> showCarrierSelector());

        // 外部ブラウザで開くボタン
        btnBrowser.setOnClickListener(v -> {
            if (trackingUrl != null) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(trackingUrl)));
                } catch (Exception e) {
                    Toast.makeText(this, "ブラウザを開けませんでした", Toast.LENGTH_SHORT).show();
                }
            }
        });

        btnBack.setOnClickListener(v -> finish());
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        // 現在のURL・キャリア名・WebView履歴を保存
        if (trackingUrl != null) outState.putString(KEY_URL, trackingUrl);
        if (carrier     != null) outState.putString(KEY_CARRIER, carrier);
        if (webView     != null) webView.saveState(outState);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (webView != null) webView.onPause();
    }

    /** WebView内から別キャリアの追跡ページに切り替えるダイアログ */
    private void showCarrierSelector() {
        if (isFinishing() || isDestroyed()) return;
        if (trackingNum == null || trackingNum.isEmpty()) {
            Toast.makeText(this, "追跡番号が不明です", Toast.LENGTH_SHORT).show();
            return;
        }
        List<CarrierDetector.TrackingOption> opts = CarrierDetector.buildOptions(trackingNum);
        if (opts.isEmpty()) {
            Toast.makeText(this, "追跡先の候補がありません", Toast.LENGTH_SHORT).show();
            return;
        }
        List<String> labels = new ArrayList<>();
        List<String> urls   = new ArrayList<>();
        for (CarrierDetector.TrackingOption opt : opts) {
            labels.add(opt.label);
            urls.add(opt.url);
        }
        String[] labelArr = labels.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("🔄 追跡先を切り替え\n" + trackingNum)
                .setItems(labelArr, (dialog, which) -> {
                    if (isFinishing() || isDestroyed() || webView == null) return;
                    trackingUrl = urls.get(which);
                    carrier     = labels.get(which);
                    tvCarrier.setText(carrier);
                    progressBar.setVisibility(View.VISIBLE);
                    webView.loadUrl(trackingUrl);
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.stopLoading();
            webView.setWebViewClient(null);
            webView.setWebChromeClient(null);
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
