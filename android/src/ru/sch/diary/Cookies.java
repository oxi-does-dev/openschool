package ru.sch.diary;

import android.content.Context;
import android.util.Base64;
import android.webkit.CookieManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** Cookies живут в CookieManager этого приложения (WebView), не в Chromium. */
final class Cookies {

    private static final String BASE = "https://school.mos.ru";
    private static final String PREFS = "sch";
    private static final String SNAPSHOT = "cookie_snapshot";

    private Cookies() {}

    static Map<String, String> map() {
        Map<String, String> out = new LinkedHashMap<>();
        String raw = CookieManager.getInstance().getCookie(BASE);
        if (raw == null || raw.isEmpty()) return out;
        for (String part : raw.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            out.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
        }
        return out;
    }

    static String token() { return map().get("aupd_token"); }

    static String header() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : map().entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /**
     * Срок жизни aupd_token из JWT, мс. 0 — токен не JWT или без exp.
     * Нужен, чтобы видеть, когда МЭШ считает сессию истёкшей.
     */
    static long tokenExp() {
        String t = token();
        if (t == null || t.isEmpty()) return 0;
        String[] parts = t.split("\\.");
        if (parts.length < 2) return 0;
        try {
            String p = parts[1];
            int pad = (4 - p.length() % 4) % 4;
            if (pad > 0) p += "====".substring(0, pad);
            byte[] raw = Base64.decode(p, Base64.URL_SAFE | Base64.NO_WRAP);
            JSONObject o = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            long exp = o.optLong("exp", 0);
            return exp > 0 ? exp * 1000L : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    static boolean tokenAlive() {
        long exp = tokenExp();
        return exp == 0 || exp > System.currentTimeMillis();
    }

    /**
     * Копия cookies в приватные настройки. WebView умеет терять сессионные
     * cookies при смерти процесса — после этого приходится входить заново.
     * Сохранённую копию возвращаем в CookieManager при старте.
     */
    static void save(Context c) {
        try {
            String raw = CookieManager.getInstance().getCookie(BASE);
            if (raw == null || raw.isEmpty()) return;
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(SNAPSHOT, raw).apply();
        } catch (Throwable ignored) {
        }
    }

    static void restore(Context c) {
        try {
            if (Api.usable(map().get("aupd_token"))) return;
            String raw = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(SNAPSHOT, "");
            if (raw == null || raw.isEmpty()) return;
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            for (String part : raw.split(";")) {
                int eq = part.indexOf('=');
                if (eq <= 0) continue;
                String name = part.substring(0, eq).trim();
                if (name.isEmpty()) continue;
                String value = part.substring(eq + 1).trim();
                // aupd_token МЭШ ставит на .mos.ru; тот же Domain нужен,
                // чтобы новый Set-Cookie перезаписывал копию, а не дублировал.
                String domain = name.startsWith("__Host-") ? "" : "; Domain=.mos.ru";
                cm.setCookie(BASE, name + "=" + value + domain
                        + "; Path=/; Max-Age=34560000; Secure");
            }
            cm.flush();
        } catch (Throwable ignored) {
        }
    }

    /** Формат ~/.cache/sch/cookies.json (host/name/value/path/secure). */
    static int importJson(String text) throws Exception {
        JSONObject root = new JSONObject(text);
        JSONArray arr = root.optJSONArray("cookies");
        if (arr == null) throw new Exception("в файле нет массива cookies");
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        int n = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject c = arr.optJSONObject(i);
            if (c == null) continue;
            String host = c.optString("host", "");
            String name = c.optString("name", "");
            String value = c.optString("value", "");
            String path = c.optString("path", "/");
            boolean secure = c.optBoolean("secure", true);
            if (host.isEmpty() || name.isEmpty()) continue;
            if (path.isEmpty()) path = "/";
            String bare = host.startsWith(".") ? host.substring(1) : host;
            String url = "https://" + bare + path;
            StringBuilder sb = new StringBuilder();
            sb.append(name).append('=').append(value)
              .append("; Domain=").append(host)
              .append("; Path=").append(path);
            if (secure) sb.append("; Secure");
            cm.setCookie(url, sb.toString());
            n++;
        }
        cm.flush();
        return n;
    }
}
