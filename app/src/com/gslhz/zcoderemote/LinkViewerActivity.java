package com.gslhz.zcoderemote;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 应用内浏览器：页面通过 window.open / target=_blank 打开的外链在这里展示，
 * 不再跳出应用。顶栏提供返回、在系统浏览器打开、复制链接。
 */
public class LinkViewerActivity extends Activity {
    static final String EXTRA_URL = "url";

    private WebView webView;
    private TextView urlView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String url = getIntent().getStringExtra(EXTRA_URL);
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
            finish();
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getColor(R.color.window_bg));

        // 顶栏：返回 | 地址 | 浏览器打开 | 复制
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(10);
        bar.setPadding(pad, pad, pad, pad);

        bar.addView(barButton("‹ 返回", v -> finish()));

        urlView = new TextView(this);
        urlView.setTextSize(12);
        urlView.setTextColor(getColor(R.color.text_secondary));
        urlView.setSingleLine(true);
        urlView.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams urlParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        urlParams.setMargins(dp(10), 0, dp(10), 0);
        bar.addView(urlView, urlParams);

        bar.addView(barButton("浏览器打开", v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(urlForBrowser())));
            } catch (ActivityNotFoundException e) {
                Toast.makeText(this, R.string.no_app_for_link, Toast.LENGTH_SHORT).show();
            }
        }));
        bar.addView(barButton("复制", v -> {
            ClipboardManager manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager != null) {
                manager.setPrimaryClip(ClipData.newPlainText("zcode-link", urlForBrowser()));
                Toast.makeText(this, R.string.feedback_copied, Toast.LENGTH_SHORT).show();
            }
        }));

        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        webView = new WebView(this);
        android.webkit.WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMixedContentMode(android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
                // 应用内只放行 http/https，其他协议交给系统
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (ActivityNotFoundException ignored) {
                }
                return true;
            }
        });
        webView.loadUrl(url);
        root.addView(webView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        urlView.setText(url);
    }

    private String urlForBrowser() {
        String url = webView == null ? null : webView.getUrl();
        return url != null ? url : getIntent().getStringExtra(EXTRA_URL);
    }

    private TextView barButton(String label, View.OnClickListener listener) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(13);
        view.setTextColor(Color.WHITE);
        view.setPadding(dp(10), dp(6), dp(10), dp(6));
        view.setOnClickListener(listener);
        return view;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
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
            setContentView(new View(this));
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    /** 便捷入口：任何页面打开外链都走这里。 */
    static void start(Context context, String url) {
        context.startActivity(new Intent(context, LinkViewerActivity.class).putExtra(EXTRA_URL, url));
    }
}
