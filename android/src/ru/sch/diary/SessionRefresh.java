package ru.sch.diary;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Продление сессии МЭШ по долгоживущим cookies входа (как refresh.sh в
 * MESHFOSS). aupd_token живёт около суток, а cookies входа (Ltpatoken2,
 * session-cookie и т.п.) — намного дольше. Когда токен истёк или вот-вот
 * истечёт, проходим OAuth заново:
 *
 *   1. GET school.mos.ru/v3/auth/sudir/login — Location на OAuth login.mos.ru;
 *   2. несколько редиректов login.mos.ru/sps/oauth/ae?... (с HTML-формой);
 *   3. callback school.mos.ru/v3/auth/sudir/callback — в Set-Cookie
 *      приходит свежий aupd_token.
 *
 * Если OAuth не сработал, пробуем /v2/token/refresh?roleId=1&subsystem=2.
 * Set-Cookie применяются к CookieManager с настоящим URL и Domain/Path:
 * school- и login-куки не смешиваются, заголовок не пухнет от дублей.
 */
final class SessionRefresh {

    private static final String SCHOOL = "https://school.mos.ru";
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/156.0.0.0 Mobile Safari/537.36";
    private static final String HTML_ACCEPT =
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";
    private static final String JSON_ACCEPT = "application/json, text/plain, */*";
    private static final Pattern OAUTH_URL =
            Pattern.compile("https://login\\.mos\\.ru/sps/oauth/ae[^\"'<>\\s]*");
    private static final Pattern CALLBACK_URL =
            Pattern.compile("https://school\\.mos\\.ru/v3/auth/sudir/callback\\?[^\"'<>\\s]*");
    private static final Pattern JWT =
            Pattern.compile("eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}");
    private static final Pattern JSON_TOKEN =
            Pattern.compile("\"(?:token|access_token|accessToken|auth_token|authToken)\""
                    + "\\s*:\\s*\"([^\"]{16,})\"");
    private static final int MAX_REDIRECT_HOPS = 8;
    private static final int MAX_CALLBACK_HOPS = 3;

    private SessionRefresh() {}

    private static final class Response {
        final String url;
        final String location;
        final String body;

        Response(String url, String location, String body) {
            this.url = url;
            this.location = location;
            this.body = body;
        }
    }

    /** Отдельные наборы cookies для school и login, как в браузере. */
    private static final class Jar {
        final Map<String, String> school;
        final Map<String, String> login;

        Jar(Map<String, String> school, Map<String, String> login) {
            this.school = school;
            this.login = login;
        }

        Map<String, String> forUrl(String url) {
            if (isHost(url, "login.mos.ru")) return login;
            if (isHost(url, "school.mos.ru")) return school;
            Map<String, String> both = new LinkedHashMap<>(login);
            both.putAll(school);
            return both;
        }

        String token(String oldToken) {
            String t = school.get("aupd_token");
            if (!Api.usable(t)) t = login.get("aupd_token");
            if (Api.usable(t) && !t.equals(oldToken)) return t;
            return null;
        }
    }

    private static boolean isHost(String url, String host) {
        try {
            String h = new URL(url).getHost();
            return h != null && h.equalsIgnoreCase(host);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean domainMatches(String domain, String host) {
        if (domain == null || domain.isEmpty()) return false;
        String d = domain.toLowerCase(Locale.ROOT);
        if (d.startsWith(".")) d = d.substring(1);
        return host.equals(d) || host.endsWith("." + d);
    }

    /**
     * Пробует получить свежий aupd_token. Возвращает его или null.
     * Обновлённые cookies (включая ротацию Ltpatoken2/session-cookie)
     * применяет к CookieManager.
     */
    static String refresh(String oldToken) {
        String old = oldToken == null ? "" : oldToken;
        Map<String, String> school = Cookies.schoolMap();
        Map<String, String> login = Cookies.loginMap();
        if (school.isEmpty() && login.isEmpty()) return null;
        // Без старого aupd_token OAuth имеет смысл только если остались
        // долгоживущие cookies входа (например, WebView потерял только токен).
        if (old.isEmpty() && !hasLoginCookies(school) && !hasLoginCookies(login)) {
            return null;
        }
        if (!old.isEmpty() && !school.containsKey("aupd_token")) {
            school.put("aupd_token", old);
        }

        Jar jar = new Jar(school, login);
        String fresh = refreshViaOauth(jar, old);
        if (fresh == null) fresh = refreshViaEndpoint(jar, old);
        if (Api.usable(fresh) && !fresh.equals(old)) return fresh;
        return null;
    }

    private static boolean hasLoginCookies(Map<String, String> jar) {
        return jar.containsKey("Ltpatoken2")
                || jar.containsKey("session-cookie")
                || jar.containsKey("user_login")
                || jar.containsKey("obr_id")
                || jar.containsKey("JSESSIONID");
    }

    private static String refreshViaOauth(Jar jar, String oldToken) {
        try {
            Response first = get(jar, SCHOOL + "/v3/auth/sudir/login",
                    SCHOOL + "/", HTML_ACCEPT, oldToken, false);
            String next = location(first);
            if (!isHost(next, "login.mos.ru")) {
                String html = oauthUrlFromHtml(first.body);
                if (html != null) next = html;
            }
            if (next == null) return null;

            String referer = SCHOOL + "/";
            int hops = 0;
            while (next != null && !isCallback(next) && hops < MAX_REDIRECT_HOPS) {
                Response r = get(jar, next, referer, HTML_ACCEPT, oldToken, false);
                referer = r.url;
                String loc = location(r);
                if (loc == null) loc = oauthUrlFromHtml(r.body);
                next = loc;
                hops++;
            }
            if (!isCallback(next)) return null;

            String callbackUrl = next;
            String callbackReferer = referer;
            int callbackHops = 0;
            while (callbackUrl != null && callbackHops < MAX_CALLBACK_HOPS) {
                Response cb = get(jar, callbackUrl, callbackReferer,
                        HTML_ACCEPT, oldToken, false);
                String fresh = jar.token(oldToken);
                if (fresh != null) return fresh;
                String loc = location(cb);
                if (loc == null || loc.equals(callbackUrl)) break;
                callbackReferer = cb.url;
                callbackUrl = loc;
                callbackHops++;
            }
            return jar.token(oldToken);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String refreshViaEndpoint(Jar jar, String oldToken) {
        try {
            // Как в MESHFOSS/refresh: семейный API продлевает токен ролью 1
            // и подсистемой 2 (familyweb).
            Response r = get(jar, SCHOOL + "/v2/token/refresh?roleId=1"
                            + "&subsystem=2", SCHOOL + "/", JSON_ACCEPT, oldToken, true);
            String fresh = jar.token(oldToken);
            if (fresh != null) return fresh;

            fresh = tokenFromUrl(r.location);
            if (fresh == null) fresh = extractToken(r.body);
            if (fresh != null && Api.usable(fresh) && !fresh.equals(oldToken)) {
                // Токен пришёл не в Set-Cookie — сохраняем его сами.
                Cookies.storeToken(fresh);
                return fresh;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String location(Response r) {
        if (r == null || r.location == null || r.location.isEmpty()) return null;
        return resolve(r.url, r.location);
    }

    private static String oauthUrlFromHtml(String html) {
        if (html == null || html.isEmpty()) return null;
        Matcher m = OAUTH_URL.matcher(html);
        return m.find() ? m.group().replace("&amp;", "&") : null;
    }

    private static Response get(Jar jar, String url, String referer,
                                String accept, String token, boolean apiHeaders)
            throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setRequestMethod("GET");
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept", accept);
            c.setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8");
            if (referer != null && !referer.isEmpty()) {
                c.setRequestProperty("Referer", referer);
            }
            String ck = cookieHeader(jar, url);
            if (!ck.isEmpty()) c.setRequestProperty("Cookie", ck);
            if (apiHeaders) {
                c.setRequestProperty("X-Mes-RoleId", "1");
                c.setRequestProperty("X-mes-subsystem", "familyweb");
                if (Api.usable(token)) {
                    c.setRequestProperty("Authorization", "Bearer " + token);
                    c.setRequestProperty("Auth-Token", token);
                }
            }
            c.getResponseCode();
            captureCookies(jar, url, c);
            String location = c.getHeaderField("Location");
            InputStream in = null;
            try {
                in = c.getInputStream();
            } catch (Exception e) {
                in = c.getErrorStream();
            }
            String body = readLimited(in, 131072);
            return new Response(url, location, body);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String cookieHeader(Jar jar, String url) {
        Map<String, String> all = new LinkedHashMap<>(jar.forUrl(url));
        if (!all.containsKey("auth_flag")) all.put("auth_flag", "main");
        if (!all.containsKey("subsystem_id")) all.put("subsystem_id", "2");
        if (!all.containsKey("aupd_current_role")) all.put("aupd_current_role", "2:2");
        return Cookies.headerOf(all);
    }

    private static void captureCookies(Jar jar, String requestUrl,
                                       HttpURLConnection c) {
        try {
            for (Map.Entry<String, List<String>> e : c.getHeaderFields().entrySet()) {
                String key = e.getKey();
                if (key == null || !"Set-Cookie".equalsIgnoreCase(key)) continue;
                List<String> values = e.getValue();
                if (values == null) continue;
                for (String raw : values) {
                    if (raw == null || raw.trim().isEmpty()) continue;
                    Cookies.applySetCookie(requestUrl, raw);
                    applyToJar(jar, requestUrl, raw);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void applyToJar(Jar jar, String requestUrl, String raw) {
        String pair = raw;
        String attrs = "";
        int semi = raw.indexOf(';');
        if (semi >= 0) {
            pair = raw.substring(0, semi);
            attrs = raw.substring(semi + 1);
        }
        int eq = pair.indexOf('=');
        if (eq <= 0) return;
        String name = pair.substring(0, eq).trim();
        String value = pair.substring(eq + 1).trim();
        if (name.isEmpty()) return;

        String domain = attrValue(attrs, "domain");
        boolean toSchool;
        boolean toLogin;
        if (domain == null) {
            toSchool = isHost(requestUrl, "school.mos.ru");
            toLogin = isHost(requestUrl, "login.mos.ru");
        } else {
            toSchool = domainMatches(domain, "school.mos.ru");
            toLogin = domainMatches(domain, "login.mos.ru");
        }
        if (toSchool) put(jar.school, name, value);
        if (toLogin) put(jar.login, name, value);
    }

    private static void put(Map<String, String> map, String name, String value) {
        if (value == null || value.isEmpty()) map.remove(name);
        else map.put(name, value);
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

    private static String readLimited(InputStream in, int limit) {
        if (in == null) return "";
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (bos.size() < limit && (n = in.read(buf)) > 0) {
                bos.write(buf, 0, Math.min(n, limit - bos.size()));
            }
            return new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    private static String resolve(String base, String location) {
        try {
            return new URL(new URL(base), location).toString();
        } catch (Exception e) {
            return location;
        }
    }

    private static boolean isCallback(String url) {
        if (!isHost(url, "school.mos.ru")) return false;
        try {
            URL u = new URL(url);
            if (!u.getPath().endsWith("/v3/auth/sudir/callback")) return false;
            String query = u.getQuery();
            if (query == null) return false;
            for (String part : query.split("&")) {
                if (part.startsWith("code=") && part.length() > 5) return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static String extractToken(String text) {
        if (text == null) return null;
        String s = text.trim();
        if (s.isEmpty()) return null;
        Matcher m = JSON_TOKEN.matcher(s);
        if (m.find()) {
            String t = m.group(1).trim();
            if (Api.usable(t)) return t;
        }
        m = JWT.matcher(s);
        if (m.find()) return m.group();
        if (s.length() >= 20 && s.length() <= 4096 && !s.contains(" ")
                && !s.contains("\n") && !s.contains("<")) {
            try {
                String dec = URLDecoder.decode(s, "UTF-8");
                if (Api.usable(dec) && !dec.equals(s)) return dec;
            } catch (Exception ignored) {
            }
            if (Api.usable(s)) return s;
        }
        return null;
    }

    private static String tokenFromUrl(String url) {
        if (url == null || url.isEmpty()) return null;
        try {
            String u = url;
            int hash = u.indexOf('#');
            if (hash >= 0) {
                String frag = u.substring(hash + 1);
                if (Api.usable(frag)) return frag;
                u = u.substring(0, hash);
            }
            int q = u.indexOf('?');
            if (q < 0) return null;
            for (String part : u.substring(q + 1).split("&")) {
                int eq = part.indexOf('=');
                if (eq <= 0) continue;
                String k = part.substring(0, eq).toLowerCase(Locale.ROOT);
                if (!k.equals("token") && !k.equals("access_token")
                        && !k.equals("auth_token")) continue;
                String v = URLDecoder.decode(part.substring(eq + 1), "UTF-8");
                if (Api.usable(v)) return v;
                String nested = extractToken(v);
                if (nested != null) return nested;
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}
