package com.gslhz.zcoderemote;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.webkit.WebView;

import java.util.regex.Pattern;

/** 环境信息与脱敏工具：反馈和崩溃报告共用的“这段内容可以离开手机”的最后一道关卡。 */
final class EnvInfo {
    /** 页面地址里的设备凭据参数，离开手机前一律替换成占位符。 */
    private static final Pattern CREDENTIAL_PARAM = Pattern.compile("([?&])(sid|mid|hash|t)=[^&]*");

    private EnvInfo() {
    }

    static String scrubUrl(String url) {
        if (url == null) {
            return "";
        }
        return CREDENTIAL_PARAM.matcher(url).replaceAll("$1$2=<已脱敏>");
    }

    static String appVersion(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.versionName == null ? "?" : info.versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    /** WebView 内核版本：白屏/行为异常排查的第一线索。部分 ROM 可能拿不到。 */
    static String webViewVersion() {
        try {
            PackageInfo pkg = WebView.getCurrentWebViewPackage();
            return pkg == null || pkg.versionName == null ? "" : pkg.versionName;
        } catch (RuntimeException e) {
            return "";
        }
    }
}
