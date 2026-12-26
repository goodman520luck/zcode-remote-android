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
import android.os.Bundle;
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
import android.widget.TextView;
import android.widget.Toast;

/** 连接设置：改电脑链接、清登录态、转到浏览器。首次启动时兼作引导页。 */
public class SettingsActivity extends Activity {
    static final String EXTRA_ONBOARDING = "onboarding";
    private static final String DOCS_URL = "https://zcode.z.ai/cn/docs/remote-control";

    private AppPreferences prefs;
    private EditText urlInput;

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

        column.addView(text(getString(R.string.about_text, versionName()), 13, R.color.text_secondary), gap(12));
        column.addView(button(R.string.about_docs, false, view -> openUrl(DOCS_URL)), gap(0));

        column.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(column);
        setContentView(scroll);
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
}
