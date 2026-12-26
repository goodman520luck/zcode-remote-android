package com.gslhz.zcoderemote;

import android.content.Context;
import android.os.Build;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 全局崩溃记录：未捕获异常写入应用私有目录（最多 10 份）后链回系统默认处理。
 * 不做任何自动上传——上报由用户通过「反馈」对话框主动进行，内容先经脱敏
 * （页面地址里的 sid/mid/hash 是设备凭据，不能离开手机）。
 */
public final class CrashReporter implements Thread.UncaughtExceptionHandler {
    private static final int MAX_REPORT_CHARS = 64 * 1024;
    private static volatile String lastPageUrl = "";

    private final Context context;
    private final Thread.UncaughtExceptionHandler previous;

    private CrashReporter(Context context, Thread.UncaughtExceptionHandler previous) {
        this.context = context;
        this.previous = previous;
    }

    public static void install(Context context) {
        Thread.UncaughtExceptionHandler current = Thread.getDefaultUncaughtExceptionHandler();
        if (!(current instanceof CrashReporter)) {
            Thread.setDefaultUncaughtExceptionHandler(new CrashReporter(context.getApplicationContext(), current));
        }
    }

    /** 主页面随时记录当前地址，崩溃时写入报告（写盘前统一脱敏）。 */
    public static void setLastPageUrl(String url) {
        lastPageUrl = url == null ? "" : url;
    }

    static String lastPageUrl() {
        return lastPageUrl;
    }

    @Override
    public void uncaughtException(Thread thread, Throwable throwable) {
        try {
            LocalLogs.write(context, LocalLogs.DIR_CRASH, buildReport(thread, throwable));
        } catch (Throwable ignored) {
            // 处理崩溃的过程本身不能再崩
        }
        if (previous != null) {
            previous.uncaughtException(thread, throwable);
        }
    }

    private static String buildReport(Thread thread, Throwable throwable) {
        StringWriter stack = new StringWriter();
        throwable.printStackTrace(new PrintWriter(stack));
        StringBuilder sb = new StringBuilder();
        sb.append("时间: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        sb.append("应用: ZCode 远程\n");
        sb.append("线程: ").append(thread.getName()).append('\n');
        sb.append("机型: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        String page = EnvInfo.scrubUrl(lastPageUrl);
        if (!page.isEmpty()) {
            sb.append("页面: ").append(page).append('\n');
        }
        sb.append('\n').append(stack);
        if (sb.length() > MAX_REPORT_CHARS) {
            sb.setLength(MAX_REPORT_CHARS);
            sb.append("\n…(截断)");
        }
        return sb.toString();
    }
}
