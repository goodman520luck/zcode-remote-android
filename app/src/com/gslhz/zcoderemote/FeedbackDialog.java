package com.gslhz.zcoderemote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.File;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 反馈对话框：任意页面就地提交。
 *
 * 内容自动附带环境信息与（可选）最近崩溃记录；页面地址里的 sid/mid/hash/t
 * 等设备凭据在离开手机前先脱敏。提交 = 本地留档 + 打开 GitHub Issues 预填页
 * （地址在 app/feedback.properties 里配置，未配置时退化为仅复制）。
 */
final class FeedbackDialog {
    private static final int MAX_PAYLOAD_CHARS = 4000;
    private static final int MAX_CRASH_CHARS = 2500;
    private static final int MAX_URL_CHARS = 7500;
    private static final int MAX_TITLE_CHARS = 60;

    private FeedbackDialog() {
    }

    static void show(Activity activity, String pageUrl) {
        File[] crashes = LocalLogs.list(activity, LocalLogs.DIR_CRASH);
        final File firstCrash = crashes.length > 0 ? crashes[0] : null;
        float density = activity.getResources().getDisplayMetrics().density;
        int pad = Math.round(16 * density);

        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(pad, pad, pad, 0);

        EditText input = new EditText(activity);
        input.setHint(R.string.feedback_hint);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(4);
        input.setGravity(Gravity.TOP | Gravity.START);
        column.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        CheckBox envBox = new CheckBox(activity);
        envBox.setText(R.string.feedback_attach_env);
        envBox.setChecked(true);
        column.addView(envBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final CheckBox crashBox;
        if (crashes.length > 0) {
            crashBox = new CheckBox(activity);
            crashBox.setText(activity.getString(R.string.feedback_attach_crash, crashes.length));
            crashBox.setChecked(true);
            column.addView(crashBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            crashBox = null;
        }

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.feedback_dialog_title)
                .setView(column)
                .setNegativeButton(R.string.action_cancel, null)
                .setNeutralButton(R.string.feedback_copy, null)
                .setPositiveButton(R.string.feedback_report_github, null)
                .create();
        dialog.setOnShowListener(d -> {
            // 覆写按钮点击：输入为空时不关窗，给行内提示
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String desc = input.getText().toString().trim();
                if (desc.isEmpty()) {
                    input.setError(activity.getString(R.string.feedback_need_text));
                    return;
                }
                boolean withCrash = crashBox != null && crashBox.isChecked();
                String payload = buildPayload(activity, desc, pageUrl, envBox.isChecked(),
                        withCrash, withCrash ? firstCrash : null);
                LocalLogs.write(activity, LocalLogs.DIR_FEEDBACK, payload);
                String url = issueUrl(payload, desc);
                boolean opened = false;
                if (!url.isEmpty()) {
                    try {
                        activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                        opened = true;
                    } catch (RuntimeException ignored) {
                        // 没有浏览器等情况，走复制兜底
                    }
                }
                copy(activity, payload);
                Toast.makeText(activity, opened ? R.string.feedback_submitted : R.string.feedback_copied,
                        Toast.LENGTH_LONG).show();
                dialog.dismiss();
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                String desc = input.getText().toString().trim();
                if (desc.isEmpty()) {
                    input.setError(activity.getString(R.string.feedback_need_text));
                    return;
                }
                boolean withCrash = crashBox != null && crashBox.isChecked();
                String payload = buildPayload(activity, desc, pageUrl, envBox.isChecked(),
                        withCrash, withCrash ? firstCrash : null);
                LocalLogs.write(activity, LocalLogs.DIR_FEEDBACK, payload);
                copy(activity, payload);
                Toast.makeText(activity, R.string.feedback_copied, Toast.LENGTH_LONG).show();
                dialog.dismiss();
            });
        });
        dialog.show();
    }

    /** 组装反馈文本：用户描述 + 环境信息（已脱敏）+ 可选的最近崩溃。总量有上限。 */
    private static String buildPayload(Context context, String desc, String pageUrl,
                                       boolean withEnv, boolean withCrash, File crashFile) {
        StringBuilder sb = new StringBuilder(desc).append('\n');
        if (withEnv) {
            sb.append("\n--- 环境 ---\n");
            sb.append("应用: ZCode 远程 ").append(EnvInfo.appVersion(context)).append('\n');
            sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
            sb.append("机型: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
            String webview = EnvInfo.webViewVersion();
            if (!webview.isEmpty()) {
                sb.append("WebView: ").append(webview).append('\n');
            }
            String page = EnvInfo.scrubUrl(pageUrl);
            if (!page.isEmpty()) {
                sb.append("页面: ").append(page).append('\n');
            }
            sb.append("时间: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        }
        if (withCrash && crashFile != null) {
            sb.append("\n--- 最近崩溃 ---\n");
            String content = LocalLogs.read(crashFile);
            if (content.length() > MAX_CRASH_CHARS) {
                content = content.substring(0, MAX_CRASH_CHARS) + "\n…(截断)";
            }
            sb.append(content).append('\n');
        }
        if (sb.length() > MAX_PAYLOAD_CHARS) {
            sb.setLength(MAX_PAYLOAD_CHARS);
            sb.append("\n…(截断)");
        }
        return sb.toString();
    }

    /** 拼出 GitHub「新建议题」的预填地址；标题取描述第一行，超长从尾部截。 */
    private static String issueUrl(String payload, String desc) {
        String base = FeedbackConfig.ISSUE_NEW_URL;
        if (base == null || base.isEmpty()) {
            return "";
        }
        String title = desc.split("\n", 2)[0];
        if (title.length() > MAX_TITLE_CHARS) {
            title = title.substring(0, MAX_TITLE_CHARS);
        }
        String body = payload;
        while (true) {
            String candidate = base + "?title=" + encode(title) + "&body=" + encode(body);
            if (candidate.length() <= MAX_URL_CHARS || body.isEmpty()) {
                return candidate;
            }
            body = body.substring(0, body.length() * 3 / 4);
        }
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return ""; // UTF-8 永远存在
        }
    }

    private static void copy(Context context, String payload) {
        ClipboardManager manager = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager != null) {
            manager.setPrimaryClip(ClipData.newPlainText("zcode-feedback", payload));
        }
    }
}
