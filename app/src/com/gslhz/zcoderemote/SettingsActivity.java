package com.gslhz.zcoderemote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.function.Consumer;

/** 连接设置：改电脑链接、清登录态、转到浏览器。首次启动时兼作引导页。 */
public class SettingsActivity extends Activity {
    static final String EXTRA_ONBOARDING = "onboarding";
    private static final String DOCS_URL = "https://zcode.z.ai/cn/docs/remote-control";

    private AppPreferences prefs;
    private EditText urlInput;
    private TextView batteryStatus;
    private TextView permissionStatus;
    private TextView logCounts;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = AppPreferences.get(this);
        boolean onboarding = getIntent().getBooleanExtra(EXTRA_ONBOARDING, false);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(20), dp(32), dp(20), dp(40));

        column.addView(text(onboarding ? R.string.onboarding_title : R.string.settings_title, 24, R.color.text_primary), gap(12));
        column.addView(text(onboarding ? R.string.onboarding_body : R.string.settings_body, 15, R.color.text_secondary), gap(24));
        column.addView(text(R.string.connect_url_label, 14, R.color.text_secondary), gap(6));

        urlInput = new EditText(this);
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        urlInput.setSingleLine(false);
        urlInput.setHorizontallyScrolling(false);
        urlInput.setMaxLines(4);
        urlInput.setGravity(Gravity.TOP | Gravity.START);
        urlInput.setText(prefs.getConnectUrl());
        column.addView(urlInput, gap(20));

        column.addView(button(onboarding ? R.string.action_start : R.string.action_save, true, view -> saveAndFinish()), gap(8));
        column.addView(button(R.string.action_reset, false, view -> resetToDefault()), gap(8));
        column.addView(button(R.string.action_open_browser, false, view -> openUrl(urlInput.getText().toString())), gap(8));
        column.addView(button(R.string.action_clear_data, false, view -> confirmClearData()), gap(32));

        column.addView(text(R.string.settings_section_events, 16, R.color.text_primary), gap(12));
        column.addView(switchRow(getString(R.string.settings_notifications), getString(R.string.settings_notifications_summary),
                prefs.notificationsEnabled(), checked -> {
                    prefs.setNotificationsEnabled(checked);
                    if (checked) {
                        NotifyHelper.ensurePermission(this);
                    }
                }), gap(4));
        permissionStatus = new TextView(this);
        permissionStatus.setTextSize(13);
        permissionStatus.setTextColor(getColor(R.color.accent));
        permissionStatus.setOnClickListener(view -> openNotificationSettings());
        column.addView(permissionStatus, gap(4));
        column.addView(switchRow(getString(R.string.settings_notify_approval), "",
                prefs.notifyApproval(), checked -> prefs.setNotifyApproval(checked)), gap(4));
        column.addView(switchRow(getString(R.string.settings_notify_completed), "",
                prefs.notifyCompleted(), checked -> prefs.setNotifyCompleted(checked)), gap(4));
        column.addView(switchRow(getString(R.string.settings_notify_failed), "",
                prefs.notifyFailed(), checked -> prefs.setNotifyFailed(checked)), gap(4));
        column.addView(switchRow(getString(R.string.settings_keep_alive), getString(R.string.settings_keep_alive_summary),
                prefs.keepAliveEnabled(), checked -> {
                    prefs.setKeepAliveEnabled(checked);
                    if (checked) {
                        KeepAliveService.start(this);
                    } else {
                        KeepAliveService.stop(this);
                    }
                }), gap(4));
        batteryStatus = new TextView(this);
        batteryStatus.setTextSize(14);
        batteryStatus.setTextColor(getColor(R.color.accent));
        batteryStatus.setOnClickListener(view -> requestBatteryWhitelist());
        column.addView(batteryStatus, gap(32));

        column.addView(text(R.string.settings_section_feedback, 16, R.color.text_primary), gap(12));
        column.addView(switchRow(getString(R.string.settings_feedback_toggle), getString(R.string.settings_feedback_toggle_summary),
                prefs.showFeedbackButton(), checked -> prefs.setShowFeedbackButton(checked)), gap(4));
        column.addView(button(R.string.settings_feedback_open, false, view -> FeedbackDialog.show(this, null)), gap(8));
        logCounts = new TextView(this);
        logCounts.setTextSize(13);
        logCounts.setTextColor(getColor(R.color.text_secondary));
        column.addView(logCounts, gap(32));

        column.addView(text(getString(R.string.about_text, versionName()), 13, R.color.text_secondary), gap(12));
        column.addView(button(R.string.about_docs, false, view -> openUrl(DOCS_URL)), gap(0));

        column.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(column);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshBatteryRow();
        refreshPermissionRow();
        if (logCounts != null) {
            logCounts.setText(getString(R.string.settings_log_counts,
                    LocalLogs.count(this, LocalLogs.DIR_CRASH), LocalLogs.count(this, LocalLogs.DIR_FEEDBACK)));
        }
    }

    private void saveAndFinish() {
        String url = AppPreferences.normalizeConnectUrl(urlInput.getText().toString());
        if (url == null) {
            urlInput.setError(getString(R.string.connect_url_invalid));
            return;
        }
        if (DefaultLink.URL.equals(url)) {
            prefs.resetConnectUrl(); // 和内置默认值一样，就保持“未修改”状态
        } else {
            prefs.setConnectUrl(url);
        }
        prefs.requestReload();
        Toast.makeText(this, R.string.saved_toast, Toast.LENGTH_SHORT).show();
        setResult(RESULT_OK);
        finish();
    }

    private void resetToDefault() {
        prefs.resetConnectUrl();
        urlInput.setText(DefaultLink.URL);
        prefs.requestReload();
        Toast.makeText(this, R.string.reset_toast, Toast.LENGTH_SHORT).show();
    }

    private void confirmClearData() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.clear_data_confirm_title)
                .setMessage(R.string.clear_data_confirm_body)
                .setPositiveButton(R.string.action_confirm, (dialog, which) -> clearLoginData())
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void clearLoginData() {
        WebStorage.getInstance().deleteAllData();
        CookieManager cookies = CookieManager.getInstance();
        cookies.removeAllCookies(null);
        cookies.flush();
        prefs.requestClearCache();
        prefs.requestReload();
        Toast.makeText(this, R.string.cleared_toast, Toast.LENGTH_SHORT).show();
    }

    private void openUrl(String raw) {
        String url = AppPreferences.normalizeConnectUrl(raw);
        if (url == null) {
            urlInput.setError(getString(R.string.connect_url_invalid));
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.no_app_for_link, Toast.LENGTH_SHORT).show();
        }
    }

    private String versionName() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return info.versionName == null ? "?" : info.versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    // ----- 程序化拼界面的小工具 -----

    private TextView text(CharSequence value, float sizeSp, int colorRes) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(getColor(colorRes));
        return view;
    }

    private TextView text(int textRes, float sizeSp, int colorRes) {
        return text(getText(textRes), sizeSp, colorRes);
    }

    private Button button(int textRes, boolean primary, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(textRes);
        button.setOnClickListener(listener);
        if (primary) {
            button.setBackgroundTintList(ColorStateList.valueOf(getColor(R.color.accent)));
            button.setTextColor(Color.BLACK);
        }
        return button;
    }

    private LinearLayout.LayoutParams gap(int bottomDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(bottomDp);
        return params;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    // ----- 通知与保活（v1.1） -----

    /** 开关行：左侧标题（+可选说明），右侧 Switch。改动即时生效。 */
    private LinearLayout switchRow(CharSequence title, CharSequence summary, boolean checked,
                                   Consumer<Boolean> onChange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int padding = dp(8);
        row.setPadding(0, padding, 0, padding);

        LinearLayout textColumn = new LinearLayout(this);
        textColumn.setOrientation(LinearLayout.VERTICAL);
        textColumn.addView(text(title, 16, R.color.text_primary));
        if (summary != null && summary.length() > 0) {
            textColumn.addView(text(summary, 13, R.color.text_secondary));
        }
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textParams.setMarginEnd(dp(12));
        row.addView(textColumn, textParams);

        Switch switchView = new Switch(this);
        switchView.setChecked(checked);
        switchView.setOnCheckedChangeListener((buttonView, isChecked) -> onChange.accept(isChecked));
        row.addView(switchView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private void refreshBatteryRow() {
        if (batteryStatus == null) {
            return;
        }
        PowerManager powerManager = getSystemService(PowerManager.class);
        boolean ignoring = powerManager != null && powerManager.isIgnoringBatteryOptimizations(getPackageName());
        batteryStatus.setText(ignoring ? R.string.settings_battery_on : R.string.settings_battery_off);
    }

    /** API 33+ 显示系统通知权限状态；被拒过一次后应用内不再弹窗，这里给出手动入口。 */
    private void refreshPermissionRow() {
        if (permissionStatus == null) {
            return;
        }
        if (Build.VERSION.SDK_INT < 33) {
            permissionStatus.setVisibility(android.view.View.GONE);
            return;
        }
        permissionStatus.setVisibility(android.view.View.VISIBLE);
        permissionStatus.setText(NotifyHelper.hasPermission(this)
                ? R.string.settings_permission_on : R.string.settings_permission_off);
    }

    private void openNotificationSettings() {
        Intent intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException ignored) {
        }
    }

    private void requestBatteryWhitelist() {
        Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + getPackageName()));
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            // 部分系统禁用该入口，退回应用详情页
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (ActivityNotFoundException ignored) {
                Toast.makeText(this, R.string.no_app_for_link, Toast.LENGTH_SHORT).show();
            }
        }
    }
}
