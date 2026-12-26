package com.gslhz.zcoderemote;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.JavascriptInterface;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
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
    }

    private static final int MAX_CONCURRENT = 2;
    private static final long MAX_BYTES = 1024L * 1024L * 1024L; // 单个文件最多 1GB
    private static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9-]{8,80}");

    private static final class Session {
        File temp;
        FileOutputStream out;
        String name;
        long bytes;
    }

    private final Context context;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Session> sessions = new HashMap<>();

    BlobBridge(Context context, Host host) {
        this.context = context.getApplicationContext();
        this.host = host;
    }

    /** 开始一个传输会话；并发太多或 id 不合规就拒绝。 */
    @JavascriptInterface
    public synchronized boolean begin(String id, String fileName) {
        if (id == null || !ID_PATTERN.matcher(id).matches() || sessions.size() >= MAX_CONCURRENT) {
            return false;
        }
        if (sessions.containsKey(id)) {
            return false;
        }
        try {
            Session session = new Session();
            session.temp = File.createTempFile("blob-", ".part", context.getCacheDir());
            session.out = new FileOutputStream(session.temp);
            session.name = fileName == null ? "" : fileName;
            sessions.put(id, session);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @JavascriptInterface
    public synchronized void chunk(String id, String base64) {
        Session session = sessions.get(id);
        if (session == null || base64 == null) {
            return;
        }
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
        try {
            session.out.close();
        } catch (IOException ignored) {
            // 丢弃中的会话，关闭失败无所谓
        }
        session.temp.delete();
    }
}
