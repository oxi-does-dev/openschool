package ru.sch.diary;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.webkit.CookieManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Cookies живут в CookieManager этого приложения (WebView), не в Chromium.
 *
 * Важно не смешивать хосты: school.mos.ru и login.mos.ru — разные наборы
 * cookies. Если скопировать всё в Domain=.mos.ru, Cookie-заголовок вырастает
 * больше 8 КБ и МЭШ отвечает «HTTP header value exceeds the configured limit
 * of 8192 characters». Поэтому school-запросы видят только свои cookies
 * (плюс общие .mos.ru), а login-куки хранятся отдельно и восстанавливаются
 * на login.mos.ru.
 */
final class Cookies {

    private static final String BASE = "https://school.mos.ru";
    private static final String LOGIN = "https://login.mos.ru";
    private static final String PREFS = "sch";
    private static final String SNAPSHOT = "cookie_snapshot";
    private static final String SNAPSHOT_LOGIN = "cookie_snapshot_login";
    private static final String LAYOUT = "cookie_layout";
    private static final int LAYOUT_VERSION = 2;
    private static final long COOKIE_MAX_AGE = 34560000L; // 400 дней
    // МЭШ просит не больше 8192 символов в заголовке; оставляем запас.
    private static final int MAX_SCHOOL_HEADER = 6000;
    private static final int MAX_LOGIN_HEADER = 6500;

    private static final String[] SCHOOL_PRIORITY = {
            "aupd_token", "active_student", "student_person_id",
            "aupd_current_role", "auth_flag", "subsystem_id"
    };
    private static final String[] LOGIN_PRIORITY = {
            "Ltpatoken2", "session-cookie", "user_login", "obr_id",
            "aupd_token", "auth_flag", "subsystem_id", "aupd_current_role",
            "JSESSIONID", "aupd_uv"
    };

    private static Context appContext;
    private static final Object REFRESH_LOCK = new Object();
    private static long lastRefreshAttempt;
    private static long lastRefreshSuccess;

    private Cookies() {}

    static void init(Context c) {
        if (c != null) appContext = c.getApplicationContext();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String raw(String url) {
        try {
            return CookieManager.getInstance().getCookie(url);
        } catch (Throwable t) {
            return "";
        }
    }

    /** Cookies, которые браузер отправил бы на school.mos.ru. */
    static Map<String, String> schoolMap() {
        return parseHeader(raw(BASE));
    }

    /** Cookies, которые браузер отправил бы на login.mos.ru. */
    static Map<String, String> loginMap() {
        return parseHeader(raw(LOGIN));
    }

    /** Основной набор для API и настроек — только school.mos.ru. */
    static Map<String, String> map() {
        return schoolMap();
    }

    static Map<String, String> parseHeader(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String part : raw.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String name = part.substring(0, eq).trim();
            if (name.isEmpty()) continue;
            out.put(name, part.substring(eq + 1).trim());
        }
        return out;
    }

    static String token() {
        String t = schoolMap().get("aupd_token");
        if (t == null || t.isEmpty()) t = loginMap().get("aupd_token");
        return t;
    }

    static String header() {
        return headerOf(schoolMap());
    }

    static String headerOf(Map<String, String> jar) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : jar.entrySet()) {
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
        return tokenExpOf(token());
    }

    static long tokenExpOf(String t) {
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

    /** Токен истекает в ближайшие windowMs (только если у него есть exp). */
    static boolean expiringSoon(long windowMs) {
        long exp = tokenExp();
        return exp > 0 && exp - System.currentTimeMillis() <= windowMs;
    }

    /** Недавно успешно обновились — не дёргаем OAuth на каждый запрос. */
    static boolean refreshedRecently(long windowMs) {
        return lastRefreshSuccess > 0
                && System.currentTimeMillis() - lastRefreshSuccess < windowMs;
    }

    /**
     * Пробует продлить сессию по долгоживущим cookies входа (Ltpatoken2,
     * session-cookie и т.п.). Возвращает новый aupd_token или null.
     * Неудачные попытки не чаще раза в 2 минуты, успешные — раза в 10 секунд,
     * чтобы параллельные запросы не гонялись за токеном наперегонки.
     */
    static String refreshToken(boolean force) {
        synchronized (REFRESH_LOCK) {
            long now = System.currentTimeMillis();
            long cooldown = lastRefreshSuccess >= lastRefreshAttempt
                    ? 10000L : 120000L;
            if (!force && lastRefreshAttempt > 0 && now - lastRefreshAttempt < cooldown) {
                return null;
            }
            lastRefreshAttempt = now;
            String old = token();
            String fresh = SessionRefresh.refresh(old);
            try {
                CookieManager.getInstance().flush();
            } catch (Throwable ignored) {
            }
            save();
            if (fresh != null && Api.usable(fresh) && !fresh.equals(old)) {
                lastRefreshSuccess = System.currentTimeMillis();
                return fresh;
            }
            return null;
        }
    }

    /**
     * Копия cookies в приватные настройки. WebView умеет терять сессионные
     * cookies при смерти процесса — после этого приходится входить заново.
     * School и login храним отдельно, чтобы восстановление не склеивало хосты.
     */
    static void save() {
        if (appContext != null) save(appContext);
    }

    static void save(Context c) {
        if (c == null) return;
        appContext = c.getApplicationContext();
        try {
            Map<String, String> school = schoolMap();
            Map<String, String> login = loginMap();
            Map<String, String> loginOnly = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : login.entrySet()) {
                if (!school.containsKey(e.getKey())) loginOnly.put(e.getKey(), e.getValue());
            }
            if (school.isEmpty() && loginOnly.isEmpty()) return;
            prefs(c).edit()
                    .putString(SNAPSHOT, headerOf(school))
                    .putString(SNAPSHOT_LOGIN, headerOf(loginOnly))
                    .putInt(LAYOUT, LAYOUT_VERSION)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    static void restore(Context c) {
        if (c == null) return;
        init(c);
        try {
            SharedPreferences sp = prefs(c);
            if (sp.getInt(LAYOUT, 0) < LAYOUT_VERSION) {
                migrate(c, sp);
                return;
            }

            Map<String, String> schoolSnap = parseHeader(sp.getString(SNAPSHOT, ""));
            Map<String, String> loginSnap = parseHeader(sp.getString(SNAPSHOT_LOGIN, ""));
            Map<String, String> curSchool = schoolMap();
            Map<String, String> curLogin = loginMap();
            long now = System.currentTimeMillis();

            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            boolean changed = false;

            // Только дополняем пропавшие cookies и не перетираем живые.
            // Если в снимке лежит более свежий токен, а текущий уже истёк —
            // возвращаем его на место.
            String curTok = curSchool.get("aupd_token");
            String snapTok = schoolSnap.get("aupd_token");
            if (snapTok != null && !snapTok.isEmpty() && !snapTok.equals(curTok)) {
                long curExp = tokenExpOf(curTok);
                long snapExp = tokenExpOf(snapTok);
                boolean curMissing = !Api.usable(curTok);
                boolean curExpired = curExp > 0 && curExp <= now;
                boolean snapFresh = Api.usable(snapTok)
                        && (snapExp == 0 || snapExp > now);
                if (snapFresh && (curMissing || curExpired
                        || snapExp > curExp + 60000L)) {
                    storeTokenInternal(cm, snapTok);
                    curSchool.put("aupd_token", snapTok);
                    curLogin.put("aupd_token", snapTok);
                    changed = true;
                }
            }

            Set<String> addedSchool = new LinkedHashSet<>();
            for (Map.Entry<String, String> e : schoolSnap.entrySet()) {
                String name = e.getKey();
                if ("aupd_token".equals(name) && curSchool.containsKey(name)) continue;
                if (curSchool.containsKey(name)) continue;
                setSchoolCookie(cm, name, e.getValue());
                addedSchool.add(name);
                changed = true;
            }
            for (Map.Entry<String, String> e : loginSnap.entrySet()) {
                String name = e.getKey();
                if (curLogin.containsKey(name) || addedSchool.contains(name)) continue;
                setLoginCookie(cm, name, e.getValue());
                changed = true;
            }
            if (!changed) return;
            cm.flush();
            save(c);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Одноразовая уборка после 2.29: там login-куки попали в Domain=.mos.ru,
     * а восстановление из снимка создавало ещё и host-only дубли. Стираем
     * оба варианта каждого известного имени и раскладываем cookie заново
     * по хостам с ограничением размера заголовка.
     */
    private static void migrate(Context c, SharedPreferences sp) {
        Map<String, String> vals = new LinkedHashMap<>();
        Map<String, String> oldLogin = parseHeader(sp.getString(SNAPSHOT_LOGIN, ""));
        Map<String, String> oldSchool = parseHeader(sp.getString(SNAPSHOT, ""));
        Map<String, String> curSchool = schoolMap();
        Map<String, String> curLogin = loginMap();
        vals.putAll(oldLogin);
        vals.putAll(oldSchool);
        vals.putAll(curLogin);
        vals.putAll(curSchool);

        if (vals.isEmpty()) {
            sp.edit().putInt(LAYOUT, LAYOUT_VERSION).apply();
            return;
        }

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        for (String name : new LinkedHashSet<>(vals.keySet())) {
            expireVariants(cm, name, "/");
        }

        Set<String> schoolAdded = new LinkedHashSet<>();
        int schoolBytes = 0;
        for (String key : orderedKeys(vals.keySet(), SCHOOL_PRIORITY)) {
            String v = vals.get(key);
            if (v == null || v.isEmpty()) continue;
            int len = key.length() + 1 + v.length() + 2;
            if (schoolBytes + len > MAX_SCHOOL_HEADER) continue;
            setSchoolCookie(cm, key, v);
            schoolAdded.add(key);
            schoolBytes += len;
        }

        int visibleOnLogin = 0;
        for (String key : schoolAdded) {
            if (key.startsWith("__Host-")) continue;
            visibleOnLogin += key.length() + 1 + vals.get(key).length() + 2;
        }
        int loginBytes = visibleOnLogin;
        for (String key : orderedKeys(vals.keySet(), LOGIN_PRIORITY)) {
            if (schoolAdded.contains(key)) continue;
            String v = vals.get(key);
            if (v == null || v.isEmpty()) continue;
            int len = key.length() + 1 + v.length() + 2;
            if (loginBytes + len > MAX_LOGIN_HEADER) continue;
            setLoginCookie(cm, key, v);
            loginBytes += len;
        }

        cm.flush();
        sp.edit().putInt(LAYOUT, LAYOUT_VERSION).apply();
        save(c);
    }

    private static List<String> orderedKeys(Set<String> keys, String[] priority) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String p : priority) {
            if (keys.contains(p) && seen.add(p)) out.add(p);
        }
        for (String k : keys) {
            if (seen.add(k)) out.add(k);
        }
        return out;
    }

    /** Записывает cookie для school.mos.ru (auth-куки МЭШ живут на .mos.ru). */
    private static void setSchoolCookie(CookieManager cm, String name, String value) {
        if (!validPair(name, value)) return;
        if (name.startsWith("__Host-")) {
            cm.setCookie(BASE, name + "=" + value + "; Path=/; Max-Age="
                    + COOKIE_MAX_AGE + "; Secure");
        } else {
            cm.setCookie(BASE, name + "=" + value + "; Domain=.mos.ru; Path=/; Max-Age="
                    + COOKIE_MAX_AGE + "; Secure");
        }
    }

    /** Записывает login-куку только для login.mos.ru, не расширяя её на school. */
    private static void setLoginCookie(CookieManager cm, String name, String value) {
        if (!validPair(name, value)) return;
        cm.setCookie(LOGIN, name + "=" + value + "; Path=/; Max-Age="
                + COOKIE_MAX_AGE + "; Secure");
    }

    private static boolean validPair(String name, String value) {
        if (name == null || value == null || name.isEmpty() || value.isEmpty()) return false;
        return safe(name) && safe(value);
    }

    private static boolean safe(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\r' || ch == '\n' || ch == ';' || ch == 0) return false;
        }
        return true;
    }

    /** Удаляет и host-only, и Domain=.mos.ru варианты cookie с обоих хостов. */
    private static void expireVariants(CookieManager cm, String name, String path) {
        if (name == null || name.isEmpty() || !safe(name)) return;
        if (path == null || path.isEmpty()) path = "/";
        String hostOnly = name + "=; Path=" + path
                + "; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT";
        String domain = hostOnly + "; Domain=.mos.ru; Secure";
        try {
            cm.setCookie(BASE, hostOnly);
            cm.setCookie(LOGIN, hostOnly);
            cm.setCookie(BASE, domain);
            cm.setCookie(LOGIN, domain);
        } catch (Throwable ignored) {
        }
    }

    private static void expireHostOnly(CookieManager cm, String url, String name, String path) {
        String s = name + "=; Path=" + path
                + "; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT";
        try {
            cm.setCookie(url, s);
        } catch (Throwable ignored) {
        }
    }

    private static void expireDomain(CookieManager cm, String name, String path) {
        String s = name + "=; Domain=.mos.ru; Path=" + path
                + "; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Secure";
        try {
            cm.setCookie(BASE, s);
            cm.setCookie(LOGIN, s);
        } catch (Throwable ignored) {
        }
    }

    private static String attrValue(String attrs, String key) {
        if (attrs == null || attrs.isEmpty()) return null;
        for (String part : attrs.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            if (part.substring(0, eq).trim().equalsIgnoreCase(key)) {
                return part.substring(eq + 1).trim();
            }
        }
        return null;
    }

    private static boolean maxAgeZero(String attrs) {
        String v = attrValue(attrs, "max-age");
        if (v == null) return false;
        try {
            return Long.parseLong(v) <= 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Применяет сырой Set-Cookie с настоящего URL (сохраняя Domain/Path),
     * предварительно убирая противоположный вариант, чтобы один и тот же
     * cookie не отправлялся дважды host-only + Domain=.mos.ru.
     */
    static boolean applySetCookie(String url, String rawValue) {
        if (url == null || rawValue == null) return false;
        final String rawCookie = rawValue.trim();
        if (rawCookie.isEmpty() || rawCookie.indexOf('\r') >= 0
                || rawCookie.indexOf('\n') >= 0) {
            return false;
        }
        String pair = rawCookie;
        String attrs = "";
        int semi = rawCookie.indexOf(';');
        if (semi >= 0) {
            pair = rawCookie.substring(0, semi);
            attrs = rawCookie.substring(semi + 1);
        }
        int eq = pair.indexOf('=');
        if (eq <= 0) return false;
        String name = pair.substring(0, eq).trim();
        String value = pair.substring(eq + 1);
        if (name.isEmpty() || !safe(name)) return false;
        String path = attrValue(attrs, "path");
        if (path == null || path.isEmpty() || path.charAt(0) != '/') path = "/";
        boolean hasDomain = attrValue(attrs, "domain") != null;
        boolean deleting = value.trim().isEmpty() || maxAgeZero(attrs);
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            if (!deleting) {
                if (hasDomain) {
                    expireHostOnly(cm, BASE, name, path);
                    expireHostOnly(cm, LOGIN, name, path);
                }
                expireDomain(cm, name, path);
            }
            cm.setCookie(url, rawCookie);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Сохраняет новый aupd_token в CookieManager и снимок. */
    static boolean storeToken(String token) {
        if (!Api.usable(token) || !safe(token)) return false;
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            storeTokenInternal(cm, token);
            cm.flush();
            save();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void storeTokenInternal(CookieManager cm, String token) {
        if (!Api.usable(token) || !safe(token)) return;
        expireVariants(cm, "aupd_token", "/");
        setSchoolCookie(cm, "aupd_token", token);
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
            applySetCookie(url, sb.toString());
            n++;
        }
        cm.flush();
        save();
        return n;
    }
}
