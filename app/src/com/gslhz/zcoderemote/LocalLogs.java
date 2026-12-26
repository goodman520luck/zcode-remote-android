package com.gslhz.zcoderemote;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 本地日志留档：崩溃与反馈的落盘处（应用私有目录，卸载即消失）。
 * 每个目录最多保留 10 份，新的顶掉旧的。
 */
final class LocalLogs {
    static final String DIR_CRASH = "crash";
    static final String DIR_FEEDBACK = "feedback";
    private static final int MAX_FILES_PER_DIR = 10;
    private static final long MAX_READ_BYTES = 128L * 1024L;

    private LocalLogs() {
    }

    private static File dir(Context context, String name) {
        File dir = new File(context.getFilesDir(), name);
        if (!dir.exists() && !dir.mkdirs()) {
            return dir; // mkdirs 失败时让后续写文件自己报错
        }
        return dir;
    }

    static void write(Context context, String dirName, String content) {
        writeFile(context, dirName, content);
    }

    /** 写入并返回落盘的文件（失败返回 null）。写完按上限清理旧文件。 */
    static File writeFile(Context context, String dirName, String content) {
        try {
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            File file = new File(dir(context, dirName), dirName + "-" + stamp + ".txt");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
            }
            trim(dir(context, dirName));
            return file;
        } catch (Exception ignored) {
            return null; // 留档失败不能影响主流程
        }
    }

    /** 把已送达的留档挪进 uploaded/ 子目录（不再参与补发）。 */
    static void moveToUploaded(File file) {
        File dir = file.getParentFile();
        if (dir == null || !file.exists()) {
            return;
        }
        File uploaded = new File(dir, "uploaded");
        if (!uploaded.exists()) {
            uploaded.mkdirs();
        }
        File target = new File(uploaded, file.getName());
        if (target.exists()) {
            target.delete();
        }
        file.renameTo(target);
    }

    /** 按修改时间从新到旧。 */
    static File[] list(Context context, String dirName) {
        return listSorted(dir(context, dirName));
    }

    static int count(Context context, String dirName) {
        int n = 0;
        for (File file : listSorted(dir(context, dirName))) {
            if (file.isFile()) {
                n += 1;
            }
        }
        return n;
    }

    static String read(File file) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            char[] buffer = new char[8192];
            int read;
            while ((read = reader.read(buffer)) != -1 && sb.length() < MAX_READ_BYTES) {
                sb.append(buffer, 0, read);
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static void trim(File dir) {
        File[] files = listSorted(dir);
        for (int i = MAX_FILES_PER_DIR; i < files.length; i++) {
            files[i].delete();
        }
    }

    private static File[] listSorted(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return new File[0];
        }
        List<File> sorted = new ArrayList<>(Arrays.asList(files));
        sorted.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return sorted.toArray(new File[0]);
    }
}
