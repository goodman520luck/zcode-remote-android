package com.gslhz.zcoderemote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/**
 * rpc-frame 分片重组器（纯逻辑，JVM 可单测）。
 *
 * 官方中继会把大消息切成 base64 分片传输，信封形如
 * {@code {"payload":{"zcode_type":"rpc-frame","kind":"fragment","logicalFrameId":…,
 * "fragmentIndex":0,"fragmentCount":3,"dataBase64":…}}}。
 * 这里把分片拼回完整信封再交给解析器；最多同时跟踪 32 个逻辑帧，
 * 超出按先进先出丢弃，防止页面长期运行撑爆内存。
 */
final class FrameReassembler {
    private static final int MAX_TRACKED_FRAMES = 32;
    private static final int MAX_PARTS = 64;

    private final Map<String, Slot> slots = new HashMap<>();
    private final ArrayDeque<String> order = new ArrayDeque<>();

    private static final class Slot {
        final String[] parts;
        int got;

        Slot(int total) {
            parts = new String[total];
        }
    }

    /**
     * 喂入一条镜像回来的帧文本。
     * 完整帧（含非分片）原样返回；分片的最后一片返回拼合好的信封；其余返回 null。
     */
    synchronized String feed(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        JSONObject obj = tryParse(text);
        if (obj == null) {
            return text;
        }
        JSONObject payload = obj.optJSONObject("payload");
        if (payload == null || !"rpc-frame".equals(payload.optString("zcode_type"))) {
            return text;
        }
        if (!"fragment".equals(payload.optString("kind"))) {
            return text;
        }
        String frameId = payload.optString("logicalFrameId");
        int index = payload.optInt("fragmentIndex", -1);
        int count = payload.optInt("fragmentCount", -1);
        String data = payload.optString("dataBase64");
        if (frameId.isEmpty() || index < 0 || count < 1 || count > MAX_PARTS || data.isEmpty()) {
            return null;
        }
        Slot slot = slots.get(frameId);
        if (slot == null) {
            if (slots.size() >= MAX_TRACKED_FRAMES) {
                String oldest = order.pollFirst();
                if (oldest != null) {
                    slots.remove(oldest);
                }
            }
            slot = new Slot(count);
            slots.put(frameId, slot);
            order.addLast(frameId);
        }
        if (index >= slot.parts.length || slot.parts[index] != null) {
            return null; // 越界或重复分片，丢弃
        }
        slot.parts[index] = data;
        slot.got += 1;
        if (slot.got < slot.parts.length) {
            return null;
        }
        slots.remove(frameId);
        order.remove(frameId);
        StringBuilder joined = new StringBuilder();
        for (String part : slot.parts) {
            joined.append(part);
        }
        try {
            payload.remove("kind");
            payload.remove("logicalFrameId");
            payload.remove("fragmentIndex");
            payload.remove("fragmentCount");
            payload.put("dataBase64", joined.toString());
        } catch (JSONException ignored) {
            return null;
        }
        return obj.toString();
    }

    private static JSONObject tryParse(String text) {
        String trimmed = text.trim();
        if (trimmed.isEmpty() || trimmed.charAt(0) != '{') {
            return null;
        }
        try {
            return new JSONObject(trimmed);
        } catch (JSONException e) {
            return null;
        }
    }
}
