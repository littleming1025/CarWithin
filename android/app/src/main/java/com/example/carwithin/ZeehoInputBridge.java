package com.example.carwithin;

import android.content.Context;
import org.json.JSONObject;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Experimental reverse-control bridge for ZEEHO instruments.
 *
 * The upstream CarWithin fork only logs raw 0x20 frames because the real key payload format is
 * not published. This class keeps that diagnostic data and turns it into configurable actions:
 * once the raw bytes are captured in the app log, the user assigns the observed numeric key code
 * to an action. No vehicle command is ever sent back to the instrument.
 */
final class ZeehoInputBridge {
    static final int UP = 1, DOWN = 2, LEFT = 3, RIGHT = 4, CONFIRM = 5, BACK = 6;
    static final int MEDIA_PLAY_PAUSE = 7, MEDIA_NEXT = 8, MEDIA_PREVIOUS = 9;
    private static final String PREFS = "zeeho_input";
    private ZeehoInputBridge() {}

    static String actionName(int action) {
        return switch (action) {
            case UP -> "上";
            case DOWN -> "下";
            case LEFT -> "左";
            case RIGHT -> "右";
            case CONFIRM -> "确认";
            case BACK -> "返回";
            case MEDIA_PLAY_PAUSE -> "播放 / 暂停";
            case MEDIA_NEXT -> "下一首";
            case MEDIA_PREVIOUS -> "上一首";
            default -> "未映射";
        };
    }

    static int actionFromName(String name) {
        if ("上".equals(name)) return UP;
        if ("下".equals(name)) return DOWN;
        if ("左".equals(name)) return LEFT;
        if ("右".equals(name)) return RIGHT;
        if ("确认".equals(name)) return CONFIRM;
        if ("返回".equals(name)) return BACK;
        if ("播放 / 暂停".equals(name)) return MEDIA_PLAY_PAUSE;
        if ("下一首".equals(name)) return MEDIA_NEXT;
        if ("上一首".equals(name)) return MEDIA_PREVIOUS;
        return 0;
    }

    static int[] actions() {
        return new int[]{UP, DOWN, LEFT, RIGHT, CONFIRM, BACK,
                MEDIA_PLAY_PAUSE, MEDIA_NEXT, MEDIA_PREVIOUS};
    }

    /** Best-effort key code extraction. Returns -1 when the frame does not carry a usable code. */
    static int code(byte[] payload) {
        if (payload == null || payload.length == 0) return -1;
        String text = new String(payload, StandardCharsets.UTF_8);
        if (text.startsWith("{")) {
            try {
                JSONObject json = new JSONObject(text);
                for (String key : new String[]{"keyCode", "keycode", "code", "key", "button", "value"}) {
                    if (!json.isNull(key)) {
                        Object value = json.get(key);
                        if (value instanceof Number number) return number.intValue();
                        int parsed = parseDecimal(value.toString());
                        if (parsed != Integer.MIN_VALUE) return parsed;
                    }
                }
            } catch (Exception ignored) { }
        }
        int first = parseDecimal(text.trim());
        if (first != Integer.MIN_VALUE) return first;
        ByteBuffer buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        int code = payload.length >= 4 ? buffer.getInt() : buffer.getShort() & 65535;
        return code == 0 ? -1 : code;
    }

    private static int parseDecimal(String value) {
        if (value == null) return Integer.MIN_VALUE;
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.length() > 10) return Integer.MIN_VALUE;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (i == 0 && (c == '-' || c == '+')) continue;
            if (c < '0' || c > '9') return Integer.MIN_VALUE;
        }
        try { return Integer.parseInt(trimmed); } catch (NumberFormatException e) { return Integer.MIN_VALUE; }
    }

    /** 1 = press/down, 0 = release, 2 = click. Unknown frames are treated as a single click. */
    static int edge(byte[] payload) {
        if (payload == null) return 2;
        String text = new String(payload, StandardCharsets.UTF_8);
        if (text.startsWith("{")) {
            try {
                JSONObject json = new JSONObject(text);
                if (json.has("down")) return json.optBoolean("down") ? 1 : 0;
                String action = json.optString("action", json.optString("type", "")).toLowerCase();
                if (action.contains("down") || action.contains("press")) return 1;
                if (action.contains("up") || action.contains("release")) return 0;
            } catch (Exception ignored) { }
        }
        if (payload.length >= 8) {
            ByteBuffer buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
            int state = buffer.getInt(4);
            if (state == 0 || state == 1) return state == 1 ? 1 : 0;
            if (state == 2) return 2;
        }
        return 2;
    }

    static Map<Integer, Integer> load(Context context) {
        Map<Integer, Integer> result = new LinkedHashMap<>();
        String saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("map", "");
        for (String entry : saved.split(";")) {
            String[] pair = entry.split("=");
            if (pair.length != 2) continue;
            try { result.put(Integer.parseInt(pair[0]), Integer.parseInt(pair[1])); }
            catch (NumberFormatException ignored) { }
        }
        return result;
    }

    static void save(Context context, Map<Integer, Integer> mapping) {
        StringBuilder value = new StringBuilder();
        for (Map.Entry<Integer, Integer> entry : mapping.entrySet()) {
            if (value.length() > 0) value.append(';');
            value.append(entry.getKey()).append('=').append(entry.getValue());
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("map", value.toString()).apply();
    }
}
