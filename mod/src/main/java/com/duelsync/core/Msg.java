package com.duelsync.core;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.Map;

/** A small key=value message, encoded like a URL query string: t=queue&id=abc&attempt=2 */
public final class Msg {
    private final Map<String, String> fields = new LinkedHashMap<>();

    public static Msg of(String type) {
        Msg m = new Msg();
        m.fields.put("t", type);
        return m;
    }

    public Msg put(String key, Object value) {
        fields.put(key, String.valueOf(value));
        return this;
    }

    public String type() {
        return str("t");
    }

    public String str(String key) {
        String v = fields.get(key);
        return v == null ? "" : v;
    }

    public int integer(String key, int def) {
        try {
            return Integer.parseInt(fields.get(key));
        } catch (Exception e) {
            return def;
        }
    }

    public long lng(String key, long def) {
        try {
            return Long.parseLong(fields.get(key));
        } catch (Exception e) {
            return def;
        }
    }

    public String encode() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : fields.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        return sb.toString();
    }

    public static Msg decode(String s) {
        Msg m = new Msg();
        if (s == null || s.length() > 4096) return m;
        for (String part : s.split("&")) {
            int i = part.indexOf('=');
            if (i <= 0) continue;
            m.fields.put(dec(part.substring(0, i)), dec(part.substring(i + 1)));
        }
        return m;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String dec(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }
}
