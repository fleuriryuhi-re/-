package com.misagi.jptracker;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.android.billingclient.api.*;

import java.util.ArrayList;
import java.util.List;

/**
 * Google Play Billing wrapper for JpTracker Premium.
 *
 * Premium features: OCR scan + background auto-update
 * Products:
 *   - jptracker_premium_monthly  (月額 ¥600)
 *   - jptracker_premium_yearly   (年額 ¥4,000)
 */
public class BillingManager implements PurchasesUpdatedListener {

    private static final String TAG = "BillingManager";

    // Google Play Console で設定するサブスクリプション商品ID
    public static final String SKU_MONTHLY = "jptracker_premium_monthly";
    public static final String SKU_YEARLY  = "jptracker_premium_yearly";

    private static final String PREF_NAME = "jptracker_billing";
    private static final String KEY_PREMIUM = "is_premium";
    private static final String KEY_FIRST_LAUNCH = "first_launch_ms";
    private static final long TRIAL_DURATION_MS = 7L * 24 * 60 * 60 * 1000; // 7日間

    private final Context context;
    private BillingClient billingClient;
    private List<ProductDetails> productDetailsList = new ArrayList<>();
    private PremiumStatusListener listener;

    public interface PremiumStatusListener {
        void onPremiumStatusChanged(boolean isPremium);
    }

    public BillingManager(Context context) {
        this.context = context.getApplicationContext();
    }

    public void setListener(PremiumStatusListener listener) {
        this.listener = listener;
    }

    /** Billing接続を開始 */
    public void startConnection() {
        billingClient = BillingClient.newBuilder(context)
                .setListener(this)
                .enablePendingPurchases()
                .build();

        billingClient.startConnection(new BillingClientStateListener() {
            @Override
            public void onBillingSetupFinished(BillingResult result) {
                if (result.getResponseCode() == BillingClient.BillingResponseCode.OK) {
                    Log.d(TAG, "Billing connected");
                    queryProducts();
                    queryExistingPurchases();
                } else {
                    Log.w(TAG, "Billing setup failed: " + result.getDebugMessage());
                }
            }

            @Override
            public void onBillingServiceDisconnected() {
                Log.w(TAG, "Billing disconnected");
            }
        });
    }

    /** サブスクリプション商品情報を取得 */
    private void queryProducts() {
        List<QueryProductDetailsParams.Product> products = new ArrayList<>();
        products.add(QueryProductDetailsParams.Product.newBuilder()
                .setProductId(SKU_MONTHLY)
                .setProductType(BillingClient.ProductType.SUBS)
                .build());
        products.add(QueryProductDetailsParams.Product.newBuilder()
                .setProductId(SKU_YEARLY)
                .setProductType(BillingClient.ProductType.SUBS)
                .build());

        billingClient.queryProductDetailsAsync(
                QueryProductDetailsParams.newBuilder().setProductList(products).build(),
                (result, details) -> {
                    if (result.getResponseCode() == BillingClient.BillingResponseCode.OK && details != null) {
                        productDetailsList.clear();
                        productDetailsList.addAll(details);
                        Log.d(TAG, "Products loaded: " + details.size());
                    }
                });
    }

    /** 既存の有効な購入を確認 */
    private void queryExistingPurchases() {
        billingClient.queryPurchasesAsync(
                QueryPurchasesParams.newBuilder()
                        .setProductType(BillingClient.ProductType.SUBS)
                        .build(),
                (result, purchases) -> {
                    boolean hasPremium = false;
                    if (result.getResponseCode() == BillingClient.BillingResponseCode.OK) {
                        for (Purchase purchase : purchases) {
                            if (purchase.getPurchaseState() == Purchase.PurchaseState.PURCHASED) {
                                hasPremium = true;
                                // 承認されていなければ承認する
                                if (!purchase.isAcknowledged()) {
                                    acknowledgePurchase(purchase);
                                }
                            }
                        }
                    }
                    setPremiumStatus(hasPremium);
                });
    }

    /** 購入フローを起動 */
    public void launchPurchaseFlow(Activity activity, boolean yearly) {
        if (productDetailsList.isEmpty()) {
            Log.w(TAG, "Products not loaded yet");
            android.widget.Toast.makeText(activity,
                    "課金情報を読み込み中…少し待ってからもう一度お試しください",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }

        String targetSku = yearly ? SKU_YEARLY : SKU_MONTHLY;
        ProductDetails target = null;
        for (ProductDetails pd : productDetailsList) {
            if (pd.getProductId().equals(targetSku)) {
                target = pd;
                break;
            }
        }

        if (target == null) {
            Log.w(TAG, "Product not found: " + targetSku);
            return;
        }

        // サブスクリプションのオファーを取得
        List<ProductDetails.SubscriptionOfferDetails> offers =
                target.getSubscriptionOfferDetails();
        if (offers == null || offers.isEmpty()) {
            Log.w(TAG, "No offers for: " + targetSku);
            return;
        }

        BillingFlowParams params = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(List.of(
                        BillingFlowParams.ProductDetailsParams.newBuilder()
                                .setProductDetails(target)
                                .setOfferToken(offers.get(0).getOfferToken())
                                .build()))
                .build();

        billingClient.launchBillingFlow(activity, params);
    }

    @Override
    public void onPurchasesUpdated(BillingResult result, List<Purchase> purchases) {
        if (result.getResponseCode() == BillingClient.BillingResponseCode.OK && purchases != null) {
            for (Purchase purchase : purchases) {
                if (purchase.getPurchaseState() == Purchase.PurchaseState.PURCHASED) {
                    acknowledgePurchase(purchase);
                    setPremiumStatus(true);
                }
            }
        } else if (result.getResponseCode() == BillingClient.BillingResponseCode.USER_CANCELED) {
            Log.d(TAG, "Purchase cancelled by user");
        } else {
            Log.w(TAG, "Purchase error: " + result.getDebugMessage());
        }
    }

    private void acknowledgePurchase(Purchase purchase) {
        if (purchase.isAcknowledged()) return;
        AcknowledgePurchaseParams params = AcknowledgePurchaseParams.newBuilder()
                .setPurchaseToken(purchase.getPurchaseToken())
                .build();
        billingClient.acknowledgePurchase(params, result ->
                Log.d(TAG, "Acknowledge result: " + result.getResponseCode()));
    }

    /** プレミアムステータスをローカルに保存 */
    private void setPremiumStatus(boolean isPremium) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        prefs.edit().putBoolean(KEY_PREMIUM, isPremium).apply();
        Log.d(TAG, "Premium status: " + isPremium);
        if (listener != null) {
            listener.onPremiumStatusChanged(isPremium);
        }
    }

    /** プレミアムかどうか（工房版は常にtrue / トライアル中もtrue / 一般版はローカルキャッシュ） */
    public static boolean isPremium(Context context) {
        if (BuildConfig.IS_KOUBOU) return true;  // 御鷺優姫工房版 = フル機能
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        if (prefs.getBoolean(KEY_PREMIUM, false)) return true;  // 課金済み
        return isTrialActive(context);  // 7日間お試し
    }

    /** 初回起動日を記録し、トライアル期間中かを判定 */
    public static boolean isTrialActive(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        long firstLaunch = prefs.getLong(KEY_FIRST_LAUNCH, 0);
        if (firstLaunch == 0) {
            // 初回起動 → 記録
            firstLaunch = System.currentTimeMillis();
            prefs.edit().putLong(KEY_FIRST_LAUNCH, firstLaunch).apply();
        }
        return (System.currentTimeMillis() - firstLaunch) < TRIAL_DURATION_MS;
    }

    /** トライアル残り日数（0以下=期限切れ） */
    public static int getTrialDaysRemaining(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        long firstLaunch = prefs.getLong(KEY_FIRST_LAUNCH, 0);
        if (firstLaunch == 0) return 7;
        long elapsed = System.currentTimeMillis() - firstLaunch;
        long remaining = TRIAL_DURATION_MS - elapsed;
        return (int) Math.ceil(remaining / (double) (24 * 60 * 60 * 1000));
    }

    /** 月額の表示価格を取得 */
    public String getMonthlyPrice() {
        for (ProductDetails pd : productDetailsList) {
            if (pd.getProductId().equals(SKU_MONTHLY)) {
                List<ProductDetails.SubscriptionOfferDetails> offers = pd.getSubscriptionOfferDetails();
                if (offers != null && !offers.isEmpty()) {
                    List<ProductDetails.PricingPhase> phases = offers.get(0).getPricingPhases().getPricingPhaseList();
                    if (!phases.isEmpty()) return phases.get(phases.size() - 1).getFormattedPrice();
                }
            }
        }
        return "¥600/月";
    }

    /** 年額の表示価格を取得 */
    public String getYearlyPrice() {
        for (ProductDetails pd : productDetailsList) {
            if (pd.getProductId().equals(SKU_YEARLY)) {
                List<ProductDetails.SubscriptionOfferDetails> offers = pd.getSubscriptionOfferDetails();
                if (offers != null && !offers.isEmpty()) {
                    List<ProductDetails.PricingPhase> phases = offers.get(0).getPricingPhases().getPricingPhaseList();
                    if (!phases.isEmpty()) return phases.get(phases.size() - 1).getFormattedPrice();
                }
            }
        }
        return "¥4,000/年";
    }

    public void destroy() {
        if (billingClient != null) {
            billingClient.endConnection();
        }
    }
}
