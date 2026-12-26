package com.gslhz.zcoderemote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 事件解析器：把镜像回来的 WebSocket 帧文本变成通知事件（纯逻辑，JVM 可单测）。
 *
 * 两条路径互为补充，都是"存在性/计数"级别的宽松判定，用来抵抗官方字段漂移：
 * ① 显式事件帧：深度遍历 JSON，event/type 字段命中白名单（审批/提问/完成/失败）；
 * ② 会话状态差分：跟踪每个会话的待办计数与阶段，只在跳变时发事件——
 *    重连快照重放、历史任务携带的终态，都靠"必须有前值才发"挡住。
 *
 * 字段名（pendingInteractionSummary、phase、sessionId 等）是从官方网页流量逆向
 * 归纳的，与 zcode-mobile-app / zremote（MIT）的同名实现一致；官方改版可能漂移，
 * 失效的后果只是"少通知"，不会崩溃或误报风暴。
 */
final class EventParser {
    /** 通知事件类型。 */
    enum Type {
        PERMISSION_REQUEST, ELICITATION_REQUEST, COMPLETED, ERROR, RESOLVED
    }

    /** 解析产出的事件。taskId 是通知去重与撤回的锚点，title 是任务名（可为空）。 */
    static final class Event {
        final Type type;
        final String taskId;
        final String title;

        Event(Type type, String taskId, String title) {
            this.type = type;
            this.taskId = taskId == null ? "" : taskId;
            this.title = title == null ? "" : title;
        }
    }

    interface Listener {
        void onEvent(Event event);
    }

    private static final int MAX_FRAME_CHARS = 1 << 20; // 单帧 1MB 上限
    private static final int MAX_DEPTH = 8;
    private static final int MAX_SESSIONS = 256;
    private static final int MAX_INTERACTIONS = 256;
    private static final int MAX_RECENT = 256;
    /** 同一锚点同类型事件的抑制窗口：挡住"显式帧 + 差分跳变"对同一审批的双路径重复触发。 */
    private static final long DEDUP_WINDOW_MS = 15_000L;
    private static final int SCAN_HINT_WINDOW = 1500;

    /** 显式事件名（含别名归一后的全集）。 */
    private static final Set<String> EXPLICIT_EVENTS = new HashSet<>(java.util.Arrays.asList(
            "permission_request", "elicitation_request", "permission_resolved", "elicitation_resolved",
            "completed", "error"));
    private static final Map<String, String> EVENT_ALIASES = new HashMap<>();

    static {
        EVENT_ALIASES.put("task_complete", "completed");
        EVENT_ALIASES.put("task_error", "error");
        EVENT_ALIASES.put("permission_response", "permission_resolved");
        EVENT_ALIASES.put("elicitation_response", "elicitation_resolved");
    }

    private static final Set<String> RUNNING_PHASES =
            new HashSet<>(java.util.Arrays.asList("running", "prewarming"));
    private static final Set<String> TERMINAL_PHASES = new HashSet<>(java.util.Arrays.asList(
            "completed", "completedSuccess", "completedInterrupted", "error", "failed", "cancelled"));

    // 正则兜底：内层不是合法 JSON（二进制 RPC 里嵌 JSON 片段）时，按文本特征抓状态。
    // 只在 JSON 解析失败后才启用，两条路径喂进同一个差分器，重复无害。
    private static final Pattern SUMMARY_BLOCK_PATTERN = Pattern.compile(
            "\"pendingInteractionSummary\"\\s*:\\s*\\{([^{}]*)\\}");
    private static final Pattern COUNT_PATTERN = Pattern.compile("\"(permissionCount|userInputCount)\"\\s*:\\s*(\\d+)");
    private static final Pattern SESSION_PATTERN = Pattern.compile("\"sessionId\"\\s*:\\s*\"([^\"]{1,100})\"");
    private static final Pattern PHASE_PATTERN = Pattern.compile(
            "\"phase\"\\s*:\\s*\"(running|prewarming|completed|completedSuccess|completedInterrupted|error|failed|cancelled)\"");

    private static final class SessionState {
        int permissionCount;
        int userInputCount;
        String phase = "";
        String title = "";
        boolean seen;
    }

    private final Listener listener;
    private final Map<String, SessionState> sessions = new HashMap<>();
    private final ArrayDeque<String> sessionOrder = new ArrayDeque<>();
    private final Map<String, String> interactionToTask = new HashMap<>();
    private final ArrayDeque<String> interactionOrder = new ArrayDeque<>();
    private final Map<String, Long> recentNotified = new HashMap<>();
    private final ArrayDeque<String> recentOrder = new ArrayDeque<>();

    EventParser(Listener listener) {
        this.listener = listener;
    }

    /** 换电脑时清空差分基线，避免上一台的旧状态影响新连接。 */
    synchronized void reset() {
        sessions.clear();
        sessionOrder.clear();
        interactionToTask.clear();
        interactionOrder.clear();
        recentNotified.clear();
        recentOrder.clear();
    }

    /** 喂入一帧镜像文本。解析失败静默返回。 */
    synchronized void feed(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_FRAME_CHARS) {
            return;
        }
        JSONObject obj = tryParse(text.trim());
        if (obj != null) {
            feedEnvelope(obj);
        } else {
            heuristicScan(text);
        }
    }

    /** 信封层：rpc-frame 的内层要 base64 解出来再走一遍；其余帧直接遍历。 */
    private void feedEnvelope(JSONObject obj) {
        JSONObject payload = obj.optJSONObject("payload");
        if (payload == null || !"rpc-frame".equals(payload.optString("zcode_type"))) {
            walk(obj, 0);
            return;
        }
        String inner = decodeInner(payload.optString("dataBase64"));
        if (inner == null) {
            return;
        }
        JSONObject innerObj = tryParse(inner.trim());
        if (innerObj != null) {
            walk(innerObj, 0);
        } else {
            heuristicScan(inner);
        }
    }

    private static String decodeInner(String dataBase64) {
        if (dataBase64 == null || dataBase64.isEmpty()) {
            return null;
        }
        try {
            // Mime 解码器容忍内嵌换行，宽松一些没坏处
            return new String(Base64.getMimeDecoder().decode(dataBase64), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void walk(JSONObject obj, int depth) {
        if (depth > MAX_DEPTH) {
            return;
        }
        handleObject(obj);
        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            Object value = obj.opt(keys.next());
            if (value instanceof JSONObject) {
                walk((JSONObject) value, depth + 1);
            } else if (value instanceof JSONArray) {
                walkArray((JSONArray) value, depth + 1);
            }
        }
    }

    /** 数组也递归下探（含数组套数组），快照列表类结构常是这种形态。 */
    private void walkArray(JSONArray array, int depth) {
        if (depth > MAX_DEPTH) {
            return;
        }
        for (int i = 0; i < array.length(); i++) {
            Object item = array.opt(i);
            if (item instanceof JSONObject) {
                walk((JSONObject) item, depth + 1);
            } else if (item instanceof JSONArray) {
                walkArray((JSONArray) item, depth + 1);
            }
        }
    }

    private void handleObject(JSONObject obj) {
        String kind = normalizeEvent(firstString(obj, "event", "type"));
        if (kind != null) {
            handleExplicit(kind, obj);
        }
        String sessionKey = sessionKeyOf(obj);
        if (sessionKey == null) {
            return;
        }
        JSONObject summary = obj.optJSONObject("pendingInteractionSummary");
        if (summary != null) {
            updateCounts(sessionKey, summary.optInt("permissionCount", 0),
                    summary.optInt("userInputCount", 0), obj.optString("title", ""));
        }
        String phase = obj.optString("phase", "");
        if (!phase.isEmpty() && isKnownPhase(phase)) {
            updatePhase(sessionKey, phase, obj.optString("title", ""));
        }
    }

    private void handleExplicit(String kind, JSONObject obj) {
        String interactionId = firstString(obj, "interactionId", "interaction_id");
        String taskId = firstString(obj, "taskId", "task_id");
        String sessionKey = sessionKeyOf(obj);
        String anchor = !taskId.isEmpty() ? taskId : (sessionKey != null ? sessionKey : interactionId);
        switch (kind) {
            case "permission_request":
            case "elicitation_request": {
                Type type = kind.startsWith("permission") ? Type.PERMISSION_REQUEST : Type.ELICITATION_REQUEST;
                String dedupKey = !interactionId.isEmpty()
                        ? interactionId
                        : (anchor.isEmpty() ? "" : "evt:" + kind + ":" + anchor);
                if (dedupKey.isEmpty() || interactionToTask.containsKey(dedupKey)) {
                    return; // 交互 id 去重：重连快照重放不会再弹
                }
                rememberInteraction(dedupKey, anchor);
                emit(type, anchor, obj);
                return;
            }
            case "permission_resolved":
            case "elicitation_resolved": {
                String task = interactionId.isEmpty() ? null : interactionToTask.remove(interactionId);
                interactionOrder.remove(interactionId);
                if (task != null && !task.isEmpty()) {
                    emit(Type.RESOLVED, task, obj);
                }
                return;
            }
            case "completed":
            case "error": {
                // 终态帧常被历史快照一并携带：只有差分器见过该会话 running 时才采信
                SessionState state = sessionKey != null ? sessions.get(sessionKey) : null;
                if (state == null || !RUNNING_PHASES.contains(state.phase)) {
                    return;
                }
                state.phase = kind; // 同时挡住本帧后面的差分路径重复发
                emit("error".equals(kind) ? Type.ERROR : Type.COMPLETED, anchor, obj);
                return;
            }
            default:
        }
    }

    private void updateCounts(String key, Integer permission, Integer userInput, String title) {
        SessionState state = getOrCreate(key);
        boolean first = !state.seen;
        state.seen = true;
        if (!title.isEmpty()) {
            state.title = title;
        }
        int prevPermission = state.permissionCount;
        int prevInput = state.userInputCount;
        if (permission != null) {
            state.permissionCount = permission;
        }
        if (userInput != null) {
            state.userInputCount = userInput;
        }
        if (first) {
            // 冷启动基线：此刻就有待办则提醒（对用户有用）；完成态不补发历史
            if (state.permissionCount > 0) {
                emitState(Type.PERMISSION_REQUEST, key, state);
            }
            if (state.userInputCount > 0) {
                emitState(Type.ELICITATION_REQUEST, key, state);
            }
            return;
        }
        if (prevPermission == 0 && state.permissionCount > 0) {
            emitState(Type.PERMISSION_REQUEST, key, state);
        } else if (prevPermission > 0 && state.permissionCount == 0) {
            emitState(Type.RESOLVED, key, state);
        }
        if (prevInput == 0 && state.userInputCount > 0) {
            emitState(Type.ELICITATION_REQUEST, key, state);
        } else if (prevInput > 0 && state.userInputCount == 0) {
            emitState(Type.RESOLVED, key, state);
        }
    }

    private void updatePhase(String key, String phase, String title) {
        SessionState state = getOrCreate(key);
        boolean first = !state.seen;
        state.seen = true;
        if (!title.isEmpty()) {
            state.title = title;
        }
        String prev = state.phase;
        state.phase = phase;
        if (first) {
            return; // 首见即终态 = 历史任务，不补发
        }
        if (RUNNING_PHASES.contains(prev) && TERMINAL_PHASES.contains(phase)) {
            boolean failed = "error".equals(phase) || "failed".equals(phase);
            emitState(failed ? Type.ERROR : Type.COMPLETED, key, state);
        }
    }

    // ---- 正则兜底（JSON 解析失败时） ----

    private void heuristicScan(String text) {
        Matcher block = SUMMARY_BLOCK_PATTERN.matcher(text);
        while (block.find()) {
            String hint = nearestSessionId(text, block.start());
            if (hint == null) {
                continue;
            }
            // 两个字段独立提取；缺失的视为"未知"，不覆盖旧值（避免把 1 误判成 0 触发撤回）
            Integer permission = null;
            Integer userInput = null;
            Matcher counts = COUNT_PATTERN.matcher(block.group(1));
            while (counts.find()) {
                if ("permissionCount".equals(counts.group(1))) {
                    permission = Integer.valueOf(counts.group(2));
                } else {
                    userInput = Integer.valueOf(counts.group(2));
                }
            }
            if (permission != null || userInput != null) {
                updateCounts(hint, permission, userInput, "");
            }
        }
        Matcher phase = PHASE_PATTERN.matcher(text);
        while (phase.find()) {
            String hint = nearestSessionId(text, phase.start());
            if (hint != null) {
                updatePhase(hint, phase.group(1), "");
            }
        }
    }

    /** 往回找最近出现的 sessionId，作为这条状态记录的归属（尽力而为）。 */
    private static String nearestSessionId(String text, int from) {
        int windowStart = Math.max(0, from - SCAN_HINT_WINDOW);
        Matcher matcher = SESSION_PATTERN.matcher(text.substring(windowStart, from));
        String nearest = null;
        while (matcher.find()) {
            nearest = matcher.group(1);
        }
        return nearest;
    }

    // ---- 工具 ----

    private SessionState getOrCreate(String key) {
        SessionState state = sessions.get(key);
        if (state == null) {
            if (sessions.size() >= MAX_SESSIONS) {
                String oldest = sessionOrder.pollFirst();
                if (oldest != null) {
                    sessions.remove(oldest);
                }
            }
            state = new SessionState();
            sessions.put(key, state);
            sessionOrder.addLast(key);
        }
        return state;
    }

    private void rememberInteraction(String dedupKey, String anchor) {
        if (interactionToTask.size() >= MAX_INTERACTIONS) {
            String oldest = interactionOrder.pollFirst();
            if (oldest != null) {
                interactionToTask.remove(oldest);
            }
        }
        interactionToTask.put(dedupKey, anchor);
        interactionOrder.addLast(dedupKey);
    }

    private void emit(Type type, String anchor, JSONObject obj) {
        String title = firstString(obj, "title", "taskTitle", "task_title", "toolName", "kind");
        emitChecked(new Event(type, anchor, title));
    }

    private void emitState(Type type, String key, SessionState state) {
        emitChecked(new Event(type, key, state.title));
    }

    /**
     * 通知事件出口：同一锚点同类型事件在窗口期内只放行第一条，
     * 防止"显式帧 + 差分跳变"对同一审批双路径重复弹通知。RESOLVED 事件清掉
     * 该锚点的记录——电脑端处理后用户拒绝后 Agent 重新发起的新审批不被误吞。
     */
    private void emitChecked(Event event) {
        String key = event.type.name() + "|" + event.taskId;
        long now = System.currentTimeMillis();
        Long last = recentNotified.get(key);
        if (event.type != Type.RESOLVED && last != null && now - last < DEDUP_WINDOW_MS) {
            return;
        }
        if (event.type == Type.RESOLVED) {
            recentNotified.remove(Type.PERMISSION_REQUEST.name() + "|" + event.taskId);
            recentNotified.remove(Type.ELICITATION_REQUEST.name() + "|" + event.taskId);
            recentNotified.remove(Type.COMPLETED.name() + "|" + event.taskId);
            recentNotified.remove(Type.ERROR.name() + "|" + event.taskId);
            recentOrder.remove(key);
            recentNotified.remove(key);
            listener.onEvent(event);
            return;
        }
        if (recentNotified.size() >= MAX_RECENT) {
            String oldest = recentOrder.pollFirst();
            if (oldest != null) {
                recentNotified.remove(oldest);
            }
        }
        recentNotified.put(key, now);
        recentOrder.addLast(key);
        listener.onEvent(event);
    }

    private static String normalizeEvent(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        String alias = EVENT_ALIASES.get(raw);
        String name = alias != null ? alias : raw;
        return EXPLICIT_EVENTS.contains(name) ? name : null;
    }

    private static boolean isKnownPhase(String phase) {
        return RUNNING_PHASES.contains(phase) || TERMINAL_PHASES.contains(phase);
    }

    private static String sessionKeyOf(JSONObject obj) {
        String key = firstString(obj, "sessionId", "session_id", "taskId", "task_id");
        return key.isEmpty() ? null : key;
    }

    private static String firstString(JSONObject obj, String... keys) {
        for (String key : keys) {
            String value = obj.optString(key, "");
            if (!value.isEmpty() && !value.startsWith("{")) {
                return value;
            }
        }
        return "";
    }

    private static JSONObject tryParse(String text) {
        if (text.isEmpty() || text.charAt(0) != '{') {
            return null;
        }
        try {
            return new JSONObject(text);
        } catch (JSONException e) {
            return null;
        }
    }
}
