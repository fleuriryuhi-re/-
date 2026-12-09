package com.misagi.jptracker;

import android.app.Activity;
import android.util.Log;

import com.panasonic.toughpad.android.api.ToughpadApi;
import com.panasonic.toughpad.android.api.ToughpadApiListener;
import com.panasonic.toughpad.android.api.barcode.BarcodeData;
import com.panasonic.toughpad.android.api.barcode.BarcodeException;
import com.panasonic.toughpad.android.api.barcode.BarcodeListener;
import com.panasonic.toughpad.android.api.barcode.BarcodeReader;
import com.panasonic.toughpad.android.api.barcode.BarcodeReaderManager;

import java.util.List;
import java.util.concurrent.TimeoutException;

/**
 * ToughpadScannerHelper — 本物のToughpad SDK（Toughpad.jar）を直接使用。
 * BarcodeListener & ToughpadApiListener を実装し、ハードウェアスキャナーを管理する。
 */
public class ToughpadScannerHelper implements ToughpadApiListener, BarcodeListener {

    private static final String TAG = "ToughpadScanner";
    private static final long ENABLE_TIMEOUT_MS = 10000L;

    private final Activity activity;
    private final ScanCallback callback;

    private List<BarcodeReader> readers;
    private BarcodeReader activeReader;
    private boolean apiConnected = false;

    public interface ScanCallback {
        void onScanned(String rawText, String symbology);
        void onError(String message);
        void onReady();
    }

    public ToughpadScannerHelper(Activity activity, ScanCallback callback) {
        this.activity = activity;
        this.callback = callback;
    }

    // ─── ライフサイクル ───────────────────────────────────────────────

    /** Activity.onResume() で呼ぶ */
    public void open() {
        // 汎用機（パナソニックToughpad以外）ではToughpad API Serviceが無く
        // ToughpadApi.initialize() が RuntimeException を投げるため握り潰す。
        // → isToughpadMode()=false になり、呼び出し側はZXingカメラスキャンへフォールバック。
        try {
            if (!ToughpadApi.isAlreadyInitialized()) {
                Log.d(TAG, "ToughpadApi.initialize()");
                ToughpadApi.initialize(activity, this);
            } else {
                // 既に初期化済みなら直接 getBarcodeReaders を呼ぶ
                Log.d(TAG, "Already initialized, fetching readers directly");
                fetchAndEnableReader();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Toughpad API unavailable - generic device fallback: " + t.getMessage());
        }
    }

    /** Activity.onPause() で呼ぶ */
    public void close() {
        try {
            disableReader();
            ToughpadApi.destroy();
            Log.d(TAG, "ToughpadApi.destroy()");
        } catch (Throwable t) {
            Log.w(TAG, "Toughpad close skipped (generic device): " + t.getMessage());
        }
    }

    // ─── ToughpadApiListener ─────────────────────────────────────────

    @Override
    public void onApiConnected(int version) {
        Log.d(TAG, "onApiConnected: server version=" + version);
        apiConnected = true;
        fetchAndEnableReader();
    }

    @Override
    public void onApiDisconnected() {
        Log.d(TAG, "onApiDisconnected");
        apiConnected = false;
        activeReader = null;
    }

    // ─── BarcodeListener ─────────────────────────────────────────────

    @Override
    public void onRead(BarcodeReader reader, final BarcodeData data) {
        final String text = data.getTextData();
        final String sym  = data.getSymbology();
        Log.d(TAG, "onRead: sym=" + sym + " text=" + text);

        // 読み取り完了 → ハードウェアが自然停止しているため何もしない

        if (callback != null) {
            activity.runOnUiThread(new Runnable() {
                @Override public void run() {
                    callback.onScanned(text, sym);
                }
            });
        }
    }

    // ─── スキャントリガー ─────────────────────────────────────────────

    /**
     * ソフトウェアトリガー開始。
     * サンプルコード準拠：UIスレッドから直接呼ぶ（Binder IPC なのでスレッド不問だが一致させる）。
     * isEnabled() チェックは外す — リーダーが有効化される前でも BarcodeException をスローさせる。
     */
    public void triggerScan() {
        if (activeReader == null) {
            Log.w(TAG, "triggerScan: activeReader is null");
            if (callback != null) callback.onError("スキャナー未接続（再起動してください）");
            return;
        }
        try {
            boolean enabled = activeReader.isEnabled();
            Log.d(TAG, "pressSoftwareTrigger(true) isEnabled=" + enabled);
            if (!enabled) {
                // isEnabled=false → 非同期で再有効化してからトリガー
                reEnableAndTrigger();
                return;
            }
            activeReader.pressSoftwareTrigger(true);
        } catch (BarcodeException e) {
            Log.e(TAG, "pressSoftwareTrigger(true) failed: " + e.getMessage());
            if (callback != null) callback.onError("スキャンエラー: " + e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "pressSoftwareTrigger(true) unexpected error: " + e.getMessage());
            if (callback != null) callback.onError("スキャナーエラー（再起動してください）");
        }
    }

    /** isEnabled=false 時に再有効化してからトリガーする */
    private void reEnableAndTrigger() {
        final BarcodeReader reader = activeReader;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    // サービス再起動直後は「already used by another application」が出ることがある
                    // → まず disable() を試みてからenable()する
                    try {
                        if (reader.isEnabled()) {
                            reader.disable();
                            Log.d(TAG, "reEnableAndTrigger: disable() 完了");
                        }
                    } catch (Exception e) {
                        Log.d(TAG, "reEnableAndTrigger: disable() スキップ (" + e.getMessage() + ")");
                    }

                    Log.d(TAG, "reEnableAndTrigger: enable() 開始");
                    reader.enable(ENABLE_TIMEOUT_MS);
                    Log.d(TAG, "reEnableAndTrigger: enable() 成功 → pressSoftwareTrigger(true)");
                    reader.pressSoftwareTrigger(true);

                } catch (IllegalStateException e) {
                    // "already enabled" or "already used by another application"
                    // SDKが自動リトライ中 → 少し待ってからトリガーだけ試みる
                    Log.w(TAG, "reEnableAndTrigger: " + e.getMessage() + " → 1秒待機後にトリガー再試行");
                    try { Thread.sleep(1000); } catch (InterruptedException ie) { return; }
                    try {
                        reader.pressSoftwareTrigger(true);
                    } catch (Exception e2) {
                        Log.e(TAG, "reEnableAndTrigger: トリガー再試行も失敗: " + e2.getMessage());
                        notifyError("スキャナー再起動中... しばらくお待ちください");
                    }

                } catch (Exception e) {
                    Log.e(TAG, "reEnableAndTrigger 失敗: " + e.getMessage());
                    notifyError("スキャナー再起動中... しばらくお待ちください");
                }
            }
        }).start();
    }

    private void notifyError(final String msg) {
        if (callback != null) {
            activity.runOnUiThread(new Runnable() {
                @Override public void run() {
                    callback.onError(msg);
                }
            });
        }
    }

    /** ソフトウェアトリガー解放 */
    public void stopScan() {
        if (activeReader == null) return;
        Log.d(TAG, "pressSoftwareTrigger(false)");
        try {
            activeReader.pressSoftwareTrigger(false);
        } catch (BarcodeException e) {
            Log.w(TAG, "pressSoftwareTrigger(false) failed: " + e.getMessage());
        } catch (Exception e) {
            // IBarcodeServiceバインダー消失時のNullPointerException等をキャッチ
            Log.w(TAG, "pressSoftwareTrigger(false) unexpected error (binder lost?): " + e.getMessage());
        }
    }

    public boolean isScannerReady() {
        if (activeReader == null) return false;
        try {
            return activeReader.isEnabled();
        } catch (IllegalStateException e) {
            // Object is disposed
            return false;
        }
    }

    /** Toughpad SDK が接続され、リーダーが取得できた場合 true */
    public boolean isToughpadMode() {
        return apiConnected && activeReader != null;
    }

    public boolean isHardwareTriggerEnabled() {
        return activeReader != null
                && activeReader.isEnabled()
                && activeReader.isHardwareTriggerAvailable()
                && activeReader.isHardwareTriggerEnabled();
    }

    // ─── 内部処理 ─────────────────────────────────────────────────────

    private void fetchAndEnableReader() {
        readers = BarcodeReaderManager.getBarcodeReaders();
        if (readers == null || readers.isEmpty()) {
            Log.w(TAG, "No BarcodeReader found on this device");
            if (callback != null) {
                activity.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        callback.onError("バーコードリーダーが見つかりません（ZXingフォールバックを使用）");
                    }
                });
            }
            return;
        }

        // ===== リーダー選択ロジック =====
        // 優先順位: ONE_DIMENSIONAL > TWO_DIMENSIONAL > CAMERA
        // 物流伝票(Code128/GS1-128)は ONE_DIMENSIONAL リーダーでしか読めない
        // ※ 全リーダーを列挙してログ出力してから選択する
        activeReader = null;
        BarcodeReader oneDimReader  = null;
        BarcodeReader twoDimReader  = null;
        BarcodeReader cameraReader  = null;

        for (BarcodeReader r : readers) {
            int t = r.getBarcodeType();
            String typeName = t == BarcodeReader.BARCODE_TYPE_ONE_DIMENSIONAL ? "1D"
                            : t == BarcodeReader.BARCODE_TYPE_TWO_DIMENSIONAL ? "2D"
                            : "CAMERA";
            Log.i(TAG, "Available reader: " + r.getDeviceName()
                    + "  type=" + t + "(" + typeName + ")"
                    + "  external=" + r.isExternal());
            if (t == BarcodeReader.BARCODE_TYPE_ONE_DIMENSIONAL && oneDimReader == null)  oneDimReader  = r;
            else if (t == BarcodeReader.BARCODE_TYPE_TWO_DIMENSIONAL && twoDimReader == null) twoDimReader  = r;
            else if (t == BarcodeReader.BARCODE_TYPE_CAMERA && cameraReader == null)      cameraReader  = r;
        }

        // 1D 優先 → 物流伝票(Code128, GS1-128/EAN-128)を読むため
        if      (oneDimReader  != null) activeReader = oneDimReader;
        else if (twoDimReader  != null) activeReader = twoDimReader;
        else                            activeReader = readers.get(0);

        Log.i(TAG, "✅ Selected activeReader: " + activeReader.getDeviceName()
                + "  type=" + activeReader.getBarcodeType()
                + "  (1D=" + (oneDimReader != null) + " 2D=" + (twoDimReader != null)
                + " CAM=" + (cameraReader != null) + ")");

        // ===== 全リーダーを有効化してリスナー登録 =====
        // pressSoftwareTrigger は activeReader にのみ呼ぶが、
        // onRead() はどのリーダーからでも受け取れるよう全員登録する
        final List<BarcodeReader> allReaders = new java.util.ArrayList<>(readers);
        final BarcodeReader primaryReader = activeReader;

        new Thread(new Runnable() {
            @Override public void run() {
                boolean primaryOk = false;
                for (BarcodeReader reader : allReaders) {
                    try {
                        reader.enable(ENABLE_TIMEOUT_MS);
                        reader.addBarcodeListener(ToughpadScannerHelper.this);
                        boolean isPrimary = (reader == primaryReader);
                        Log.i(TAG, (isPrimary ? "✅ [PRIMARY] " : "✅ [SUB]    ")
                                + "BarcodeReader.enable() OK"
                                + "  device=" + reader.getDeviceName()
                                + "  type=" + reader.getBarcodeType());
                        if (isPrimary) primaryOk = true;
                    } catch (IllegalStateException e) {
                        // "already enabled" — すでに有効なのでOKとして扱う
                        boolean isPrimary = (reader == primaryReader);
                        Log.i(TAG, (isPrimary ? "✅ [PRIMARY] " : "✅ [SUB]    ")
                                + "BarcodeReader already enabled (ok): " + reader.getDeviceName());
                        if (isPrimary) primaryOk = true;
                    } catch (BarcodeException e) {
                        Log.w(TAG, "BarcodeReader.enable() failed for "
                                + reader.getDeviceName() + ": " + e.getMessage());
                    } catch (TimeoutException e) {
                        Log.w(TAG, "BarcodeReader.enable() timeout for "
                                + reader.getDeviceName());
                    }
                }

                // ハードウェアトリガーをプライマリリーダーで確認
                try {
                    boolean hwAvail = primaryReader.isHardwareTriggerAvailable();
                    Log.i(TAG, "isHardwareTriggerAvailable=" + hwAvail
                            + " (primaryReader=" + primaryReader.getDeviceName() + ")");
                    if (hwAvail) {
                        primaryReader.setHardwareTriggerEnabled(true);
                        Log.i(TAG, "✅ setHardwareTriggerEnabled(true) OK"
                                + "  → 物理スキャンキーで onRead() が直接呼ばれるはず");
                    } else {
                        Log.w(TAG, "⚠️ HardwareTrigger not available"
                                + " → 物理スキャンキーは KeyEvent 経由 (onKeyDown)");
                    }
                } catch (BarcodeException e) {
                    Log.w(TAG, "setHardwareTriggerEnabled failed: " + e.getMessage());
                }

                final boolean ok = primaryOk;
                if (callback != null) {
                    activity.runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (ok) callback.onReady();
                            else    callback.onError("スキャナー有効化エラー（主リーダー失敗）");
                        }
                    });
                }
            }
        }).start();
    }

    private void disableReader() {
        // 有効化したリーダー全部を無効化する
        if (readers != null) {
            for (BarcodeReader r : readers) {
                try {
                    if (r.isEnabled()) {
                        r.clearBarcodeListener();
                        r.disable();
                        Log.d(TAG, "BarcodeReader disabled: " + r.getDeviceName());
                    }
                } catch (IllegalStateException e) {
                    // "Object is disposed" — すでに破棄済みなので無視
                    Log.d(TAG, "BarcodeReader already disposed, skip disable: " + r.getDeviceName());
                } catch (BarcodeException e) {
                    Log.w(TAG, "disable() failed for " + r.getDeviceName()
                            + ": " + e.getMessage());
                }
            }
        }
        activeReader = null;
    }
}
