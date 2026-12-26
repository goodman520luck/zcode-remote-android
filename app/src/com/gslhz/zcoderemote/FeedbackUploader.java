package com.gslhz.zcoderemote;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * 反馈发送器：先留档本地，再局域网 POST 到电脑上的接收服务（scripts/serve_apk.py）。
 * 全程不需要登录任何账号；发送失败时留档保留，之后 flushPending 自动补发。
 */
final class FeedbackUploader {
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int READ_TIMEOUT_MS = 5000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private FeedbackUploader() {
    }

    /** 留档并异步发送；callback 在主线程回调（true = 已送达电脑）。 */
    static void submit(Context context, String payload, Consumer<Boolean> callback) {
        File archive = LocalLogs.writeFile(context, LocalLogs.DIR_FEEDBACK, payload);
        postAsync(context, payload, ok -> {
            if (ok && archive != null) {
                LocalLogs.moveToUploaded(archive);
            }
            MAIN.post(() -> callback.accept(ok));
        });
    }

    /** 补发留档里还没送达的反馈（App 启动时静默调用）。 */
    static void flushPending(Context context) {
        for (File file : LocalLogs.list(context, LocalLogs.DIR_FEEDBACK)) {
            if (file.isDirectory()) {
                continue;
            }
            String content = LocalLogs.read(file);
            if (content.isEmpty()) {
                continue;
            }
            postAsync(context, content, ok -> {
                if (ok) {
                    LocalLogs.moveToUploaded(file);
                }
            });
        }
    }

    private static void postAsync(Context context, String payload, Consumer<Boolean> callback) {
        Thread thread = new Thread(() -> callback.accept(postOnce(context, payload)), "zcoderemote-feedback");
        thread.setDaemon(true);
        thread.start();
    }

    private static boolean postOnce(Context context, String payload) {
        String uploadUrl = FeedbackConfig.UPLOAD_URL;
        if (uploadUrl == null || uploadUrl.isEmpty()) {
            return false;
        }
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(uploadUrl).openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
            connection.setDoOutput(true);
            byte[] body = payload.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
            return connection.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}
