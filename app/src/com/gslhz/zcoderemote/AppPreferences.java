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
    private static final String KEY_NOTIFICATIONS_ENABLED = "notifications_enabled";
    private static final String KEY_NOTIFY_APPROVAL = "notify_approval";
    private static final String KEY_NOTIFY_COMPLETED = "notify_completed";
    private static final String KEY_NOTIFY_FAILED = "notify_failed";
    private static final String KEY_KEEP_ALIVE_ENABLED = "keep_alive_enabled";
    private static final String KEY_PERMISSION_ASKED = "notification_permission_asked";
    private static final String KEY_SHOW_FEEDBACK_BUTTON = "show_feedback_button";
    private static final String KEY_LAST_SEEN_CRASHES = "last_seen_crash_count";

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

    // ----- 通知与保活 -----

    boolean notificationsEnabled() {
        return prefs.getBoolean(KEY_NOTIFICATIONS_ENABLED, true);
    }

    void setNotificationsEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_NOTIFICATIONS_ENABLED, enabled).apply();
    }

    /** 审批与提问提醒，默认开（这是远控最需要及时知道的事）。 */
    boolean notifyApproval() {
        return prefs.getBoolean(KEY_NOTIFY_APPROVAL, true);
    }

    void setNotifyApproval(boolean enabled) {
        prefs.edit().putBoolean(KEY_NOTIFY_APPROVAL, enabled).apply();
    }

    /** 完成通知默认关：长任务多的话会很吵。 */
    boolean notifyCompleted() {
        return prefs.getBoolean(KEY_NOTIFY_COMPLETED, false);
    }

    void setNotifyCompleted(boolean enabled) {
        prefs.edit().putBoolean(KEY_NOTIFY_COMPLETED, enabled).apply();
    }

    boolean notifyFailed() {
        return prefs.getBoolean(KEY_NOTIFY_FAILED, false);
    }

    void setNotifyFailed(boolean enabled) {
        prefs.edit().putBoolean(KEY_NOTIFY_FAILED, enabled).apply();
    }

    /**
     * 后台保活：开启时切后台不暂停页面（WebSocket 继续收事件）+ 前台服务护住进程。
     * 关闭则回到 v1.0 行为（省电，但后台收不到通知）。
     */
    boolean keepAliveEnabled() {
        return prefs.getBoolean(KEY_KEEP_ALIVE_ENABLED, true);
    }

    void setKeepAliveEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_KEEP_ALIVE_ENABLED, enabled).apply();
    }

    boolean notificationPermissionAsked() {
        return prefs.getBoolean(KEY_PERMISSION_ASKED, false);
    }

    void setNotificationPermissionAsked() {
        prefs.edit().putBoolean(KEY_PERMISSION_ASKED, true).apply();
    }

    // ----- 反馈与崩溃（v1.1.1） -----

    /** 页面右下角的反馈小圆钮，默认开。 */
    boolean showFeedbackButton() {
        return prefs.getBoolean(KEY_SHOW_FEEDBACK_BUTTON, true);
    }

    void setShowFeedbackButton(boolean enabled) {
        prefs.edit().putBoolean(KEY_SHOW_FEEDBACK_BUTTON, enabled).apply();
    }

    /** 已提醒过的崩溃记录数：新增才提示，避免每次启动都打扰。 */
    int lastSeenCrashCount() {
        return prefs.getInt(KEY_LAST_SEEN_CRASHES, 0);
    }

    void setLastSeenCrashCount(int count) {
        prefs.edit().putInt(KEY_LAST_SEEN_CRASHES, count).apply();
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
