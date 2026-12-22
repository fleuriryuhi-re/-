package com.misagi.jptracker;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import android.annotation.SuppressLint;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * JpTracker MainActivity
 *
 * ─ Toughpad SDK 接続済み時 ─
 *   ・ハードウェアスキャンキー → SDK が onRead() を直接発火
 *   ・ソフトウェアボタン(トグル): 1回押し=開始 / もう1回押し=停止
 *
 * ─ ZXing フォールバック時 ─
 *   ・ソフトウェアボタン / ハードウェアスキャンキー → カメラ起動
 */
public class MainActivity extends AppCompatActivity {

    private static final String TAG = "JpTracker";
    private String lastViewedTrackingNumber;

    private static final int SCAN_KEYCODE_1 = 0x12F; // 303
    private static final int SCAN_KEYCODE_2 = 0x131; // 305
    private static final int REQ_OCR_CAMERA = 9001;
    private static final int REQ_PICK_BACKUP_DIR = 9101;
    private static final int REQ_TRACKING_DETAIL = 9002;
    private static final int REQ_OCR_GALLERY = 9003;

    // タブ定数
    private static final int TAB_ALL         = 0;
    private static final int TAB_IN_TRANSIT  = 1;
    private static final int TAB_DELIVERED   = 2;

    // タグタブ（個人用 / 顧客用）
    private static final int TAG_ALL       = 0;
    private static final int TAG_PERSONAL  = 1;
    private static final int TAG_CUSTOMER  = 2;

    private int currentTab = TAB_ALL;
    private int currentTagTab = TAG_ALL;

    private ToughpadScannerHelper scanner;
    private TextView tvStatus;
    private TextView tvResult;
    private Button btnScan;
    private ProgressBar progressBar;
    private ListView lvHistory;
    private TextView tvHistoryEmpty;
    private ScanHistoryManager historyManager;
    private EditText etManualInput;
    private Button btnManualSearch;
    private Button btnManualClear;
    private Button tabAll;
    private Button tabInTransit;
    private Button tabDelivered;
    private Button tabTagAll;
    private Button tabPersonal;
    private Button tabCustomer;

    private Button btnRefreshStatus;
    private Button btnOcrScan;
    private android.net.Uri ocrImageUri;
    private HistoryAdapter historyAdapter;

    private boolean isScanning = false;
    private BillingManager billingManager;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    // ========================================================================
    // ライフサイクル
    // ========================================================================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvStatus        = findViewById(R.id.tvStatus);
        tvResult        = findViewById(R.id.tvResult);
        btnScan         = findViewById(R.id.btnScan);
        progressBar     = findViewById(R.id.progressBar);
        lvHistory       = findViewById(R.id.lvHistory);
        tvHistoryEmpty  = findViewById(R.id.tvHistoryEmpty);
        etManualInput   = findViewById(R.id.etManualInput);
        btnManualSearch = findViewById(R.id.btnManualSearch);
        btnManualClear  = findViewById(R.id.btnManualClear);
        tabAll          = findViewById(R.id.tabAll);
        tabInTransit    = findViewById(R.id.tabInTransit);
        tabDelivered    = findViewById(R.id.tabDelivered);
        tabTagAll       = findViewById(R.id.tabTagAll);
        tabPersonal     = findViewById(R.id.tabPersonal);
        tabCustomer     = findViewById(R.id.tabCustomer);
        btnRefreshStatus = findViewById(R.id.btnRefreshStatus);
        btnOcrScan       = findViewById(R.id.btnOcrScan);

        setupManualInput();
        setupOcrScan();
        setupTabs();
        setupRefreshButton();

        // 履歴マネージャー初期化
        historyManager = new ScanHistoryManager(this);
        historyAdapter = new HistoryAdapter();
        lvHistory.setAdapter(historyAdapter);

        // 履歴タップ → 追跡URLを開く
        // タップ・長押しはアダプターのgetView内で各View個別に処理
        // （tvItemTimeタップ→スワイプ開閉、tvItemNumber長押し→メニュー、foregroundタップ→詳細）

        // 左スワイプ → 1件削除
        setupSwipeToDelete();

        // トライアル通知チェック
        showTrialReminderIfNeeded();

        // バックアップ
        findViewById(R.id.btnBackup).setOnClickListener(v -> showBackupDialog());
        BackupHelper.schedule(this);

        // 履歴クリア
        Button btnClear = findViewById(R.id.btnClearHistory);
        btnClear.setOnClickListener(v -> {
            new AlertDialog.Builder(this)
                    .setTitle("履歴を削除")
                    .setMessage("スキャン履歴をすべて削除しますか？")
                    .setPositiveButton("削除", (d, w) -> {
                        historyManager.clear();
                        refreshHistory();
                    })
                    .setNegativeButton("キャンセル", null)
                    .show();
        });

        refreshHistory();

        // ── Google Play Billing 初期化 ──────────────────────────────────
        billingManager = new BillingManager(this);
        billingManager.startConnection();

        // ── バックグラウンド自動更新（1時間ごと）— Premium限定 ────────────
        UpdateScheduler.ensureChannel(this);
        if (BillingManager.isPremium(this)) {
            UpdateScheduler.schedule(this);
        }
        requestNotificationPermissionIfNeeded();

        // ── スキャナ コールバック ─────────────────────────────────────────
        scanner = new ToughpadScannerHelper(this, new ToughpadScannerHelper.ScanCallback() {
            @Override
            public void onScanned(String rawText, String symbology) {
                Log.d(TAG, "Scanned: [" + symbology + "] " + rawText);
                resetScanButton();
                handleScanResult(rawText, symbology);
            }

            @Override
            public void onError(String message) {
                Log.w(TAG, "Scanner message: " + message);
                resetScanButton();
                if (scanner.isToughpadMode()) {
                    tvStatus.setText("⚠️ スキャナーエラー（もう一度押してください）\n" + message);
                } else {
                    tvStatus.setText("📷 カメラスキャンモード\n"
                            + message + "\n[スキャン]ボタンを押してください");
                }
            }

            @Override
            public void onReady() {
                Log.d(TAG, "Scanner ready: toughpadMode=" + scanner.isToughpadMode());
                tvStatus.setText("✅ ToughpadSDK スキャナ準備完了\n"
                        + "スキャンキーまたは[🔍 スキャン]ボタンを押してください");
            }
        });

        // ── ソフトウェアスキャンボタン ──────────────────────────────────
        btnScan.setOnClickListener(v -> {
            if (scanner.isToughpadMode()) {
                if (!isScanning) {
                    isScanning = true;
                    btnScan.setText("⏹ 停止");
                    tvStatus.setText("🔦 スキャン中... バーコードに向けてください");
                    scanner.triggerScan();
                } else {
                    scanner.stopScan();
                    resetScanButton();
                    tvStatus.setText("⏹ スキャン停止\n[スキャン]を押して再開");
                }
            } else {
                launchZxing();
            }
        });

        tvStatus.setText("🔄 スキャナ初期化中...");
    }

    @Override
    protected void onResume() {
        super.onResume();
        scanner.open();
        if (!scanner.isToughpadMode()) {
            tvStatus.setText("🔄 スキャナ初期化中...\n（📷 カメラモード待機中）");
        }
        registerSunmiScanner();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (isScanning) {
            scanner.stopScan();
            resetScanButton();
        }
        scanner.close();
        unregisterSunmiScanner();
        // 前回から24時間以上経っていれば自動バックアップ（保険）
        new Thread(() -> BackupHelper.backupIfDue(getApplicationContext())).start();
    }

    // ── バックアップ（SDカード） ──

    private void showBackupDialog() {
        boolean set = BackupHelper.getTreeUri(this) != null;
        long last = BackupHelper.getLastBackup(this);
        String lastStr = last == 0 ? "まだありません"
                : new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.JAPAN)
                        .format(new java.util.Date(last));
        boolean auto = BackupHelper.isAutoEnabled(this);
        String[] items = {
                "📁 保存先を選ぶ（SDカードのフォルダ）",
                "💾 今すぐバックアップ",
                "♻️ バックアップから復元",
                auto ? "⏰ 自動バックアップ: ON（タップでOFF）" : "⏰ 自動バックアップ: OFF（タップでON）"
        };
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(48, 24, 48, 0);

        TextView info = new TextView(this);
        info.setText("保存先: " + BackupHelper.getFolderLabel(this)
                + "\n前回: " + lastStr
                + "\n毎日1回自動保存・最新" + BackupHelper.KEEP_COUNT + "世代を保持"
                + "\n（スキャン履歴・タグ・ピン留めが対象。課金情報は含まれません）");
        info.setPadding(0, 0, 0, 16);
        box.addView(info);

        final AlertDialog[] dlgRef = new AlertDialog[1];
        for (int i = 0; i < items.length; i++) {
            final int which = i;
            Button btn = new Button(this);
            btn.setText(items[i]);
            btn.setAllCaps(false);
            btn.setOnClickListener(v -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                if (which == 0) {
                    Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    startActivityForResult(it, REQ_PICK_BACKUP_DIR);
                } else if (which == 1) {
                    if (!set) {
                        Toast.makeText(this, "先に保存先を選んでください", Toast.LENGTH_SHORT).show();
                    } else {
                        runBackupNow();
                    }
                } else if (which == 2) {
                    showRestoreDialog();
                } else {
                    BackupHelper.setAutoEnabled(this, !auto);
                    Toast.makeText(this, "自動バックアップ: " + (!auto ? "ON" : "OFF"),
                            Toast.LENGTH_SHORT).show();
                }
            });
            box.addView(btn);
        }
        dlgRef[0] = new AlertDialog.Builder(this)
                .setTitle("💾 バックアップ")
                .setView(box)
                .setNegativeButton("閉じる", null)
                .create();
        dlgRef[0].show();
    }

    private void runBackupNow() {
        Toast.makeText(this, "バックアップ中…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                String name = BackupHelper.backupNow(getApplicationContext());
                runOnUiThread(() -> Toast.makeText(this, "✅ 保存しました: " + name,
                        Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setTitle("バックアップ失敗")
                        .setMessage(String.valueOf(e.getMessage()))
                        .setPositiveButton("OK", null).show());
            }
        }).start();
    }

    private void showRestoreDialog() {
        final java.util.List<androidx.documentfile.provider.DocumentFile> list =
                BackupHelper.listBackups(this);
        if (list.isEmpty()) {
            Toast.makeText(this, "バックアップが見つかりません", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[list.size()];
        for (int i = 0; i < names.length; i++) names[i] = list.get(i).getName();
        new AlertDialog.Builder(this)
                .setTitle("復元するバックアップを選択")
                .setItems(names, (d, which) -> new AlertDialog.Builder(this)
                        .setTitle("復元しますか？")
                        .setMessage(names[which] + "\n\n現在のスキャン履歴はこのバックアップの内容に置き換わります。")
                        .setPositiveButton("復元する", (d2, w2) -> {
                            try {
                                BackupHelper.restore(this, list.get(which));
                                refreshHistory();
                                Toast.makeText(this, "✅ 復元しました", Toast.LENGTH_LONG).show();
                            } catch (Exception e) {
                                new AlertDialog.Builder(this)
                                        .setTitle("復元失敗")
                                        .setMessage(String.valueOf(e.getMessage()))
                                        .setPositiveButton("OK", null).show();
                            }
                        })
                        .setNegativeButton("キャンセル", null)
                        .show())
                .setNegativeButton("閉じる", null)
                .show();
    }

    // ── SUNMI 内蔵スキャナ（SDK不要・ブロードキャスト方式）────────────────────
    // ハードスキャンキー押下で com.sunmi.scanner が ACTION_DATA_CODE_RECEIVED を送出。
    // 端末の「設定 > スキャン設定」で出力モードを Broadcast（キーボード出力はオフ推奨）に。
    private android.content.BroadcastReceiver sunmiScanReceiver;

    private void registerSunmiScanner() {
        if (sunmiScanReceiver != null) return;
        sunmiScanReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context ctx, Intent intent) {
                if (intent == null) return;
                String code = intent.getStringExtra("data");
                if ((code == null || code.isEmpty())) {
                    byte[] raw = intent.getByteArrayExtra("source_byte");
                    if (raw != null && raw.length > 0) {
                        code = new String(raw).trim();
                    }
                }
                if (code != null && !code.trim().isEmpty()) {
                    handleScanResult(code.trim(), "SUNMI");
                }
            }
        };
        android.content.IntentFilter f =
                new android.content.IntentFilter("com.sunmi.scanner.ACTION_DATA_CODE_RECEIVED");
        registerReceiver(sunmiScanReceiver, f);
    }

    private void unregisterSunmiScanner() {
        if (sunmiScanReceiver != null) {
            try { unregisterReceiver(sunmiScanReceiver); } catch (Throwable ignored) {}
            sunmiScanReceiver = null;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
        if (billingManager != null) billingManager.destroy();
    }

    // ========================================================================
    // キーイベント
    // ========================================================================

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            Log.i(TAG, "KEY_DEBUG: code=0x" + Integer.toHexString(event.getKeyCode())
                    + " (" + event.getKeyCode() + ")"
                    + " name=" + KeyEvent.keyCodeToString(event.getKeyCode())
                    + " toughpadMode=" + (scanner != null && scanner.isToughpadMode()));
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (event.getRepeatCount() > 0) return super.onKeyDown(keyCode, event);
        boolean isScanKey = (keyCode == SCAN_KEYCODE_1 || keyCode == SCAN_KEYCODE_2);
        if (isScanKey) {
            if (scanner.isToughpadMode()) {
                if (!isScanning) {
                    isScanning = true;
                    btnScan.setText("⏹ 停止");
                    tvStatus.setText("🔦 スキャン中... バーコードに向けてください");
                    scanner.triggerScan();
                }
            } else {
                launchZxing();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        boolean isScanKey = (keyCode == SCAN_KEYCODE_1 || keyCode == SCAN_KEYCODE_2);
        if (isScanKey) {
            if (scanner.isToughpadMode() && isScanning) {
                scanner.stopScan();
                resetScanButton();
            }
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    // ========================================================================
    // 左スワイプで🗑/📌ボタンを表示
    // ========================================================================

    private View currentOpenSwipeView = null; // 現在開いているスワイプアイテム

    private void closeOpenSwipe() {
        if (currentOpenSwipeView != null) {
            currentOpenSwipeView.animate().translationX(0).setDuration(150).start();
            currentOpenSwipeView = null;
        }
    }

    private void setupSwipeToDelete() {
        // スワイプ処理はアダプターのgetView内でtvItemTimeタップとして実装
        // ListViewのonTouchListenerは不要
    }

    // ========================================================================
    // タブ
    // ========================================================================

    private void setupTabs() {
        tabAll.setOnClickListener(v -> selectTab(TAB_ALL));
        tabInTransit.setOnClickListener(v -> selectTab(TAB_IN_TRANSIT));
        tabDelivered.setOnClickListener(v -> selectTab(TAB_DELIVERED));

        tabTagAll.setOnClickListener(v -> selectTagTab(TAG_ALL));
        tabPersonal.setOnClickListener(v -> selectTagTab(TAG_PERSONAL));
        tabCustomer.setOnClickListener(v -> selectTagTab(TAG_CUSTOMER));
        updateTabAppearance();
    }

    private void selectTab(int tab) {
        currentTab = tab;
        updateTabAppearance();
        refreshHistory();
    }

    private void selectTagTab(int tagTab) {
        currentTagTab = tagTab;
        updateTabAppearance();
        refreshHistory();
    }

    private void updateTabAppearance() {
        // ステータスタブ: アクティブ青 / 非アクティブ暗いグレー
        int activeColor   = 0xFF4C7DF0;
        int inactiveColor = 0xFF232A38;
        int activeText    = 0xFFFFFFFF;
        int inactiveText  = 0xFF9AA4B5;

        tabAll.setBackgroundTintList(
                android.content.res.ColorStateList.valueOf(currentTab == TAB_ALL ? activeColor : inactiveColor));
        tabAll.setTextColor(currentTab == TAB_ALL ? activeText : inactiveText);

        tabInTransit.setBackgroundTintList(
                android.content.res.ColorStateList.valueOf(currentTab == TAB_IN_TRANSIT ? activeColor : inactiveColor));
        tabInTransit.setTextColor(currentTab == TAB_IN_TRANSIT ? activeText : inactiveText);

        tabDelivered.setBackgroundTintList(
                android.content.res.ColorStateList.valueOf(currentTab == TAB_DELIVERED ? activeColor : inactiveColor));
        tabDelivered.setTextColor(currentTab == TAB_DELIVERED ? activeText : inactiveText);

        // タグタブ: アクティブティール / 非アクティブ暗いグレー
        int tagActive   = 0xFF2C3444;
        int tagInactive = 0xFF232A38;

        tabTagAll.setBackgroundTintList(
                android.content.res.ColorStateList.valueOf(currentTagTab == TAG_ALL ? tagActive : tagInactive));
        tabTagAll.setTextColor(currentTagTab == TAG_ALL ? activeText : inactiveText);

        tabPersonal.setBackgroundTintList(
                android.content.res.ColorStateList.valueOf(currentTagTab == TAG_PERSONAL ? tagActive : tagInactive));
        tabPersonal.setTextColor(currentTagTab == TAG_PERSONAL ? activeText : inactiveText);

        tabCustomer.setBackgroundTintList(
                android.content.res.ColorStateList.valueOf(currentTagTab == TAG_CUSTOMER ? tagActive : tagInactive));
        tabCustomer.setTextColor(currentTagTab == TAG_CUSTOMER ? activeText : inactiveText);
    }

    // ========================================================================
    // ステータス更新ボタン（スクレイパー直叩き・API不要）
    // ========================================================================

    private void setupRefreshButton() {
        btnRefreshStatus.setOnClickListener(v -> refreshAllStatuses());
        // 長押し＝バックグラウンド更新を今すぐ実行＋必ず通知（自動更新/通知の動作確認用）
        btnRefreshStatus.setOnLongClickListener(v -> {
            Toast.makeText(this, "🔔 自動更新を今すぐテスト中…", Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                try {
                    int n = UpdateReceiver.runOnce(getApplicationContext(), true);
                    runOnUiThread(() -> {
                        refreshHistory();
                        Toast.makeText(this, "通知を送信しました（変化 " + n + " 件）", Toast.LENGTH_LONG).show();
                    });
                } catch (Throwable t) {
                    runOnUiThread(() -> Toast.makeText(this,
                            "テスト失敗: " + t.getMessage(), Toast.LENGTH_LONG).show());
                }
            }, "jptracker-test-update").start();
            return true;
        });
    }

    /** 起動時に必要な実行時権限（カメラ／通知）をまとめて要求する。
     *  targetSdk<23 ではインストール時付与済みなので checkSelfPermission が GRANTED を返し、何も起きない。 */
    private void requestNotificationPermissionIfNeeded() {
        java.util.List<String> need = new java.util.ArrayList<>();
        if (checkSelfPermission(android.Manifest.permission.CAMERA)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.CAMERA);
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            need.add(android.Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), 9901);
        }
    }

    /** 全履歴のステータスをスクレイパーで一括更新（DELIVERED以外が対象） */
    private void refreshAllStatuses() {
        List<ScanHistoryManager.ScanRecord> all = historyManager.loadAll();
        List<ScanHistoryManager.ScanRecord> targets = new ArrayList<>();
        for (ScanHistoryManager.ScanRecord r : all) {
            if (r.deliveryStatus != ScanHistoryManager.DeliveryStatus.DELIVERED) {
                targets.add(r);
            }
        }

        if (targets.isEmpty()) {
            Toast.makeText(this, "更新対象なし（全件配達済み）", Toast.LENGTH_SHORT).show();
            return;
        }

        btnRefreshStatus.setEnabled(false);
        tvStatus.setText("🔄 ステータス更新中 (0/" + targets.size() + ")...");

        executor.execute(() -> {
            int updated = 0;
            StringBuilder debugErrors = new StringBuilder();
            for (int i = 0; i < targets.size(); i++) {
                ScanHistoryManager.ScanRecord rec = targets.get(i);
                if (rec.trackingNumber == null || rec.trackingNumber.isEmpty()) continue;

                final int idx = i + 1;
                mainHandler.post(() ->
                        tvStatus.setText("🔄 更新中 (" + idx + "/" + targets.size() + ") "
                                + rec.trackingNumber));

                JapanPostScraper.TrackResult result = scrapeStatus(rec);
                if (result != null && !"NotFound".equals(result.status)) {
                    ScanHistoryManager.DeliveryStatus ds = Track17Client.mapStatus(result.status);
                    String event = result.events != null && !result.events.isEmpty()
                            ? result.events.get(result.events.size() - 1).description : "";
                    historyManager.updateStatus(rec.trackingNumber, ds, result.statusLabel, event);
                    updated++;
                } else {
                    // デバッグ: 失敗理由を収集
                    String reason = result == null ? "null(例外)" :
                            (result.error != null ? result.error : "status=" + result.status);
                    debugErrors.append(rec.trackingNumber).append(": ").append(reason).append("\n");
                }
            }

            final int finalUpdated = updated;
            final String errors = debugErrors.toString();
            mainHandler.post(() -> {
                btnRefreshStatus.setEnabled(true);
                tvStatus.setText("✅ " + finalUpdated + "/" + targets.size() + "件更新しました");
                refreshHistory();
                // 全件失敗時はデバッグダイアログ表示
                if (finalUpdated == 0 && !errors.isEmpty()) {
                    new android.app.AlertDialog.Builder(MainActivity.this)
                        .setTitle("デバッグ: 取得失敗詳細")
                        .setMessage(errors)
                        .setPositiveButton("コピー", (d, w) -> {
                            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                getSystemService(CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("debug", errors));
                            Toast.makeText(MainActivity.this, "コピーしました", Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton("閉じる", null)
                        .show();
                }
            });
        });
    }

    /** 単体ステータス更新（長押しメニューから） */
    private void refreshSingleStatus(String trackingNumber) {
        // 履歴からレコードを探す
        ScanHistoryManager.ScanRecord target = null;
        for (ScanHistoryManager.ScanRecord r : historyManager.loadAll()) {
            if (trackingNumber.equals(r.trackingNumber)) { target = r; break; }
        }
        if (target == null) return;

        final ScanHistoryManager.ScanRecord rec = target;
        tvStatus.setText("🔄 " + trackingNumber + " 更新中...");
        executor.execute(() -> {
            JapanPostScraper.TrackResult result = scrapeStatus(rec);
            mainHandler.post(() -> {
                if (result != null && !"NotFound".equals(result.status)) {
                    ScanHistoryManager.DeliveryStatus ds = Track17Client.mapStatus(result.status);
                    String event = result.events != null && !result.events.isEmpty()
                            ? result.events.get(result.events.size() - 1).description : "";
                    historyManager.updateStatus(trackingNumber, ds, result.statusLabel, event);
                    tvStatus.setText("✅ " + trackingNumber + " → " + result.statusLabel);
                } else {
                    tvStatus.setText("⚠️ ステータス取得失敗: " + trackingNumber);
                }
                refreshHistory();
            });
        });
    }

    /**
     * キャリアに応じたスクレイパーを呼び出してTrackResultを返す。
     * carrierName が不明な場合は CarrierDetector で再判定。
     */
    private JapanPostScraper.TrackResult scrapeStatus(ScanHistoryManager.ScanRecord rec) {
        String num  = rec.trackingNumber;
        String name = rec.carrierName != null ? rec.carrierName : "";
        try {
            if (name.contains("ヤマト") || name.contains("yamato")) {
                return YamatoScraper.fetch(num);
            } else if (name.contains("佐川") || name.contains("sagawa")) {
                return scrapeSagawa(num);
            } else if (name.contains("日本郵便") || name.contains("japanpost")) {
                return JapanPostScraper.fetch(num);
            } else if (name.contains("日本通運") || name.contains("NX") || name.contains("nipponexpress")) {
                return scrapeNipponExpress(num);
            } else {
                // carrierName が不明 → 追跡番号から再判定
                CarrierDetector.DetectionResult det = CarrierDetector.detect(num);
                switch (det.carrier) {
                    case YAMATO:         return YamatoScraper.fetch(det.trackingNumber);
                    case SAGAWA:         return scrapeSagawa(det.trackingNumber);
                    case JAPAN_POST:     return JapanPostScraper.fetch(det.trackingNumber);
                    case NIPPON_EXPRESS: return scrapeNipponExpress(det.trackingNumber);
                    default:             return null;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "scrapeStatus failed: " + num + " / " + e.getMessage());
            return null;
        }
    }

    /**
     * NX日本通運の追跡照会。
     * 国内小口 → lp-trace.nittsu.co.jp
     * 航空便   → tracking.nittsu.co.jp (A数字A バーコード)
     */
    private JapanPostScraper.TrackResult scrapeNipponExpress(String num) {
        // 航空便バーコード: 先頭/末尾のAを除いた数字部分
        String clean = num.replaceAll("[^0-9]", "");
        // まず国内小口で試す
        JapanPostScraper.TrackResult result = NipponExpressScraper.fetch(clean);
        if (result != null && !"NotFound".equals(result.status)
                && result.events != null && !result.events.isEmpty()) {
            return result;
        }
        // フォールバック: 航空便URL
        Log.d(TAG, "NX domestic failed → trying air URL");
        return NipponExpressScraper.fetchAir(clean);
    }

    /**
     * 佐川急便の追跡照会。
     * jsoupで取得し、JSレンダリングが必要な場合はWebViewにフォールバック。
     */
    private JapanPostScraper.TrackResult scrapeSagawa(String num) {
        JapanPostScraper.TrackResult result = SagawaScraper.fetch(num);
        // jsoupで追跡データが取れた場合はそのまま返す
        if (result != null && !"NotFound".equals(result.status)
                && result.events != null && !result.events.isEmpty()) {
            return result;
        }
        // JS必須ページのためWebViewで再試行
        Log.d(TAG, "Sagawa jsoup empty → WebView fallback: " + num);
        return scrapeWithWebView(num);
    }

    // ===== WebView で佐川追跡ページを取得 (JS実行が必要なSPA対策) =====

    /**
     * JS注入スクリプト。
     * evaluateJavascript のコールバックに JSON 文字列を直接 return する
     * → addJavascriptInterface 不要、コールバックの value が JSON になる。
     */
    private static final String SAGAWA_EXTRACT_JS =
        "(function() {" +
        "  try {" +
        "    var rows = [];" +
        "    var statusText = '';" +
        "    var tables = document.querySelectorAll('table');" +
        "    var maxRows = 0, bestTable = null;" +
        "    tables.forEach(function(t) {" +
        "      var r = t.querySelectorAll('tr').length;" +
        "      if (r > maxRows) { maxRows = r; bestTable = t; }" +
        "    });" +
        "    if (bestTable) {" +
        "      bestTable.querySelectorAll('tr').forEach(function(row) {" +
        "        var cells = row.querySelectorAll('td');" +
        "        if (cells.length >= 2) {" +
        "          rows.push(Array.from(cells).map(function(c) { return c.innerText.trim(); }));" +
        "        }" +
        "      });" +
        "    }" +
        "    var stEl = document.querySelector('.status,.delivery-status,.statusName,h2,h3');" +
        "    if (stEl) statusText = stEl.innerText.trim();" +
        "    var bodyText = document.body ? document.body.innerText.substring(0,1000) : '';" +
        "    return JSON.stringify({rows:rows, status:statusText, body:bodyText});" +
        "  } catch(e) {" +
        "    return JSON.stringify({error: e.message});" +
        "  }" +
        "})()";      // ← セミコロンなし: evaluateJavascript は式として評価する

    /** WebViewを使って佐川追跡データを取得 (バックグラウンドスレッドから呼ぶ) */
    @SuppressLint("SetJavaScriptEnabled")
    private JapanPostScraper.TrackResult scrapeWithWebView(String trackingNumber) {
        CountDownLatch latch = new CountDownLatch(1);
        // volatile 配列でスレッド間共有
        final JapanPostScraper.TrackResult[] resultHolder = {null};
        String url = String.format(SagawaScraper.PUBLIC_URL, trackingNumber);

        mainHandler.post(() -> {
            // ★ Window に追加しないと onPageFinished が発火しない
            android.view.ViewGroup rootView =
                (android.view.ViewGroup) getWindow().getDecorView();

            WebView wv = new WebView(MainActivity.this);
            wv.setVisibility(android.view.View.INVISIBLE);

            WebSettings ws = wv.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setDomStorageEnabled(true);
            ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
            ws.setUserAgentString(
                "Mozilla/5.0 (Linux; Android 9; FZ-N1) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36");

            wv.setWebViewClient(new WebViewClient() {
                private boolean injected = false;

                @Override
                public void onPageFinished(WebView view, String loadedUrl) {
                    Log.d(TAG, "WebView onPageFinished: " + loadedUrl);
                    if (injected) return;
                    injected = true;
                    // SPA が XHR でデータ取得する時間を 5秒待ってから抽出
                    view.postDelayed(() -> {
                        Log.d(TAG, "WebView injecting JS");
                        // ★ コールバックの value に JSON が直接返る
                        view.evaluateJavascript(SAGAWA_EXTRACT_JS, value -> {
                            Log.d(TAG, "WebView JS result: " +
                                (value != null ? value.substring(0, Math.min(200, value.length())) : "null"));
                            try {
                                if (value != null && !value.equals("null")) {
                                    // Android は JS 文字列を Java String にするとき
                                    // 両端に " が付く場合があるのでアンクォート
                                    String json = value;
                                    if (json.startsWith("\"") && json.endsWith("\"")) {
                                        json = json.substring(1, json.length() - 1)
                                                   .replace("\\\"", "\"")
                                                   .replace("\\\\", "\\");
                                    }
                                    resultHolder[0] = parseSagawaJson(json);
                                }
                            } catch (Exception e) {
                                Log.w(TAG, "WebView result parse failed: " + e.getMessage());
                            } finally {
                                latch.countDown();
                            }
                        });
                    }, 5000);
                }

                @Override
                public void onReceivedError(WebView view, int errorCode,
                        String description, String failingUrl) {
                    Log.w(TAG, "WebView error " + errorCode + ": " + description);
                    latch.countDown();
                }
            });

            android.view.ViewGroup.LayoutParams lp =
                new android.view.ViewGroup.LayoutParams(1, 1);
            rootView.addView(wv, lp);
            Log.d(TAG, "WebView added to window, loading: " + url);
            wv.loadUrl(url);

            mainHandler.postDelayed(() -> {
                rootView.removeView(wv);
                wv.destroy();
                Log.d(TAG, "WebView destroyed");
            }, 35_000);
        });

        try {
            boolean done = latch.await(30, TimeUnit.SECONDS);
            if (!done) Log.w(TAG, "WebView timeout for Sagawa: " + trackingNumber);
            return resultHolder[0];
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** WebViewから返ってきたJSONを TrackResult に変換 */
    private JapanPostScraper.TrackResult parseSagawaJson(String json) {
        try {
            String url = String.format(SagawaScraper.PUBLIC_URL, "");
            JSONObject obj = new JSONObject(json);

            if (obj.has("error")) {
                Log.w(TAG, "WebView JS error: " + obj.getString("error"));
                return null;
            }

            String bodyText = obj.optString("body", "");
            Log.d(TAG, "WebView body snippet: " + bodyText.substring(0, Math.min(200, bodyText.length())));

            // ページがnoscriptのまま (JSが動いていない)
            if (bodyText.contains("JavaScriptを使用") || bodyText.contains("JavaScript対応")) {
                Log.w(TAG, "WebView still got noscript page");
                return null;
            }

            JSONArray rows = obj.optJSONArray("rows");

            // rows が空でも body テキストからステータスを抽出できる場合がある
            if (rows == null || rows.length() == 0) {
                return parseSagawaFromBody(bodyText, url);
            }

            List<JapanPostScraper.TrackEvent> events = new ArrayList<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONArray row = rows.getJSONArray(i);
                String col0 = row.optString(0, "");
                String col1 = row.length() > 1 ? row.optString(1, "") : "";
                String col2 = row.length() > 2 ? row.optString(2, "") : "";
                if (!col0.isEmpty()) {
                    events.add(new JapanPostScraper.TrackEvent(col0, col1, col2));
                }
            }

            if (events.isEmpty()) return parseSagawaFromBody(bodyText, url);

            // 末尾が最新
            JapanPostScraper.TrackEvent latest = events.get(events.size() - 1);
            String[] mapped = SagawaScraper.mapStatusPublic(latest.description);
            return new JapanPostScraper.TrackResult(mapped[0], mapped[1], events, url, null);

        } catch (Exception e) {
            Log.w(TAG, "parseSagawaJson failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * body テキストから佐川ステータス＋日時を抽出 (rows が空の場合のフォールバック)
     * body には「配達完了」「配送中」等のキーワードと日時が含まれる
     */
    private JapanPostScraper.TrackResult parseSagawaFromBody(String body, String url) {
        if (body == null || body.isEmpty()) return null;
        Log.d(TAG, "parseSagawaFromBody: " + body.substring(0, Math.min(300, body.length())));

        // 日時を抽出 (例: "10月06日 11時04分" / "10月06日　11時04分")
        String dateTime = "";
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("(\\d{1,2}月\\d{1,2}日[\\s　]+\\d{1,2}時\\d{2}分)")
            .matcher(body);
        if (m.find()) {
            dateTime = m.group(1).trim();
            Log.d(TAG, "parseSagawaFromBody dateTime: " + dateTime);
        }

        // SagawaScraper の STATUS_MAP キーワードで照合
        String[] mapped = SagawaScraper.mapStatusPublic(body);
        // description = "ステータスラベル 日時" (日時があれば付加)
        String desc = mapped[1] + (dateTime.isEmpty() ? "" : " " + dateTime);
        JapanPostScraper.TrackEvent ev = new JapanPostScraper.TrackEvent(desc, "", dateTime);
        List<JapanPostScraper.TrackEvent> events = java.util.Collections.singletonList(ev);
        Log.d(TAG, "parseSagawaFromBody → status=" + mapped[0] + " label=" + desc);
        return new JapanPostScraper.TrackResult(mapped[0], mapped[1], events, url, null);
    }

    /** スキャン後に自動でスクレイパーを呼んでステータス取得・保存 */
    private void autoRegisterWith17Track(String trackingNumber) {
        // 履歴に追加されたばかりのレコードを取得
        ScanHistoryManager.ScanRecord target = null;
        for (ScanHistoryManager.ScanRecord r : historyManager.loadAll()) {
            if (trackingNumber.equals(r.trackingNumber)) { target = r; break; }
        }
        if (target == null) return;

        final ScanHistoryManager.ScanRecord rec = target;
        executor.execute(() -> {
            JapanPostScraper.TrackResult result = scrapeStatus(rec);
            if (result != null && !"NotFound".equals(result.status)) {
                ScanHistoryManager.DeliveryStatus ds = Track17Client.mapStatus(result.status);
                String event = result.events != null && !result.events.isEmpty()
                        ? result.events.get(result.events.size() - 1).description : "";
                historyManager.updateStatus(trackingNumber, ds, result.statusLabel, event);
                mainHandler.post(() -> {
                    tvStatus.setText("✅ " + trackingNumber + " → " + result.statusLabel);
                    refreshHistory();
                });
            }
        });
    }

    // ========================================================================
    // 内部ヘルパー
    // ========================================================================

    private void resetScanButton() {
        isScanning = false;
        runOnUiThread(() -> btnScan.setText("🔍 スキャン"));
    }

    private void launchZxing() {
        IntentIntegrator integrator = new IntentIntegrator(this);
        integrator.setDesiredBarcodeFormats(IntentIntegrator.ALL_CODE_TYPES);
        integrator.setPrompt("バーコードをスキャン");
        integrator.setBeepEnabled(true);
        integrator.setBarcodeImageEnabled(false);
        integrator.setOrientationLocked(true);
        integrator.initiateScan();
    }

    // ========================================================================
    // 手打ち入力
    // ========================================================================

    private void setupManualInput() {
        etManualInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {
                btnManualClear.setVisibility(s.length() > 0 ? View.VISIBLE : View.GONE);
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });

        btnManualClear.setOnClickListener(v -> {
            etManualInput.setText("");
            etManualInput.requestFocus();
        });

        View.OnClickListener search = v -> {
            String input = etManualInput.getText().toString().trim();
            if (input.isEmpty()) return;
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                    getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(etManualInput.getWindowToken(), 0);
            handleScanResult(input, "MANUAL");
            etManualInput.setText("");
        };
        btnManualSearch.setOnClickListener(search);
        etManualInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                search.onClick(v);
                return true;
            }
            return false;
        });
    }

    // ========================================================================
    // OCR スキャン
    // ========================================================================

    private void setupOcrScan() {
        btnOcrScan.setOnClickListener(v -> {
            if (!BillingManager.isPremium(this)) {
                showPremiumDialog("📷 OCRスキャンはプレミアム機能です");
                return;
            }
            // 撮影 or スクショ選択
            new AlertDialog.Builder(this)
                    .setTitle("📷 OCR追跡番号読み取り")
                    .setItems(new String[]{"📸 カメラで撮影", "🖼 スクショから読み取り"}, (d, w) -> {
                        if (w == 0) startOcrCapture();
                        else startOcrGallery();
                    })
                    .setNegativeButton("キャンセル", null)
                    .show();
        });
    }

    private void startOcrGallery() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("image/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(Intent.createChooser(intent, "スクショを選択"), REQ_OCR_GALLERY);
    }

    private void startOcrCapture() {
        // FileProvider経由でカメラに撮影先を渡す (WRITE_EXTERNAL_STORAGE不要)
        try {
            java.io.File ocrDir = new java.io.File(getCacheDir(), "ocr");
            if (!ocrDir.exists()) ocrDir.mkdirs();
            java.io.File imgFile = new java.io.File(ocrDir, "ocr_" + System.currentTimeMillis() + ".jpg");
            ocrImageUri = androidx.core.content.FileProvider.getUriForFile(
                    this, getPackageName() + ".fileprovider", imgFile);
        } catch (Exception e) {
            Log.w(TAG, "OCR FileProvider error: " + e.getMessage());
            Toast.makeText(this, "カメラ起動失敗: " + e.getMessage(), Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(android.provider.MediaStore.EXTRA_OUTPUT, ocrImageUri);
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        startActivityForResult(intent, REQ_OCR_CAMERA);
    }

    private void processOcrImage(android.net.Uri uri) {
        tvStatus.setText("🔍 OCR解析中...");
        executor.execute(() -> {
            try {
                InputImage image = InputImage.fromFilePath(this, uri);
                TextRecognizer recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
                recognizer.process(image)
                    .addOnSuccessListener(visionText -> {
                        // 撮影後の一時ファイルを削除
                        try {
                            new java.io.File(new java.io.File(getCacheDir(), "ocr"),
                                uri.getLastPathSegment()).delete();
                        } catch (Exception ignore) {}

                        String fullText = visionText.getText();
                        Log.d(TAG, "OCR result: " + fullText);

                        List<String> candidates = extractTrackingCandidates(fullText);

                        mainHandler.post(() -> {
                            tvStatus.setText("");
                            if (candidates.isEmpty()) {
                                Toast.makeText(this, "追跡番号が見つかりませんでした", Toast.LENGTH_LONG).show();
                                return;
                            }
                            if (candidates.size() == 1) {
                                handleScanResult(candidates.get(0), "OCR");
                                return;
                            }
                            // 複数候補 → キャリア情報付き選択ダイアログ
                            String[] items = new String[candidates.size()];
                            for (int i = 0; i < candidates.size(); i++) {
                                String c = candidates.get(i);
                                CarrierDetector.DetectionResult det = CarrierDetector.detect(c);
                                if (det != null && det.carrier != CarrierDetector.Carrier.UNKNOWN) {
                                    items[i] = det.carrier.emoji + " " + c + " (" + det.carrier.displayName + ")";
                                } else {
                                    items[i] = "❓ " + c;
                                }
                            }
                            new AlertDialog.Builder(this)
                                .setTitle("📷 追跡番号を選択 (" + candidates.size() + "件)")
                                .setItems(items, (d, which) ->
                                    handleScanResult(candidates.get(which), "OCR"))
                                .setNegativeButton("キャンセル", null)
                                .show();
                        });
                    })
                    .addOnFailureListener(e -> {
                        try {
                            new java.io.File(new java.io.File(getCacheDir(), "ocr"),
                                uri.getLastPathSegment()).delete();
                        } catch (Exception ignore) {}
                        mainHandler.post(() -> {
                            tvStatus.setText("⚠️ OCR失敗: " + e.getMessage());
                            Log.w(TAG, "OCR failed", e);
                        });
                    });
            } catch (java.io.IOException e) {
                mainHandler.post(() -> tvStatus.setText("⚠️ 画像読み込み失敗"));
                Log.w(TAG, "OCR image load failed", e);
            }
        });
    }

    /**
     * OCRテキストから追跡番号候補を抽出（フリマスクショ対応・高精度版）
     *
     * 精度向上の仕組み:
     * 1. 全角→半角正規化 + OCR誤認識補正
     * 2. 電話番号・郵便番号・価格・日付の除外
     * 3. 追跡番号キーワード近傍を優先スコアリング
     * 4. CarrierDetectorで検証（キャリア判定できる=追跡番号の可能性大）
     */
    private List<String> extractTrackingCandidates(String text) {
        // OCRの誤認識対策: 全角→半角
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '０' && c <= '９') sb.append((char) (c - '０' + '0'));
            else if (c >= 'Ａ' && c <= 'Ｚ') sb.append((char) (c - 'Ａ' + 'A'));
            else if (c >= 'ａ' && c <= 'ｚ') sb.append((char) (c - 'ａ' + 'a'));
            else sb.append(c);
        }
        String normalized = sb.toString();

        // 追跡番号の近傍キーワード（前後80文字以内にあればスコアUP）
        java.util.regex.Pattern contextPattern = java.util.regex.Pattern.compile(
                "追跡|伝票|送り状|問い?合わせ|番号|tracking|荷物|配送|発送|出荷"
                + "|ゆうパック|レターパック|クリックポスト|ネコポス|宅急便|飛脚"
                + "|ヤマト|佐川|郵便|配達");

        // 除外パターン: 電話番号・郵便〒・価格・日付
        java.util.regex.Pattern excludePattern = java.util.regex.Pattern.compile(
                "^0[0-9]{1,4}[- ]?[0-9]{1,4}[- ]?[0-9]{3,4}$"  // 電話番号 0x-xxxx-xxxx
                + "|^0[789]0"                                       // 携帯 070/080/090
                + "|^0120"                                          // フリーダイヤル
                + "|^\\d{3}[- ]?\\d{4}$"                           // 郵便番号 xxx-xxxx
        );

        // --- 候補抽出 ---
        List<String> rawCandidates = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();

        // 1) 国際郵便 S10規格: AA123456789BB
        java.util.regex.Matcher m1 = java.util.regex.Pattern
                .compile("(?i)\\b([A-Z]{2}\\d{8,9}[A-Z]{2})\\b")
                .matcher(normalized);
        while (m1.find()) {
            String c = m1.group(1).toUpperCase();
            if (!rawCandidates.contains(c)) { rawCandidates.add(c); positions.add(m1.start()); }
        }

        // 2) Amazon TBA
        java.util.regex.Matcher m2 = java.util.regex.Pattern
                .compile("(?i)\\b(TBA\\d{10,12})\\b")
                .matcher(normalized);
        while (m2.find()) {
            String c = m2.group(1).toUpperCase();
            if (!rawCandidates.contains(c)) { rawCandidates.add(c); positions.add(m2.start()); }
        }

        // 3) CNJP系
        java.util.regex.Matcher m3 = java.util.regex.Pattern
                .compile("(?i)\\b(CNJP\\d{6,18})\\b")
                .matcher(normalized);
        while (m3.find()) {
            String c = m3.group(1).toUpperCase();
            if (!rawCandidates.contains(c)) { rawCandidates.add(c); positions.add(m3.start()); }
        }

        // 4) 国内追跡番号: 数字10-14桁
        java.util.regex.Matcher m4 = java.util.regex.Pattern
                .compile("[0-9][0-9\\-]{8,16}[0-9]")
                .matcher(normalized);
        while (m4.find()) {
            String raw = m4.group().replaceAll("[^0-9]", "");
            if (raw.length() >= 10 && raw.length() <= 14 && !rawCandidates.contains(raw)) {
                rawCandidates.add(raw);
                positions.add(m4.start());
            }
        }

        // --- フィルタリング & スコアリング ---
        List<String> scored = new ArrayList<>();     // 高スコア（キーワード近傍 or キャリア検証OK）
        List<String> unscored = new ArrayList<>();   // 低スコア

        for (int i = 0; i < rawCandidates.size(); i++) {
            String candidate = rawCandidates.get(i);
            int pos = positions.get(i);

            // 除外チェック（数字のみの候補に適用）
            String digitsOnly = candidate.replaceAll("[^0-9]", "");
            if (candidate.matches("[0-9\\-\\s]+") && excludePattern.matcher(digitsOnly).find()) {
                continue;
            }

            // 価格っぽい: 直前に¥/$や「円」直後
            if (pos > 0) {
                int lookBack = Math.max(0, pos - 3);
                String before = normalized.substring(lookBack, pos);
                if (before.contains("¥") || before.contains("$") || before.contains("￥")) continue;
            }
            int endPos = pos + candidate.length();
            if (endPos < normalized.length()) {
                String after = normalized.substring(endPos, Math.min(endPos + 2, normalized.length()));
                if (after.startsWith("円") || after.startsWith("個")) continue;
            }

            // スコアリング
            boolean hasContext = false;
            int ctxStart = Math.max(0, pos - 80);
            int ctxEnd = Math.min(normalized.length(), endPos + 80);
            String context = normalized.substring(ctxStart, ctxEnd);
            if (contextPattern.matcher(context).find()) {
                hasContext = true;
            }

            // CarrierDetectorで検証（キャリア判定可能ならスコアUP）
            boolean carrierMatch = false;
            CarrierDetector.DetectionResult det = CarrierDetector.detect(candidate);
            if (det != null && det.carrier != CarrierDetector.Carrier.UNKNOWN) {
                carrierMatch = true;
            }

            if (hasContext || carrierMatch) {
                scored.add(candidate);
            } else {
                unscored.add(candidate);
            }
        }

        // 高スコア候補を先頭に、低スコアを後ろに
        scored.addAll(unscored);
        return scored;
    }

    // ========================================================================
    // ZXing 結果受け取り
    // ========================================================================

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        // バックアップ保存先フォルダ選択
        if (requestCode == REQ_PICK_BACKUP_DIR) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                android.net.Uri uri = data.getData();
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                BackupHelper.setTreeUri(this, uri);
                BackupHelper.schedule(this);
                Toast.makeText(this, "✅ 保存先: " + BackupHelper.getFolderLabel(this),
                        Toast.LENGTH_SHORT).show();
                runBackupNow();
            }
            return;
        }
        // 追跡詳細画面から戻った → そのアイテムを自動再スクレイプ
        if (requestCode == REQ_TRACKING_DETAIL) {
            if (lastViewedTrackingNumber != null && !lastViewedTrackingNumber.isEmpty()) {
                Log.d(TAG, "Back from detail → auto-refresh: " + lastViewedTrackingNumber);
                refreshSingleStatus(lastViewedTrackingNumber);
            }
            lastViewedTrackingNumber = null;
            return;
        }

        // OCRギャラリー結果（スクショ読み取り）
        if (requestCode == REQ_OCR_GALLERY) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                processOcrImage(data.getData());
            } else {
                tvStatus.setText("スクショ選択キャンセル");
            }
            return;
        }

        // OCRカメラ結果
        if (requestCode == REQ_OCR_CAMERA) {
            if (resultCode == RESULT_OK && ocrImageUri != null) {
                processOcrImage(ocrImageUri);
            } else {
                tvStatus.setText("OCRキャンセル");
                // キャッシュファイルを削除
                if (ocrImageUri != null) {
                    try {
                        new java.io.File(new java.io.File(getCacheDir(), "ocr"),
                            ocrImageUri.getLastPathSegment()).delete();
                    } catch (Exception ignore) {}
                }
            }
            ocrImageUri = null;
            return;
        }

        // ZXingバーコード結果
        IntentResult result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data);
        if (result != null) {
            if (result.getContents() != null) {
                handleScanResult(result.getContents(), result.getFormatName());
            } else {
                tvStatus.setText("スキャンキャンセル");
            }
        } else {
            super.onActivityResult(requestCode, resultCode, data);
        }
    }

    // ========================================================================
    // スキャン結果処理
    // ========================================================================

    private void handleScanResult(final String rawText, final String symbology) {
        // ハイフン・スペース除去で統一（表示も保存もハイフンなし）
        final String normalizedText = rawText.replaceAll("[\\-\\s]", "").trim();
        mainHandler.post(() -> {
            tvResult.setVisibility(View.VISIBLE);
            tvResult.setText("📦 " + normalizedText);
            progressBar.setVisibility(View.VISIBLE);
            tvStatus.setText("解析中...");

            CarrierDetector.DetectionResult detection = CarrierDetector.detect(normalizedText);
            progressBar.setVisibility(View.GONE);

            if (detection.carrier == CarrierDetector.Carrier.UNKNOWN) {
                historyManager.add(detection, normalizedText, symbology);
                refreshHistory();
                tvStatus.setText("⚠️ キャリア不明\n番号: " + normalizedText);
                Toast.makeText(this, "キャリアを識別できませんでした", Toast.LENGTH_SHORT).show();
                return;
            }

            String statusText = detection.carrier.emoji + " " + detection.carrier.displayName
                    + "\n" + detection.description
                    + "\n追跡番号: " + detection.trackingNumber;
            tvStatus.setText(statusText);

            showTrackingPicker(detection, normalizedText, symbology);
        });
    }

    // ========================================================================
    // 追跡先選択ダイアログ
    // ========================================================================

    /** タグ選択ダイアログ（スキャン後 & 既存番号から） */
    private void showTagPicker(String trackingNumber) {
        new AlertDialog.Builder(this)
                .setTitle("🏷 タグ付け: " + trackingNumber)
                .setItems(new String[]{"🏠 個人用", "🤝 顧客用", "🚫 タグなし"}, (d, w) -> {
                    String tag;
                    if (w == 0) tag = "personal";
                    else if (w == 1) tag = "customer";
                    else tag = "";
                    historyManager.updateTag(trackingNumber, tag);
                    refreshHistory();
                    String label = w == 0 ? "個人用" : w == 1 ? "顧客用" : "タグなし";
                    Toast.makeText(this, "🏷 " + label + "に設定", Toast.LENGTH_SHORT).show();
                    // 個人用・顧客用の場合は品名入力へ
                    if (!tag.isEmpty()) {
                        showItemNameDialog(trackingNumber);
                    }
                })
                .show();
    }

    /** 品名入力ダイアログ（タグ変更や長押しからの呼び出し用） */
    private void showItemNameDialog(String trackingNumber) {
        showItemNameDialog(trackingNumber, null);
    }

    /** 品名入力ダイアログ（コールバック付き — スキャン直後に追跡画面を開く用） */
    private void showItemNameDialog(String trackingNumber, Runnable onDone) {
        // 既存の品名を取得
        String current = "";
        for (ScanHistoryManager.ScanRecord r : historyManager.loadAll()) {
            if (trackingNumber.equals(r.trackingNumber)) {
                current = r.itemName != null ? r.itemName : "";
                break;
            }
        }
        final EditText input = new EditText(this);
        input.setHint("品名を入力（例: ノートPC, キーボード）");
        input.setText(current);
        input.setSelectAllOnFocus(true);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("📝 品名: " + trackingNumber)
                .setView(input)
                .setPositiveButton("保存", (d, w) -> {
                    String name = input.getText().toString().trim();
                    historyManager.updateItemName(trackingNumber, name);
                    refreshHistory();
                    if (!name.isEmpty()) {
                        Toast.makeText(this, "📝 品名: " + name, Toast.LENGTH_SHORT).show();
                    }
                    if (onDone != null) onDone.run();
                })
                .setNegativeButton("スキップ", (d, w) -> {
                    if (onDone != null) onDone.run();
                });
        builder.show();
    }

    private void showTrackingPicker(CarrierDetector.DetectionResult detection,
                                    String rawText, String symbology) {
        List<String> labels = new ArrayList<>();
        List<String> urls   = new ArrayList<>();

        if (detection.trackingUrl != null) {
            labels.add(detection.carrier.emoji + " " + detection.carrier.displayName + "（検出）");
            urls.add(detection.trackingUrl);
        }

        for (CarrierDetector.TrackingOption opt : CarrierDetector.buildOptions(detection.trackingNumber)) {
            if (!urls.contains(opt.url)) {
                labels.add(opt.label);
                urls.add(opt.url);
            }
        }

        String[] labelArray = labels.toArray(new String[0]);
        final String sym = symbology != null ? symbology : "";

        new AlertDialog.Builder(this)
                .setTitle(detection.carrier.emoji + " " + detection.trackingNumber
                        + "\n" + detection.description)
                .setItems(labelArray, (dialog, which) -> {
                    ScanHistoryManager.ScanRecord rec = new ScanHistoryManager.ScanRecord(
                            ScanHistoryManager.nowTimestamp(),
                            "",
                            labels.get(which),
                            detection.trackingNumber,
                            urls.get(which),
                            rawText,
                            sym
                    );
                    historyManager.add(rec);
                    refreshHistory();

                    // 17track に自動登録（バックグラウンド）
                    autoRegisterWith17Track(detection.trackingNumber);

                    // タグ選択後に追跡画面を開く
                    final String selectedUrl = urls.get(which);
                    final String selectedLabel = labels.get(which);
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("🏷 タグ付け: " + detection.trackingNumber)
                            .setItems(new String[]{"🏠 個人用", "🤝 顧客用", "🚫 タグなし"}, (d2, w2) -> {
                                String tag = w2 == 0 ? "personal" : w2 == 1 ? "customer" : "";
                                historyManager.updateTag(detection.trackingNumber, tag);
                                refreshHistory();

                                // 個人用・顧客用の場合は品名入力へ
                                if (!tag.isEmpty()) {
                                    showItemNameDialog(detection.trackingNumber, () -> {
                                        Intent intent2 = new Intent(MainActivity.this, TrackingActivity.class);
                                        intent2.putExtra(TrackingActivity.EXTRA_TRACKING_URL, selectedUrl);
                                        intent2.putExtra(TrackingActivity.EXTRA_CARRIER, selectedLabel);
                                        intent2.putExtra(TrackingActivity.EXTRA_TRACKING_NUM, detection.trackingNumber);
                                        intent2.putExtra(TrackingActivity.EXTRA_RAW, rawText);
                                        startActivity(intent2);
                                    });
                                    return;
                                }

                                Intent intent = new Intent(MainActivity.this, TrackingActivity.class);
                                intent.putExtra(TrackingActivity.EXTRA_TRACKING_URL, selectedUrl);
                                intent.putExtra(TrackingActivity.EXTRA_CARRIER, selectedLabel);
                                intent.putExtra(TrackingActivity.EXTRA_TRACKING_NUM, detection.trackingNumber);
                                intent.putExtra(TrackingActivity.EXTRA_RAW, rawText);
                                startActivity(intent);
                            })
                            .setCancelable(false)
                            .show();
                })
                .setNeutralButton("📋 コピー", (d, w) -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(android.content.ClipData.newPlainText(
                            "tracking", detection.trackingNumber));
                    Toast.makeText(this, "📋 コピーしました: " + detection.trackingNumber,
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("キャンセル", (d, w) -> {
                    historyManager.add(detection, rawText, sym);
                    refreshHistory();
                    autoRegisterWith17Track(detection.trackingNumber);
                })
                .show();
    }

    // ========================================================================
    // 履歴
    // ========================================================================

    private void refreshHistory() {
        List<ScanHistoryManager.ScanRecord> all = historyManager.loadAll();

        // タグタブでフィルタ
        List<ScanHistoryManager.ScanRecord> tagFiltered = new ArrayList<>();
        for (ScanHistoryManager.ScanRecord r : all) {
            switch (currentTagTab) {
                case TAG_PERSONAL:
                    if ("personal".equals(r.tag)) tagFiltered.add(r);
                    break;
                case TAG_CUSTOMER:
                    if ("customer".equals(r.tag)) tagFiltered.add(r);
                    break;
                default: // TAG_ALL
                    tagFiltered.add(r);
                    break;
            }
        }

        // ステータスタブでフィルタ
        List<ScanHistoryManager.ScanRecord> filtered = new ArrayList<>();
        for (ScanHistoryManager.ScanRecord r : tagFiltered) {
            switch (currentTab) {
                case TAB_IN_TRANSIT:
                    if (r.deliveryStatus == ScanHistoryManager.DeliveryStatus.IN_TRANSIT
                            || r.deliveryStatus == ScanHistoryManager.DeliveryStatus.ALERT) {
                        filtered.add(r);
                    }
                    break;
                case TAB_DELIVERED:
                    if (r.deliveryStatus == ScanHistoryManager.DeliveryStatus.DELIVERED) {
                        filtered.add(r);
                    }
                    break;
                default: // TAB_ALL
                    filtered.add(r);
                    break;
            }
        }

        // タグタブラベルに件数を反映
        long personalCount = 0, customerCount = 0;
        for (ScanHistoryManager.ScanRecord r : all) {
            if ("personal".equals(r.tag)) personalCount++;
            else if ("customer".equals(r.tag)) customerCount++;
        }
        tabTagAll.setText("🏷 全荷物(" + all.size() + ")");
        tabPersonal.setText("🏠 個人(" + personalCount + ")");
        tabCustomer.setText("🤝 顧客(" + customerCount + ")");

        // ステータスタブラベルに件数を反映（タグフィルタ後）
        tabAll.setText("すべて(" + tagFiltered.size() + ")");
        long inTransitCount = 0, deliveredCount = 0;
        for (ScanHistoryManager.ScanRecord r : tagFiltered) {
            if (r.deliveryStatus == ScanHistoryManager.DeliveryStatus.IN_TRANSIT
                    || r.deliveryStatus == ScanHistoryManager.DeliveryStatus.ALERT) {
                inTransitCount++;
            } else if (r.deliveryStatus == ScanHistoryManager.DeliveryStatus.DELIVERED) {
                deliveredCount++;
            }
        }
        tabInTransit.setText("配送中(" + inTransitCount + ")");
        tabDelivered.setText("配達済み(" + deliveredCount + ")");

        // ソート: ピン止め → 未配達(時系列) → 配達済み(時系列)
        // loadAll() は新しい順なので、各グループ内の順序はそのまま維持
        List<ScanHistoryManager.ScanRecord> pinnedList = new ArrayList<>();
        List<ScanHistoryManager.ScanRecord> activeList = new ArrayList<>();
        List<ScanHistoryManager.ScanRecord> deliveredList = new ArrayList<>();
        for (ScanHistoryManager.ScanRecord r : filtered) {
            if (r.pinned) {
                pinnedList.add(r);
            } else if (r.deliveryStatus == ScanHistoryManager.DeliveryStatus.DELIVERED) {
                deliveredList.add(r);
            } else {
                activeList.add(r);
            }
        }
        List<ScanHistoryManager.ScanRecord> sorted = new ArrayList<>();
        sorted.addAll(pinnedList);
        sorted.addAll(activeList);
        sorted.addAll(deliveredList);

        closeOpenSwipe();
        historyAdapter.clear();
        historyAdapter.addAll(sorted);
        historyAdapter.notifyDataSetChanged();

        if (filtered.isEmpty()) {
            tvHistoryEmpty.setVisibility(View.VISIBLE);
            String emptyMsg;
            switch (currentTab) {
                case TAB_IN_TRANSIT: emptyMsg = "配送中の荷物はありません"; break;
                case TAB_DELIVERED:  emptyMsg = "配達済みの荷物はありません"; break;
                default:             emptyMsg = "スキャン履歴はまだありません"; break;
            }
            tvHistoryEmpty.setText(emptyMsg);
            lvHistory.setVisibility(View.GONE);
        } else {
            tvHistoryEmpty.setVisibility(View.GONE);
            lvHistory.setVisibility(View.VISIBLE);
        }
    }

    // ========================================================================
    // プレミアム課金ダイアログ
    // ========================================================================

    private void showPremiumDialog(String message) {
        int daysLeft = BillingManager.getTrialDaysRemaining(this);
        String trialInfo = "";
        if (daysLeft > 0) {
            trialInfo = "\n\n🎁 現在お試し期間中（残り" + daysLeft + "日）";
        } else {
            trialInfo = "\n\n⏰ お試し期間が終了しました";
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("⭐ JpTracker Premium")
                .setMessage(message + "\n\nOCRスキャンとバックグラウンド自動更新が使えるようになります。"
                        + trialInfo + "\n\n"
                        + "月額: " + (billingManager != null ? billingManager.getMonthlyPrice() : "¥600") + "\n"
                        + "年額: " + (billingManager != null ? billingManager.getYearlyPrice() : "¥4,000")
                        + "（2ヶ月お得！）")
                .setPositiveButton("月額で購入", (d, w) -> {
                    if (billingManager != null) billingManager.launchPurchaseFlow(this, false);
                })
                .setNeutralButton("年額で購入", (d, w) -> {
                    if (billingManager != null) billingManager.launchPurchaseFlow(this, true);
                })
                .setNegativeButton("あとで", null)
                .show();
    }

    /** トライアル残り3日以下で通知 */
    private void showTrialReminderIfNeeded() {
        if (BuildConfig.IS_KOUBOU) return;
        android.content.SharedPreferences prefs =
                getSharedPreferences("jptracker_billing", MODE_PRIVATE);
        if (prefs.getBoolean("is_premium", false)) return;  // 課金済み
        int daysLeft = BillingManager.getTrialDaysRemaining(this);
        if (daysLeft <= 0) {
            // 期限切れ → 初回のみ通知
            String key = "trial_expired_shown";
            if (!prefs.getBoolean(key, false)) {
                prefs.edit().putBoolean(key, true).apply();
                showPremiumDialog("⏰ 7日間のお試し期間が終了しました");
            }
        } else if (daysLeft <= 3) {
            // 残り3日以下 → 1日1回通知
            String key = "trial_remind_day_" + daysLeft;
            if (!prefs.getBoolean(key, false)) {
                prefs.edit().putBoolean(key, true).apply();
                Toast.makeText(this, "🎁 お試し期間 残り" + daysLeft + "日",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    // ========================================================================
    // HistoryAdapter
    // ========================================================================

    private class HistoryAdapter extends ArrayAdapter<ScanHistoryManager.ScanRecord> {

        HistoryAdapter() {
            super(MainActivity.this, R.layout.item_history);
        }

        private final float SWIPE_REVEAL_WIDTH =
                MainActivity.this.getResources().getDisplayMetrics().density * 120; // 120dp

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = LayoutInflater.from(getContext())
                        .inflate(R.layout.item_history, parent, false);
            }

            ScanHistoryManager.ScanRecord rec = getItem(position);
            if (rec == null) return convertView;

            // foreground のスワイプ状態をリセット
            View foreground = convertView.findViewById(R.id.foreground);
            foreground.setTranslationX(0);
            if (currentOpenSwipeView == foreground) {
                currentOpenSwipeView = null;
            }

            TextView tvEmoji   = convertView.findViewById(R.id.tvItemEmoji);
            TextView tvCarrier = convertView.findViewById(R.id.tvItemCarrier);
            TextView tvNumber  = convertView.findViewById(R.id.tvItemNumber);
            TextView tvTime    = convertView.findViewById(R.id.tvItemTime);

            // ステータスバッジを emoji で表示
            String statusBadge = statusBadge(rec.deliveryStatus);
            tvEmoji.setText(statusBadge.isEmpty() ? rec.carrierEmoji : statusBadge);

            // キャリア名 + ステータスラベル（取得済みの場合）
            String carrierLine = rec.carrierName;
            if (rec.pinned) {
                carrierLine = "📌 " + carrierLine;
            }
            if (!rec.statusLabel.isEmpty()) {
                carrierLine += "  [" + rec.statusLabel + "]";
            }
            tvCarrier.setText(carrierLine);

            // タグバッジ + 追跡番号 + 品名 + 最新イベント
            StringBuilder numBuilder = new StringBuilder();
            // タグバッジ
            if ("personal".equals(rec.tag)) {
                numBuilder.append("🏠個人 ");
            } else if ("customer".equals(rec.tag)) {
                numBuilder.append("🤝顧客 ");
            }
            numBuilder.append(rec.trackingNumber != null && !rec.trackingNumber.isEmpty()
                    ? rec.trackingNumber : rec.rawText);
            // 品名
            if (rec.itemName != null && !rec.itemName.isEmpty()) {
                numBuilder.append("\n📝 ").append(rec.itemName);
            }
            // 最新イベント
            if (!rec.latestEvent.isEmpty()) {
                numBuilder.append("\n").append(rec.latestEvent);
            }
            tvNumber.setText(numBuilder.toString());
            tvTime.setText(rec.timestamp);

            // ── 日時タップ → スワイプ開閉トグル ──
            final View fg = foreground;
            tvTime.setOnClickListener(v -> {
                if (currentOpenSwipeView != null && currentOpenSwipeView != fg) {
                    closeOpenSwipe();
                }
                float tx = fg.getTranslationX();
                if (tx < 0) {
                    // 閉じる
                    fg.animate().translationX(0).setDuration(150).start();
                    currentOpenSwipeView = null;
                } else {
                    // 開く
                    fg.animate().translationX(-SWIPE_REVEAL_WIDTH).setDuration(150).start();
                    currentOpenSwipeView = fg;
                }
            });

            // ── 追跡番号長押し → メニュー (コピー/更新) ──
            tvNumber.setOnLongClickListener(v -> {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(rec.trackingNumber)
                        .setItems(new String[]{"📋 追跡番号をコピー", "📤 追跡番号を共有", "🏷 タグ変更", "📝 品名編集", "🔄 ステータスを更新"}, (d, w) -> {
                            if (w == 0) {
                                android.content.ClipboardManager cm =
                                        (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                                cm.setPrimaryClip(android.content.ClipData.newPlainText(
                                        "tracking", rec.trackingNumber));
                                Toast.makeText(MainActivity.this, "📋 コピー: " + rec.trackingNumber,
                                        Toast.LENGTH_SHORT).show();
                            } else if (w == 1) {
                                Intent shareIntent = new Intent(Intent.ACTION_SEND);
                                shareIntent.setType("text/plain");
                                shareIntent.putExtra(Intent.EXTRA_TEXT, "追跡番号: " + rec.trackingNumber);
                                startActivity(Intent.createChooser(shareIntent, "追跡番号を共有"));
                            } else if (w == 2) {
                                showTagPicker(rec.trackingNumber);
                            } else if (w == 3) {
                                showItemNameDialog(rec.trackingNumber);
                            } else {
                                refreshSingleStatus(rec.trackingNumber);
                            }
                        })
                        .show();
                return true;
            });

            // ── 追跡番号タップ → 詳細画面 ──
            tvNumber.setOnClickListener(v -> {
                if (currentOpenSwipeView != null) {
                    closeOpenSwipe();
                    return;
                }
                if (rec.trackingUrl != null && !rec.trackingUrl.isEmpty()) {
                    Intent intent = new Intent(MainActivity.this, TrackingActivity.class);
                    intent.putExtra(TrackingActivity.EXTRA_TRACKING_URL, rec.trackingUrl);
                    intent.putExtra(TrackingActivity.EXTRA_CARRIER, rec.carrierName);
                    intent.putExtra(TrackingActivity.EXTRA_TRACKING_NUM, rec.trackingNumber);
                    intent.putExtra(TrackingActivity.EXTRA_RAW, rec.rawText);
                    lastViewedTrackingNumber = rec.trackingNumber;
                    startActivityForResult(intent, REQ_TRACKING_DETAIL);
                }
            });

            // ── foreground全体タップ（追跡番号/日時以外）→ 詳細画面 ──
            foreground.setOnClickListener(v -> {
                if (currentOpenSwipeView != null) {
                    closeOpenSwipe();
                    return;
                }
                if (rec.trackingUrl != null && !rec.trackingUrl.isEmpty()) {
                    Intent intent = new Intent(MainActivity.this, TrackingActivity.class);
                    intent.putExtra(TrackingActivity.EXTRA_TRACKING_URL, rec.trackingUrl);
                    intent.putExtra(TrackingActivity.EXTRA_CARRIER, rec.carrierName);
                    intent.putExtra(TrackingActivity.EXTRA_TRACKING_NUM, rec.trackingNumber);
                    intent.putExtra(TrackingActivity.EXTRA_RAW, rec.rawText);
                    lastViewedTrackingNumber = rec.trackingNumber;
                    startActivityForResult(intent, REQ_TRACKING_DETAIL);
                }
            });

            // 📌ピンボタン
            View btnPin = convertView.findViewById(R.id.btnPin);
            btnPin.setOnClickListener(v -> {
                String num = rec.trackingNumber;
                historyManager.togglePin(num);
                closeOpenSwipe();
                refreshHistory();
                Toast.makeText(MainActivity.this,
                        rec.pinned ? "📌 ピン解除: " + num : "📌 ピン止め: " + num,
                        Toast.LENGTH_SHORT).show();
            });

            // 🗑削除ボタン
            View btnDelete = convertView.findViewById(R.id.btnDelete);
            btnDelete.setOnClickListener(v -> {
                String num = rec.trackingNumber;
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("🗑 削除確認")
                        .setMessage(num + " を履歴から削除しますか？")
                        .setPositiveButton("削除", (d, w) -> {
                            historyManager.remove(num);
                            closeOpenSwipe();
                            refreshHistory();
                            Toast.makeText(MainActivity.this,
                                    "🗑 削除: " + num, Toast.LENGTH_SHORT).show();
                        })
                        .setNegativeButton("キャンセル", (d, w) -> {
                            closeOpenSwipe();
                        })
                        .show();
            });

            return convertView;
        }

        private String statusBadge(ScanHistoryManager.DeliveryStatus status) {
            switch (status) {
                case IN_TRANSIT: return "🚚";
                case DELIVERED:  return "✅";
                case ALERT:      return "⚠️";
                default:         return "";
            }
        }
    }
}
