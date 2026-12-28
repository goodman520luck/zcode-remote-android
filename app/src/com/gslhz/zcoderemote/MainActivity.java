package com.gslhz.zcoderemote;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 应用主界面：一个全屏 WebView，打开 ZCode 官方的网页远程控制。
 *
 * 壳只负责官方网页在 WebView 里做不了的事：登录态保持、新窗口转交系统浏览器、
 * 选文件上传、下载落地、返回键、加载失败重试。
 */
public class MainActivity extends Activity implements BlobBridge.Host {
    private static final int REQ_PICK_FILE_SINGLE = 1001;
    private static final int REQ_PICK_FILE_MULTI = 1002;
    private static final long POPUP_RELEASE_DELAY_MS = 1000;
    private static final long POPUP_IDLE_LIMIT_MS = 60_000;

    /** 官方远控页和它的登录页所在的域；只有这些域的页面会被注入下载桥接脚本。 */
    private static final String[] TRUSTED_DOMAINS = {"z.ai", "bigmodel.cn"};

    /** 允许交给系统浏览器或外部应用的协议；file:、content:、javascript: 等一律不放行。 */
    private static final Set<String> EXTERNAL_SCHEMES = new HashSet<>(Arrays.asList(
            "http", "https", "mailto", "tel", "sms", "smsto", "mms", "geo", "market"));

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<WebView> popups = new HashSet<>();

    private AppPreferences prefs;
    private FrameLayout root;
    private WebView webView;
    private BlobBridge blobBridge;
    private NotifyHelper notifyHelper;
    private EventParser eventParser;
    private EventBridge eventBridge;
    private String activeConnectUrl;
    private View errorView;
    private TextView errorDetail;
    private View feedbackButton;
    private boolean mainFrameFailed;
    private boolean homeLoaded;
    private boolean resumed;
    private ValueCallback<Uri[]> pendingFileCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashReporter.install(this);
        prefs = AppPreferences.get(this);
        notifyHelper = new NotifyHelper(this);

        root = new FrameLayout(this);
        setContentView(root);
        errorView = buildErrorView();
        root.addView(errorView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        createWebView();
        feedbackButton = buildFeedbackButton();
        root.addView(feedbackButton);

        // 上次异常退出的记录有新增才提醒一次，不反复打扰
        int crashCount = LocalLogs.count(this, LocalLogs.DIR_CRASH);
        if (crashCount > 0 && crashCount != prefs.lastSeenCrashCount()) {
            Toast.makeText(this, getString(R.string.crash_detected_toast, crashCount), Toast.LENGTH_LONG).show();
            prefs.setLastSeenCrashCount(crashCount);
        }
        // 补发之前没送达电脑的反馈（静默）
        FeedbackUploader.flushPending(this);

        if (!prefs.isOnboarded()) {
            // 首次启动：页面在后台先加载着，把“连接电脑”说明页摆到前面
            prefs.setOnboarded();
            startActivity(new Intent(this, SettingsActivity.class)
                    .putExtra(SettingsActivity.EXTRA_ONBOARDING, true));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        notifyHelper.setAppForeground(true);
        if (feedbackButton != null) {
            feedbackButton.setVisibility(prefs.showFeedbackButton() ? View.VISIBLE : View.GONE);
        }
        // 前台时顺手把保活服务校准到设置状态（开着则补启，关了则停掉）
        if (prefs.keepAliveEnabled()) {
            KeepAliveService.start(this);
        } else {
            KeepAliveService.stop(this);
        }
        if (webView == null) {
            return;
        }
        webView.onResume();
        boolean needLoad = !homeLoaded;
        // 从设置页回来：清了缓存或改了链接，就重新连
        if (prefs.consumeClearCacheRequest()) {
            webView.clearCache(true);
            needLoad = true;
        }
        if (prefs.consumeReloadRequest()) {
            needLoad = true;
        }
        if (needLoad) {
            loadHome();
        }
        if (prefs.notificationsEnabled()) {
            NotifyHelper.ensurePermission(this);
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        notifyHelper.setAppForeground(false);
        // 保活开启时页面在后台保持活跃（WebSocket 继续收审批/完成事件并推通知）；
        // 关闭保活则暂停页面省电，行为与 v1.0 一致
        if (webView != null && !prefs.keepAliveEnabled()) {
            webView.onPause();
        }
        // 尽快把 Cookie 落盘，进程被杀时不丢登录态
        CookieManager.getInstance().flush();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        if (eventBridge != null) {
            eventBridge.stop();
        }
        // 任务还在但 Activity 被单独销毁时（服务空转、WebView 已死），主动收掉保活
        if (isFinishing()) {
            KeepAliveService.stop(this);
        }
        for (WebView popup : popups) {
            destroyQuietly(popup);
        }
        popups.clear();
        if (webView != null) {
            root.removeView(webView);
        }
        destroyQuietly(webView);
        webView = null;
        super.onDestroy();
    }

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    private void createWebView() {
        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        // 页面用 window.open 打开外链；开了多窗口才会走 onCreateWindow，由我们转交系统浏览器
        settings.setSupportMultipleWindows(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setUserAgentString(compatUserAgent(settings.getUserAgentString()));

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        // 登录要先跳到 chat.z.ai 再跳回来，第三方 Cookie 得放开
        cookies.setAcceptThirdPartyCookies(webView, true);

        webView.setWebViewClient(new ShellWebViewClient());
        webView.setWebChromeClient(new ShellChromeClient());
        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            // blob:/data: 的内容只有页面自己拿得到，交给注入脚本走 BlobBridge
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                return;
            }
            DownloadSaver.enqueue(this, url, userAgent, contentDisposition, mimeType);
        });
        webView.addJavascriptInterface(blobBridge = new BlobBridge(this, this), "ZCodeNative");
        // 事件镜像桥：解析器跨页面重建保留差分状态，桥本身随 WebView 重建
        if (eventParser == null) {
            eventParser = new EventParser(notifyHelper);
        } else {
            eventParser.reset();
        }
        if (eventBridge != null) {
            eventBridge.stop();
        }
        eventBridge = new EventBridge(eventParser);
        eventBridge.start();
        webView.addJavascriptInterface(eventBridge, "ZCodeEvents");

        // 垫在失败提示层下面
        root.addView(webView, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void loadHome() {
        hideError();
        mainFrameFailed = false;
        homeLoaded = true;
        String url = prefs.getConnectUrl();
        if (!url.equals(activeConnectUrl)) {
            // 换电脑：清差分基线，通知的设备键也跟着换
            activeConnectUrl = url;
            eventParser.reset();
            notifyHelper.setDeviceKey(url);
        }
        webView.loadUrl(url);
    }

    /** 向受信页面注入下载桥与事件镜像；脚本自带幂等标记，onPageStarted/onPageFinished 双点注入无害。 */
    private void injectPageScripts(WebView view) {
        // 两个 token 都只注入主框架，跨域 iframe 读不到；桥只认最新 token
        String blobToken = blobBridge.newToken();
        String eventToken = eventBridge.newToken();
        view.evaluateJavascript("window.__zcodeBridgeToken=" + BridgeJs.quote(blobToken) + ";\n"
                + "window.__zcodeEventToken=" + BridgeJs.quote(eventToken) + ";\n"
                + BridgeJs.BLOB_SAVER + "\n" + EventMirrorJs.MIRROR + "\n" + LinkHookJs.LINK_HOOK, null);
    }

    /** 渲染进程没了之后旧 WebView 不能再用：销毁、重建；何时重新加载由调用方决定。 */
    private void recreateWebView() {
        if (webView == null) {
            return;
        }
        // 挂起的文件选择回调属于旧 WebView，直接取消，避免回调用到已销毁的对象上
        if (pendingFileCallback != null) {
            pendingFileCallback.onReceiveValue(null);
            pendingFileCallback = null;
        }
        root.removeView(webView);
        destroyQuietly(webView);
        webView = null;
        createWebView();
    }

    // ----- 连接失败提示层 -----

    private View buildErrorView() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(getColor(R.color.window_bg));
        int padding = dp(28);
        box.setPadding(padding, padding, padding, padding);

        box.addView(label(R.string.error_title, 20, R.color.text_primary, 12), matchWidth());
        box.addView(label(R.string.error_hint, 14, R.color.text_secondary, 28), matchWidth());

        errorDetail = new TextView(this);
        errorDetail.setTextSize(13);
        errorDetail.setTextColor(getColor(R.color.text_secondary));
        errorDetail.setGravity(Gravity.CENTER);
        box.addView(errorDetail, matchWidth());

        Button retry = new Button(this);
        retry.setText(R.string.error_retry);
        retry.setOnClickListener(view -> loadHome());
        LinearLayout.LayoutParams retryParams = matchWidth();
        retryParams.topMargin = dp(28);
        box.addView(retry, retryParams);

        Button openSettings = new Button(this);
        openSettings.setText(R.string.error_open_settings);
        openSettings.setOnClickListener(view -> startActivity(new Intent(this, SettingsActivity.class)));
        LinearLayout.LayoutParams settingsParams = matchWidth();
        settingsParams.topMargin = dp(8);
        box.addView(openSettings, settingsParams);

        box.setVisibility(View.GONE);
        return box;
    }

    private TextView label(int textRes, float sizeSp, int colorRes, int bottomMarginDp) {
        TextView view = new TextView(this);
        view.setText(textRes);
        view.setTextSize(sizeSp);
        view.setTextColor(getColor(colorRes));
        view.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams params = matchWidth();
        params.bottomMargin = dp(bottomMarginDp);
        view.setLayoutParams(params);
        return view;
    }

    private LinearLayout.LayoutParams matchWidth() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void showError(CharSequence detail) {
        if (errorDetail != null) {
            errorDetail.setText(detail == null ? "" : detail);
        }
        errorView.setVisibility(View.VISIBLE);
    }

    private void hideError() {
        if (errorView != null) {
            errorView.setVisibility(View.GONE);
        }
    }

    // ----- WebViewClient -----

    private final class ShellWebViewClient extends WebViewClient {
        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            mainFrameFailed = false;
            CrashReporter.setLastPageUrl(url);
            // 尽早注入：页面自己的 WebSocket 可能马上建连。脚本幂等，重复注入无害
            if (isTrustedPage(url)) {
                injectPageScripts(view);
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (!request.isForMainFrame()) {
                return false;
            }
            Uri uri = request.getUrl();
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            switch (scheme) {
                case "http":
                case "https":
                case "about":
                case "blob":
                case "data":
                    return false; // 网页自己的跳转（含登录授权）留在 WebView 里
                case "intent":
                    openIntentFallback(uri);
                    return true;
                default:
                    openExternal(uri); // mailto: tel: 之类交给系统
                    return true;
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (mainFrameFailed) {
                return;
            }
            hideError();
            if (isTrustedPage(url)) {
                injectPageScripts(view);
            }
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (!request.isForMainFrame()) {
                return;
            }
            mainFrameFailed = true;
            showError(error.getDescription());
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            // 渲染进程崩溃或被系统回收后，这个 WebView 不能再用，只能销毁重建
            recreateWebView();
            if (resumed) {
                loadHome();
            } else {
                homeLoaded = false; // 在后台就不抢着加载，等回到前台（onResume 会补）
            }
            return true;
        }
    }

    private void openExternal(Uri uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!EXTERNAL_SCHEMES.contains(scheme)) {
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            // ActivityNotFound / SecurityException 等：提示即可，不能崩
            Toast.makeText(this, R.string.no_app_for_link, Toast.LENGTH_SHORT).show();
        }
    }

    /** intent:// 链接只认它的 browser_fallback_url，不去启动解析出来的任意 Intent。 */
    private void openIntentFallback(Uri uri) {
        try {
            Intent parsed = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME);
            String fallback = parsed.getStringExtra("browser_fallback_url");
            if (fallback != null && fallback.startsWith("https://")) {
                openExternal(Uri.parse(fallback));
            }
        } catch (Exception ignored) {
            // 解析不了就不动，页面不会有损失
        }
    }

    // ----- WebChromeClient -----

    private final class ShellChromeClient extends WebChromeClient {
        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
            WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
            WebView popup = new WebView(MainActivity.this);
            popup.setWebViewClient(new PopupClient(popup));
            popups.add(popup);
            // 页面迟迟不往新窗口里放地址的话，到点回收
            mainHandler.postDelayed(() -> releasePopup(popup), POPUP_IDLE_LIMIT_MS);
            transport.setWebView(popup);
            resultMsg.sendToTarget();
            return true;
        }

        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback,
                                         FileChooserParams fileChooserParams) {
            if (pendingFileCallback != null) {
                pendingFileCallback.onReceiveValue(null);
            }
            pendingFileCallback = filePathCallback;
            boolean multiple = fileChooserParams.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE;

            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("*/*");
            List<String> mimeTypes = new ArrayList<>();
            for (String type : fileChooserParams.getAcceptTypes()) {
                if (type != null && type.contains("/")) { // 只收 MIME 类型，扩展名写法（.png）忽略
                    mimeTypes.add(type);
                }
            }
            if (!mimeTypes.isEmpty()) {
                pick.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toArray(new String[0]));
            }
            if (multiple) {
                pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            try {
                startActivityForResult(Intent.createChooser(pick, getString(R.string.pick_file)),
                        multiple ? REQ_PICK_FILE_MULTI : REQ_PICK_FILE_SINGLE);
            } catch (ActivityNotFoundException e) {
                pendingFileCallback.onReceiveValue(null);
                pendingFileCallback = null;
                return false;
            }
            return true;
        }

        @Override
        public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
            callback.invoke(origin, false, false); // 远控用不到定位，直接拒绝免得卡住
        }

        @Override
        public void onPermissionRequest(PermissionRequest request) {
            request.deny(); // 远控页目前不申请摄像头/麦克风；需要时再按来源放开
        }

        // ----- JS 弹窗：WebView 默认不展示 confirm/alert（一律返回取消），
        // 页面里"点链接先 confirm 确认"的流程会因此静默失败，必须原生接管 -----

        @Override
        public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
            showJsDialog(url, message, null, false, result);
            return true;
        }

        @Override
        public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
            showJsDialog(url, message, null, true, result);
            return true;
        }

        @Override
        public boolean onJsPrompt(WebView view, String url, String message, String defaultValue,
                                  JsPromptResult result) {
            showJsPromptDialog(url, message, defaultValue, result);
            return true;
        }

        private void showJsDialog(String url, String message, String defaultValue,
                                  boolean withCancel, JsResult result) {
            AlertDialog.Builder builder = new AlertDialog.Builder(MainActivity.this)
                    .setTitle(hostOf(url))
                    .setMessage(message)
                    .setPositiveButton(R.string.action_confirm, (d, w) -> result.confirm())
                    .setOnCancelListener(d -> result.cancel());
            if (withCancel) {
                builder.setNegativeButton(R.string.action_cancel, (d, w) -> result.cancel());
            }
            builder.show();
        }

        private void showJsPromptDialog(String url, String message, String defaultValue, JsPromptResult result) {
            EditText input = new EditText(MainActivity.this);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            if (defaultValue != null) {
                input.setText(defaultValue);
            }
            new AlertDialog.Builder(MainActivity.this)
                    .setTitle(hostOf(url))
                    .setMessage(message)
                    .setView(input)
                    .setPositiveButton(R.string.action_confirm, (d, w) -> result.confirm(input.getText().toString()))
                    .setNegativeButton(R.string.action_cancel, (d, w) -> result.cancel())
                    .setOnCancelListener(d -> result.cancel())
                    .show();
        }

        private String hostOf(String url) {
            Uri uri = Uri.parse(url == null ? "" : url);
            return uri.getHost() != null ? uri.getHost() : "ZCode";
        }
    }

    /** 接住 window.open 产生的地址：外部链接交给系统浏览器，blob 下载交回主页面处理。 */
    private final class PopupClient extends WebViewClient {
        private final WebView popup;
        private boolean handled;

        PopupClient(WebView popup) {
            this.popup = popup;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return request.isForMainFrame() && intercept(request.getUrl());
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            if (url != null) {
                intercept(Uri.parse(url));
            }
        }

        private boolean intercept(Uri uri) {
            String url = uri.toString();
            if (handled || "about:blank".equals(url)) {
                return false;
            }
            handled = true;
            if ("intent".equals(uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT))) {
                openIntentFallback(uri);
            } else {
                // 统一路由：blob 交回主页面下载、http(s) 进应用内浏览器、其余交系统
                openLink(url);
            }
            releasePopup(popup);
            return true;
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            popups.remove(view);
            destroyQuietly(view);
            return true;
        }
    }

    private void releasePopup(WebView popup) {
        if (!popups.remove(popup)) {
            return; // 已经回收过
        }
        mainHandler.postDelayed(() -> destroyQuietly(popup), POPUP_RELEASE_DELAY_MS);
    }

    private static void destroyQuietly(WebView view) {
        if (view == null) {
            return;
        }
        try {
            view.stopLoading();
            view.destroy();
        } catch (RuntimeException ignored) {
            // 已经销毁过的 WebView 再销毁会抛，忽略
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_FILE_SINGLE && requestCode != REQ_PICK_FILE_MULTI) {
            return;
        }
        if (pendingFileCallback == null) {
            return;
        }
        Uri[] result = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int count = data.getClipData().getItemCount();
                result = new Uri[count];
                for (int i = 0; i < count; i++) {
                    result[i] = data.getClipData().getItemAt(i).getUri();
                }
            } else if (data.getData() != null) {
                result = new Uri[]{data.getData()};
            }
        }
        pendingFileCallback.onReceiveValue(result);
        pendingFileCallback = null;
    }

    // ----- 生命周期里的其余钩子 -----

    @Override
    public void onBackPressed() {
        if (webView == null) {
            super.onBackPressed();
            return;
        }
        if (webView.canGoBack()) {
            webView.goBack();
            return;
        }
        // 已经在首页：退到后台而不是退出，下次打开能接着用
        moveTaskToBack(true);
    }

    // ----- BlobBridge.Host -----

    @Override
    public void onBlobSaved(String fileName, String location) {
        Toast.makeText(this, getString(R.string.download_saved, location), Toast.LENGTH_LONG).show();
    }

    @Override
    public void onBlobFailed(String fileName) {
        Toast.makeText(this, getString(R.string.download_failed, fileName), Toast.LENGTH_LONG).show();
    }

    @Override
    public void onOpenWindow(String url) {
        openLink(url);
    }

    /** 页面请求打开新窗口时的统一路由：网页链接进应用内浏览器，blob 交给下载桥，其余交系统。 */
    private void openLink(String url) {
        if (url == null || url.isEmpty() || webView == null) {
            return;
        }
        if (url.startsWith("blob:") || url.startsWith("data:")) {
            webView.evaluateJavascript(
                    "window.ZCodeSaveBlob && window.ZCodeSaveBlob(" + BridgeJs.quote(url) + ", '');", null);
            return;
        }
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ("https".equals(scheme) || "http".equals(scheme)) {
            LinkViewerActivity.start(this, url);
        } else {
            openExternal(uri);
        }
    }

    // ----- 工具 -----

    /** 去掉 WebView 标记，让页面把自己当成普通 Chrome；部分登录页会拦嵌入式 WebView。 */
    static String compatUserAgent(String defaultUserAgent) {
        if (defaultUserAgent == null) {
            return null;
        }
        return defaultUserAgent.replace("; wv", "").replace(" Version/4.0", "");
    }

    static boolean isTrustedPage(String url) {
        if (url == null) {
            return false;
        }
        String host = Uri.parse(url).getHost();
        if (host == null) {
            return false;
        }
        String lower = host.toLowerCase(Locale.ROOT);
        for (String domain : TRUSTED_DOMAINS) {
            if (lower.equals(domain) || lower.endsWith("." + domain)) {
                return true;
            }
        }
        return false;
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    /** 右下角可拖动的「反馈」小圆钮：任意页面就地提交反馈与崩溃记录。 */
    private View buildFeedbackButton() {
        final TextView button = new TextView(this);
        button.setText(R.string.feedback_button);
        button.setTextSize(11);
        button.setTextColor(Color.WHITE);
        button.setGravity(Gravity.CENTER);
        button.setBackgroundResource(R.drawable.feedback_button_bg);
        int size = dp(44);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(size, size);
        params.gravity = Gravity.BOTTOM | Gravity.END;
        params.rightMargin = dp(16);
        params.bottomMargin = dp(140); // 避开底部输入条区域
        button.setLayoutParams(params);

        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        final float[] lastRaw = new float[2];
        final boolean[] dragged = {false};
        button.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    lastRaw[0] = event.getRawX();
                    lastRaw[1] = event.getRawY();
                    dragged[0] = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - lastRaw[0];
                    float dy = event.getRawY() - lastRaw[1];
                    if (dragged[0] || Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop) {
                        dragged[0] = true;
                        v.setX(clamp(v.getX() + dx, 0, Math.max(0, root.getWidth() - v.getWidth())));
                        v.setY(clamp(v.getY() + dy, 0, Math.max(0, root.getHeight() - v.getHeight())));
                    }
                    lastRaw[0] = event.getRawX();
                    lastRaw[1] = event.getRawY();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (!dragged[0]) {
                        v.performClick();
                    }
                    return true;
                default:
                    return true;
            }
        });
        button.setOnClickListener(v -> FeedbackDialog.show(MainActivity.this, CrashReporter.lastPageUrl()));
        return button;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
