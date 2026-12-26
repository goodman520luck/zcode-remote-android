package com.gslhz.zcoderemote;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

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

        // ===== 反馈脱敏（v1.1.1）：设备凭据不允许离开手机 =====
        eq("scrub sid mid", "https://zcode.z.ai/remote/v4?sid=<已脱敏>&mid=<已脱敏>&name=XIAOZOU&app_version=4.2.1",
                EnvInfo.scrubUrl("https://zcode.z.ai/remote/v4?sid=d_AbC123&mid=dde17d90-1234&name=XIAOZOU&app_version=4.2.1"));
        eq("scrub hash t", "https://x.example/remote/v3?sid=<已脱敏>&hash=<已脱敏>&t=<已脱敏>",
                EnvInfo.scrubUrl("https://x.example/remote/v3?sid=abc&hash=AbCd%3D&t=1788059173414"));
        eq("scrub keeps plain url", "https://zcode.z.ai/remote/v4", EnvInfo.scrubUrl("https://zcode.z.ai/remote/v4"));
        eq("scrub null", "", EnvInfo.scrubUrl(null));

        // ===== 事件解析器（v1.1）：全状态迁移 =====
        List<String> events = new ArrayList<>();
        EventParser parser = new EventParser(event -> events.add(event.type.name() + ":" + event.taskId + ":" + event.title));

        // 审批出现（带任务名）
        parser.feed("{\"sessionId\":\"s1\",\"title\":\"修复登录\",\"phase\":\"running\",\"pendingInteractionSummary\":{\"permissionCount\":1,\"userInputCount\":0}}");
        checkSeq("parser approval appears", events, "PERMISSION_REQUEST:s1:修复登录");
        // 同状态重放（重连快照）不重报
        int mark = events.size();
        parser.feed("{\"sessionId\":\"s1\",\"pendingInteractionSummary\":{\"permissionCount\":1,\"userInputCount\":0}}");
        checkNoNew("parser replay no dup", events, mark);
        // 批准后 1→0 撤回
        parser.feed("{\"sessionId\":\"s1\",\"pendingInteractionSummary\":{\"permissionCount\":0,\"userInputCount\":0}}");
        checkSeq("parser resolved on 1to0", events, "RESOLVED:s1:修复登录");

        // 显式事件帧 + interactionId 去重
        parser.feed("{\"event\":\"permission_request\",\"taskId\":\"t9\",\"interactionId\":\"i1\",\"title\":\"Bash\",\"description\":\"rm -rf build\"}");
        checkSeq("parser explicit fires", events, "PERMISSION_REQUEST:t9:Bash");
        mark = events.size();
        parser.feed("{\"event\":\"permission_request\",\"taskId\":\"t9\",\"interactionId\":\"i1\",\"title\":\"Bash\"}");
        checkNoNew("parser explicit dedup", events, mark);
        parser.feed("{\"event\":\"permission_resolved\",\"interactionId\":\"i1\"}");
        checkSeq("parser explicit resolved", events, "RESOLVED:t9:");

        // 显式完成帧：没见过 running 就不采信（挡历史快照）
        mark = events.size();
        parser.feed("{\"event\":\"completed\",\"taskId\":\"tx\"}");
        checkNoNew("parser completed needs running", events, mark);
        // 差分：running → completedSuccess 恰好一次
        parser.feed("{\"sessionId\":\"s2\",\"phase\":\"running\"}");
        parser.feed("{\"sessionId\":\"s2\",\"phase\":\"completedSuccess\"}");
        checkSeq("parser completed once", events, "COMPLETED:s2:");
        mark = events.size();
        parser.feed("{\"sessionId\":\"s2\",\"phase\":\"completedSuccess\"}");
        checkNoNew("parser completed no dup", events, mark);
        // 失败
        parser.feed("{\"sessionId\":\"s3\",\"phase\":\"running\"}");
        parser.feed("{\"sessionId\":\"s3\",\"phase\":\"error\"}");
        checkSeq("parser error", events, "ERROR:s3:");
        // 首见即终态 = 历史任务，不补发
        mark = events.size();
        parser.feed("{\"sessionId\":\"s7\",\"phase\":\"completedSuccess\"}");
        checkNoNew("parser cold terminal ignored", events, mark);

        // rpc-frame 信封：内层 base64 解出再解析
        String inner = "{\"sessionId\":\"s4\",\"pendingInteractionSummary\":{\"permissionCount\":2}}";
        String b64 = Base64.getEncoder().encodeToString(inner.getBytes(StandardCharsets.UTF_8));
        parser.feed("{\"type\":\"data\",\"payload\":{\"zcode_type\":\"rpc-frame\",\"dataBase64\":\"" + b64 + "\"}}");
        checkSeq("parser rpc-frame inner", events, "PERMISSION_REQUEST:s4:");

        // 分片重组：两片拼回再解析（生产接线上 reassembler 在 parser 之前）
        FrameReassembler reassembler = new FrameReassembler();
        String inner2 = "{\"sessionId\":\"s5\",\"pendingInteractionSummary\":{\"permissionCount\":1}}";
        String whole = Base64.getEncoder().encodeToString(inner2.getBytes(StandardCharsets.UTF_8));
        String part1 = whole.substring(0, whole.length() / 2);
        String part2 = whole.substring(whole.length() / 2);
        String f1 = reassembler.feed("{\"type\":\"data\",\"payload\":{\"zcode_type\":\"rpc-frame\",\"kind\":\"fragment\",\"logicalFrameId\":\"f1\",\"fragmentIndex\":0,\"fragmentCount\":2,\"dataBase64\":\"" + part1 + "\"}}");
        check("reassembler holds partial", f1 == null, String.valueOf(f1));
        String f2 = reassembler.feed("{\"type\":\"data\",\"payload\":{\"zcode_type\":\"rpc-frame\",\"kind\":\"fragment\",\"logicalFrameId\":\"f1\",\"fragmentIndex\":1,\"fragmentCount\":2,\"dataBase64\":\"" + part2 + "\"}}");
        check("reassembler joins last part", f2 != null, "null");
        if (f2 != null) {
            parser.feed(f2);
        }
        checkSeq("parser fragments joined", events, "PERMISSION_REQUEST:s5:");

        // 非 JSON 文本的正则兜底
        parser.feed("noise \"sessionId\":\"s6\" garbage {\"pendingInteractionSummary\":{\"userInputCount\":1}} trailing");
        checkSeq("parser heuristic scan", events, "ELICITATION_REQUEST:s6:");

        // reset（换电脑）后：同状态重放 = 冷启动基线，待办仍提醒一次
        parser.reset();
        parser.feed("{\"sessionId\":\"s1\",\"pendingInteractionSummary\":{\"permissionCount\":1}}");
        checkSeq("parser reset re-notifies pending", events, "PERMISSION_REQUEST:s1:");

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

    /** 断言事件流最后一条等于期望值（没有新事件时最后一条不变）。 */
    private static void checkSeq(String name, List<String> events, String expectedLast) {
        String last = events.isEmpty() ? "<none>" : events.get(events.size() - 1);
        check(name, last.equals(expectedLast), "last=" + last);
    }

    /** 断言从 mark 之后没有新增事件（比只看 last 更强：混入意外事件也能测出）。 */
    private static void checkNoNew(String name, List<String> events, int mark) {
        String extra = events.size() > mark ? "新增了 " + events.get(mark) : "没有新增";
        check(name, events.size() == mark, extra);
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
