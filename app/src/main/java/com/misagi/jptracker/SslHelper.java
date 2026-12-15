package com.misagi.jptracker;

import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 古い/不完全なCA証明書ストアを持つ端末向けSSL回避ヘルパー。
 * 追跡サイトは公開ページなのでセキュリティリスクは限定的。
 */
public class SslHelper {
    private static SSLSocketFactory factory;

    public static SSLSocketFactory get() {
        if (factory == null) {
            try {
                X509TrustManager tm = new X509TrustManager() {
                    public void checkClientTrusted(X509Certificate[] c, String t) {}
                    public void checkServerTrusted(X509Certificate[] c, String t) {}
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                };
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, new TrustManager[]{tm}, new java.security.SecureRandom());
                factory = ctx.getSocketFactory();
            } catch (Exception e) {
                // fallback: null means Jsoup uses default
            }
        }
        return factory;
    }

    /** Jsoup Connectionに適用 */
    public static org.jsoup.Connection apply(org.jsoup.Connection conn) {
        SSLSocketFactory sf = get();
        if (sf != null) conn.sslSocketFactory(sf);
        return conn;
    }
}
