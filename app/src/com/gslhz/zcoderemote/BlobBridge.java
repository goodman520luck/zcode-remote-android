package com.gslhz.zcoderemote;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.webkit.JavascriptInterface;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 接收网页注入脚本分块传来的 blob 文件（见 {@link BridgeJs}）。
 * Android WebView 的 DownloadListener 只能拿到 blob: 地址、拿不到内容，所以要绕这一道。
 *
 * 方法由 WebView 的 JavaBridge 线程调用，不是主线程。
 */
final class BlobBridge {
    interface Host {
        void onBlobSaved(String fileName, String location);

        void onBlobFailed(String fileName);

        /** 页面请求打开新窗口（外链）。 */
        void onOpenWindow(String url);
    }

    private static final int MAX_CONCURRENT = 2;
    private static final long MAX_BYTES = 1024L * 1024L * 1024L; // 单个文件最多 1GB
    /** 会话超过这个时间没有新数据就视为被页面遗弃（跳转、重载、渲染进程崩溃），回收掉。 */
    private static final long SESSION_IDLE_LIMIT_MS = 5 * 60_000L;
    private static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9-]{8,80}");

    private static final class Session {
        File temp;
        FileOutputStream out;
        String name;
        long bytes;
        long lastTouch;
    }

    private final Context context;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Session> sessions = new HashMap<>();
    private String bridgeToken;

    BlobBridge(Context context, Host host) {
        this.context = context.getApplicationContext();
        this.host = host;
    }

    /** 每次向受信页面注入脚本前换一个新 token；桥只接受持最新 token 的调用，别的页面/iframe 拿不到。 */
    synchronized String newToken() {
        bridgeToken = UUID.randomUUID().toString().replace("-", "");
        return bridgeToken;
    }

    /** 开始一个传输会话；token 不对、id 不合规或并发已满就拒绝。 */
    @JavascriptInterface
    public synchronized boolean begin(String token, String id, String fileName) {
        if (token == null || !token.equals(bridgeToken)) {
            return false;
        }
        if (id == null || !ID_PATTERN.matcher(id).matches() || sessions.containsKey(id)) {
            return false;
        }
        reclaimStale();
        if (sessions.size() >= MAX_CONCURRENT) {
            String name = DownloadSaver.displayName(fileName, null);
            main.post(() -> host.onBlobFailed(name));
            return false;
        }
        try {
            Session session = new Session();
            session.temp = File.createTempFile("blob-", ".part", context.getCacheDir());
            session.out = new FileOutputStream(session.temp);
            session.name = fileName == null ? "" : fileName;
            session.lastTouch = SystemClock.elapsedRealtime();
            sessions.put(id, session);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** 回收被页面遗弃的会话，释放文件句柄和临时文件，给新传输腾出并发额度。 */
    private void reclaimStale() {
        long now = SystemClock.elapsedRealtime();
        for (Iterator<Map.Entry<String, Session>> it = sessions.entrySet().iterator(); it.hasNext(); ) {
            Session session = it.next().getValue();
            if (now - session.lastTouch > SESSION_IDLE_LIMIT_MS) {
                it.remove();
                dispose(session);
            }
        }
    }

    @JavascriptInterface
    public synchronized void chunk(String id, String base64) {
        Session session = sessions.get(id);
        if (session == null || base64 == null) {
            return;
        }
        session.lastTouch = SystemClock.elapsedRealtime();
        try {
            byte[] data = Base64.decode(base64, Base64.DEFAULT);
            if (session.bytes + data.length > MAX_BYTES) {
                drop(id);
                return;
            }
            session.out.write(data);
            session.bytes += data.length;
        } catch (IllegalArgumentException | IOException e) {
            drop(id);
        }
    }

    @JavascriptInterface
    public synchronized void finish(String id, String mimeType) {
        Session session = sessions.remove(id);
        if (session == null) {
            return;
        }
        try {
            session.out.close();
        } catch (IOException ignored) {
            // 关闭失败也继续，后面的读取会暴露问题
        }
        final String fileName = DownloadSaver.displayName(session.name, mimeType);
        try {
            InputStream input = new FileInputStream(session.temp);
            try {
                final String location = DownloadSaver.saveStream(context, input, fileName, mimeType);
                main.post(() -> host.onBlobSaved(fileName, location));
            } finally {
                input.close();
            }
        } catch (IOException | RuntimeException e) {
            main.post(() -> host.onBlobFailed(fileName));
        } finally {
            session.temp.delete();
        }
    }

    @JavascriptInterface
    public synchronized void abort(String id) {
        drop(id);
    }

    private void drop(String id) {
        Session session = sessions.remove(id);
        if (session == null) {
            return;
        }
        dispose(session);
    }

    private void dispose(Session session) {
        try {
            session.out.close();
        } catch (IOException ignored) {
            // 丢弃中的会话，关闭失败无所谓
        }
        session.temp.delete();
    }

    /** 页面通过 LinkHookJs 请求打开新窗口；token 校验同下载桥。 */
    @JavascriptInterface
    public synchronized void onOpenWindow(String token, String url) {
        if (bridgeToken == null || !bridgeToken.equals(token) || url == null || url.isEmpty()) {
            return;
        }
        main.post(() -> host.onOpenWindow(url));
    }
}
