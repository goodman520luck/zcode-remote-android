import java.lang.reflect.Method;

/**
 * 纯逻辑冒烟测试：不依赖 Android 运行时，直接在电脑的 JVM 上跑。
 * 只覆盖不碰 Android API 的方法；涉及 Uri / MimeTypeMap 等的要靠真机。
 *
 * 运行方式见 scripts/smoke_test.py。
 */
public class LogicSmokeTest {
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        Class<?> saver = Class.forName("com.gslhz.zcoderemote.DownloadSaver");
        Method sanitize = method(saver, "sanitizeFileName", String.class);
        Method disposition = method(saver, "fileNameFromDisposition", String.class);
        Method targetName = method(saver, "targetFileName", String.class, String.class, String.class);
        Class<?> bridgeJs = Class.forName("com.gslhz.zcoderemote.BridgeJs");
        Method quote = method(bridgeJs, "quote", String.class);
        Class<?> main = Class.forName("com.gslhz.zcoderemote.MainActivity");
        Method userAgent = method(main, "compatUserAgent", String.class);

        // 文件名清洗
        eq("sanitize null", null, sanitize.invoke(null, (Object) null));
        eq("sanitize empty", null, sanitize.invoke(null, ""));
        eq("sanitize blanks", null, sanitize.invoke(null, "   "));
        eq("sanitize only dots", null, sanitize.invoke(null, "..."));
        eq("sanitize trim", "report.pdf", sanitize.invoke(null, "  report.pdf  "));
        eq("sanitize leading dot", "hidden", sanitize.invoke(null, ".hidden"));
        eq("sanitize separators", "a_b_c_d_e", sanitize.invoke(null, "a/b>c:d?e"));
        String traversal = (String) sanitize.invoke(null, "../../etc/passwd");
        check("sanitize traversal has no separator", !traversal.contains("/") && !traversal.contains("\\") && !traversal.startsWith("."), traversal);
        String longName = (String) sanitize.invoke(null, repeat('a', 150) + ".txt");
        eq("sanitize long keeps length", 120, longName.length());
        check("sanitize long keeps extension", longName.endsWith(".txt"), longName);
        String emojiName = (String) sanitize.invoke(null, emoji(70) + ".png");
        check("sanitize emoji not split", !Character.isHighSurrogate(emojiName.charAt(emojiName.length() - 5)), emojiName);
        String shiftedEmojiName = (String) sanitize.invoke(null, "x" + emoji(70) + ".png");
        check("sanitize shifted emoji not split", !Character.isHighSurrogate(shiftedEmojiName.charAt(shiftedEmojiName.length() - 5)), shiftedEmojiName);
        check("sanitize emoji length", shiftedEmojiName.length() <= 120, String.valueOf(shiftedEmojiName.length()));

        // Content-Disposition 解析
        eq("disposition null", null, disposition.invoke(null, (Object) null));
        eq("disposition none", null, disposition.invoke(null, "inline"));
        eq("disposition quoted", "my file (1).zip", disposition.invoke(null, "attachment; filename=\"my file (1).zip\""));
        eq("disposition plain", "report.pdf", disposition.invoke(null, "attachment; filename=report.pdf"));
        eq("disposition rfc5987", "\u62a5\u544a.pdf", disposition.invoke(null, "attachment; filename*=UTF-8''%E6%8A%A5%E5%91%8A.pdf"));
        eq("disposition rfc5987 plus", "a+b c.bin", disposition.invoke(null, "attachment; filename*=UTF-8''a+b%20c.bin"));
        eq("disposition star wins", "real.bin", disposition.invoke(null, "attachment; filename=fallback.bin; filename*=UTF-8''real.bin"));
        eq("target uses disposition", "real.bin", targetName.invoke(null, "https://zcode.z.ai/x", "attachment; filename=\"real.bin\"", "application/octet-stream"));

        // JS 字符串转义
        eq("quote", "\"a\\\"b\\\\c\\u003c/x>\\n\"", quote.invoke(null, "a\"b\\c</x>\n"));

        // UA
        eq("useragent", "Mozilla/5.0 (Linux; Android 13; Pixel 7 Build/TQ3A) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/116.0.0.0 Mobile Safari/537.36",
                userAgent.invoke(null, "Mozilla/5.0 (Linux; Android 13; Pixel 7 Build/TQ3A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/116.0.0.0 Mobile Safari/537.36"));

        if (failures > 0) {
            System.out.println("FAILED: " + failures);
            System.exit(1);
        }
        System.out.println("All logic smoke tests passed.");
    }

    private static Method method(Class<?> owner, String name, Class<?>... params) throws Exception {
        Method method = owner.getDeclaredMethod(name, params);
        method.setAccessible(true);
        return method;
    }

    private static String repeat(char c, int count) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < count; i++) {
            builder.append(c);
        }
        return builder.toString();
    }

    /** count 个 😀，每个占两个 char。 */
    private static String emoji(int count) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < count; i++) {
            builder.append("\uD83D\uDE00");
        }
        return builder.toString();
    }

    private static void eq(String name, Object expected, Object actual) {
        check(name, expected == null ? actual == null : expected.equals(actual), "expected=" + expected + " actual=" + actual);
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            System.out.println("ok   " + name);
        } else {
            failures++;
            System.out.println("FAIL " + name + " (" + detail + ")");
        }
    }
}
