package com.gslhz.zcoderemote;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import java.util.regex.Pattern;

/** 应用设置：连接链接、首次启动标记、设置页提出的重载请求。 */
final class AppPreferences {
    private static final String FILE_NAME = "zcode_remote";
    private static final String KEY_CONNECT_URL = "connect_url";
    private static final String KEY_ONBOARDED = "onboarded";
    private static final String KEY_RELOAD_REQUESTED = "reload_requested";
    private static final String KEY_CLEAR_CACHE_REQUESTED = "clear_cache_requested";

    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:");

    private final SharedPreferences prefs;

    private AppPreferences(Context context) {
        prefs = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE);
    }

    static AppPreferences get(Context context) {
        return new AppPreferences(context.getApplicationContext());
    }

    /** 当前使用的连接链接；没改过就是打包时内置的默认值。 */
    String getConnectUrl() {
        return prefs.getString(KEY_CONNECT_URL, DefaultLink.URL);
    }

    void setConnectUrl(String url) {
        prefs.edit().putString(KEY_CONNECT_URL, url).apply();
    }

    void resetConnectUrl() {
        prefs.edit().remove(KEY_CONNECT_URL).apply();
    }

    boolean isOnboarded() {
        return prefs.getBoolean(KEY_ONBOARDED, false);
    }

    void setOnboarded() {
        prefs.edit().putBoolean(KEY_ONBOARDED, true).apply();
    }

    /** 设置页改了东西就置位，主页面回到前台时消费一次。 */
    void requestReload() {
        prefs.edit().putBoolean(KEY_RELOAD_REQUESTED, true).apply();
    }

    boolean consumeReloadRequest() {
        return consumeFlag(KEY_RELOAD_REQUESTED);
    }

    /** 清缓存要拿着 WebView 实例做，设置页没有，只能记下来交给主页面。 */
    void requestClearCache() {
        prefs.edit().putBoolean(KEY_CLEAR_CACHE_REQUESTED, true).apply();
    }

    boolean consumeClearCacheRequest() {
        return consumeFlag(KEY_CLEAR_CACHE_REQUESTED);
    }

    private boolean consumeFlag(String key) {
        if (!prefs.getBoolean(key, false)) {
            return false;
        }
        prefs.edit().putBoolean(key, false).apply();
        return true;
    }

    /**
     * 规整用户输入的连接链接，不合法返回 null。
     * 省略协议头的按 https 补上；只接受 https（清单里关了明文流量）。
     */
    static String normalizeConnectUrl(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        if (!SCHEME.matcher(text).find()) {
            text = "https://" + text;
        }
        Uri uri = Uri.parse(text);
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || !"https".equalsIgnoreCase(scheme) || host == null || host.isEmpty()) {
            return null;
        }
        return uri.toString();
    }
}
