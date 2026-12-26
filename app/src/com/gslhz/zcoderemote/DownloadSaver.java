package com.gslhz.zcoderemote;

import android.app.DownloadManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.MediaStore.Downloads;
import android.webkit.CookieManager;
import android.webkit.MimeTypeMap;
import android.webkit.URLUtil;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 把网页产生的文件落到手机的“下载/ZCode”目录。 */
final class DownloadSaver {
    static final String SUB_DIR = "ZCode";

    private static final Pattern FILENAME_STAR =
            Pattern.compile("filename\\*\\s*=\\s*([^']*)''([^;]*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILENAME_PLAIN =
            Pattern.compile("filename\\s*=\\s*(?:\"([^\"]+)\"|([^;\\s]+))", Pattern.CASE_INSENSITIVE);
    private static final Pattern UNSAFE_CHARS = Pattern.compile("[\\\\/:*?\"<>|\\p{Cntrl}]");
    private static final Pattern LEADING_DOTS = Pattern.compile("^\\.+");
    private static final Pattern TRAILING_DOTS = Pattern.compile("\\.+$");
    private static final int MAX_NAME_LENGTH = 120;

    private DownloadSaver() {
    }

    /** 直链下载：交给系统 DownloadManager，完成后出现在“下载/ZCode”并有通知。 */
    static long enqueue(Context context, String url, String userAgent, String contentDisposition, String mimeType) {
        DownloadManager manager = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
        if (manager == null || !URLUtil.isNetworkUrl(url)) {
            return -1;
        }
        String fileName = targetFileName(url, contentDisposition, mimeType);

        DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
        request.setMimeType(mimeOf(mimeType));
        if (userAgent != null && !userAgent.isEmpty()) {
            request.addRequestHeader("User-Agent", userAgent);
        }
        // 需要登录态的直链靠 Cookie 鉴权
        String cookies = CookieManager.getInstance().getCookie(url);
        if (cookies != null && !cookies.isEmpty()) {
            request.addRequestHeader("Cookie", cookies);
        }
        request.setTitle(fileName);
        request.setDescription(context.getString(R.string.download_desc));
        request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        request.setAllowedOverMetered(true);
        request.setAllowedOverRoaming(true);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, SUB_DIR + "/" + fileName);
            } else {
                // Android 8/9 写公共下载目录需要 WRITE_EXTERNAL_STORAGE（本应用没申请），放应用自己的外部目录
                request.setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, SUB_DIR + "/" + fileName);
            }
            long id = manager.enqueue(request);
            Toast.makeText(context, context.getString(R.string.download_started, fileName), Toast.LENGTH_SHORT).show();
            return id;
        } catch (IllegalArgumentException | IllegalStateException | SecurityException e) {
            Toast.makeText(context, context.getString(R.string.download_failed, fileName), Toast.LENGTH_LONG).show();
            return -1;
        }
    }

    /** 把一个输入流写成“下载/ZCode/<fileName>”，返回给用户看的位置描述。 */
    static String saveStream(Context context, InputStream input, String fileName, String mimeType) throws IOException {
        return writeFile(context, input, displayName(fileName, mimeType), mimeType);
    }

    private static String writeFile(Context context, InputStream input, String name, String mimeType) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return saveViaMediaStore(context, input, name, mimeOf(mimeType));
        }
        return saveViaAppDir(context, input, name);
    }

    /** 页面给的名称可用就用它，否则按 MIME 类型给个带时间戳的名字。 */
    static String displayName(String preferred, String mimeType) {
        String name = sanitizeFileName(preferred);
        return name != null ? name : fallbackFileName(mimeType);
    }

    private static String saveViaMediaStore(Context context, InputStream input, String name, String mime) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(Downloads.DISPLAY_NAME, name);
        values.put(Downloads.MIME_TYPE, mime);
        values.put(Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + SUB_DIR);
        values.put(Downloads.IS_PENDING, 1);
        Uri uri = resolver.insert(Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        if (uri == null) {
            throw new IOException("MediaStore refused the insert");
        }
        try {
            OutputStream output = resolver.openOutputStream(uri);
            if (output == null) {
                throw new IOException("MediaStore returned no stream");
            }
            try {
                copy(input, output);
            } finally {
                output.close();
            }
            values.clear();
            values.put(Downloads.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
        } catch (IOException | RuntimeException e) {
            resolver.delete(uri, null, null);
            throw e;
        }
        return "下载/" + SUB_DIR + "/" + name;
    }

    private static String saveViaAppDir(Context context, InputStream input, String name) throws IOException {
        // Android 9 及以下没有存储权限不能写公共目录，放应用自己的外部目录
        File dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) {
            dir = context.getCacheDir();
        }
        File target = new File(dir, name);
        OutputStream output = new FileOutputStream(target);
        try {
            copy(input, output);
        } finally {
            output.close();
        }
        return target.getAbsolutePath();
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[1 << 16];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        output.flush();
    }

    /** 给下载文件定名：Content-Disposition > 从 URL 猜 > 时间戳兜底。 */
    static String targetFileName(String url, String contentDisposition, String mimeType) {
        String name = sanitizeFileName(fileNameFromDisposition(contentDisposition));
        if (name == null) {
            name = sanitizeFileName(URLUtil.guessFileName(url, contentDisposition, mimeType));
        }
        if (name == null) {
            name = fallbackFileName(mimeType);
        }
        return name;
    }

    /** Content-Disposition 里的文件名：优先 RFC 5987 的 filename*，其次普通 filename。 */
    static String fileNameFromDisposition(String disposition) {
        if (disposition == null) {
            return null;
        }
        Matcher star = FILENAME_STAR.matcher(disposition);
        if (star.find()) {
            String charset = star.group(1).trim();
            try {
                // “+” 在这里表示字面加号，不是空格
                String decoded = URLDecoder.decode(star.group(2).trim().replace("+", "%2B"),
                        charset.isEmpty() ? "UTF-8" : charset);
                if (!decoded.trim().isEmpty()) {
                    return decoded;
                }
            } catch (UnsupportedEncodingException | IllegalArgumentException e) {
                // 编码标得不对，落到普通 filename
            }
        }
        Matcher plain = FILENAME_PLAIN.matcher(disposition);
        if (plain.find()) {
            String name = plain.group(1) != null ? plain.group(1) : plain.group(2);
            if (name != null && !name.trim().isEmpty()) {
                return name;
            }
        }
        return null;
    }

    /** 去掉路径分隔符和控制字符，限制长度；空名字返回 null。 */
    static String sanitizeFileName(String raw) {
        if (raw == null) {
            return null;
        }
        String name = UNSAFE_CHARS.matcher(raw).replaceAll("_").trim();
        // 首尾的点都去掉，避免出现 "."、".." 这类相对路径名
        name = LEADING_DOTS.matcher(name).replaceFirst("");
        name = TRAILING_DOTS.matcher(name).replaceFirst("");
        if (name.isEmpty()) {
            return null;
        }
        if (name.length() > MAX_NAME_LENGTH) {
            int dot = name.lastIndexOf('.');
            String extension = dot > 0 && name.length() - dot <= 16 ? name.substring(dot) : "";
            int keep = MAX_NAME_LENGTH - extension.length();
            // 别把 emoji 从中间截断
            if (keep > 0 && Character.isHighSurrogate(name.charAt(keep - 1))) {
                keep--;
            }
            name = name.substring(0, keep) + extension;
        }
        return name;
    }

    private static String fallbackFileName(String mimeType) {
        String extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeOf(mimeType));
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        return extension == null || extension.isEmpty() ? "zcode-" + stamp + ".bin" : "zcode-" + stamp + "." + extension;
    }

    private static String mimeOf(String mimeType) {
        return mimeType == null || mimeType.trim().isEmpty() ? "application/octet-stream" : mimeType.trim();
    }
}
