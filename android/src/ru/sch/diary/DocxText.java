package ru.sch.diary;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Достаёт обычный текст из .docx без офисных приложений и сторонних
 * библиотек: docx — это zip, а текст лежит в word/document.xml.
 */
final class DocxText {

    private DocxText() {
    }

    static String extract(File file) throws IOException {
        if (file == null) throw new IOException("файл не найден");
        InputStream raw = new FileInputStream(file);
        try {
            return extract(raw, file.getName());
        } finally {
            try { raw.close(); } catch (Exception ignored) { }
        }
    }

    static String extract(InputStream in, String name) throws IOException {
        ZipInputStream zip = new ZipInputStream(in);
        ZipEntry entry;
        byte[] buffer = new byte[8192];
        while ((entry = zip.getNextEntry()) != null) {
            String entryName = entry.getName();
            if (entryName != null && (entryName.equals("word/document.xml")
                    || entryName.endsWith("/word/document.xml"))) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                int n;
                while ((n = zip.read(buffer)) > 0) out.write(buffer, 0, n);
                String xml = new String(out.toByteArray(), StandardCharsets.UTF_8);
                String text = parseDocument(xml);
                if (text.isEmpty()) {
                    throw new IOException("в документе нет текста");
                }
                return text;
            }
        }
        throw new IOException("файл не похож на .docx");
    }

    /** Разбор word/document.xml: абзацы, w:t, табуляция и разрывы строк. */
    static String parseDocument(String xml) {
        if (xml == null || xml.isEmpty()) return "";
        StringBuilder out = new StringBuilder(Math.min(xml.length(), 20000));
        int i = 0;
        int len = xml.length();
        while (i < len) {
            int lt = xml.indexOf('<', i);
            if (lt < 0) break;
            if (xml.startsWith("<!--", lt)) {
                int end = xml.indexOf("-->", lt + 4);
                i = end < 0 ? len : end + 3;
                continue;
            }
            if (xml.startsWith("<![CDATA[", lt)) {
                int end = xml.indexOf("]]>", lt + 9);
                if (end < 0) break;
                i = end + 3;
                continue;
            }
            int gt = tagEnd(xml, lt);
            if (gt < 0) break;
            String tag = xml.substring(lt + 1, gt).trim();
            if (tag.startsWith("?")) {
                i = gt + 1;
                continue;
            }
            boolean closing = tag.startsWith("/");
            boolean selfClosing = tag.endsWith("/");
            String body = closing ? tag.substring(1).trim() : tag;
            if (selfClosing && body.endsWith("/")) {
                body = body.substring(0, body.length() - 1).trim();
            }
            String local = localName(body);

            if (!closing && "t".equals(local) && !selfClosing) {
                int textEnd = xml.indexOf("</", gt + 1);
                if (textEnd < 0) break;
                int nextGt = tagEnd(xml, textEnd);
                if (nextGt < 0) break;
                String closeName = localName(xml.substring(textEnd + 2, nextGt));
                if ("t".equals(closeName)) {
                    out.append(decodeEntities(xml.substring(gt + 1, textEnd)));
                    i = nextGt + 1;
                    continue;
                }
            } else if (!closing && ("br".equals(local) || "cr".equals(local))) {
                out.append('\n');
            } else if (!closing && "tab".equals(local)) {
                out.append('\t');
            } else if (!closing && "p".equals(local)) {
                // Начало абзаца: если предыдущий текст не кончился переводом
                // строки, добавим его при закрытии абзаца.
            } else if (closing && "p".equals(local)) {
                trimTrailingSpaces(out);
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
                    out.append('\n');
                }
            }
            i = gt + 1;
        }
        return cleanup(out.toString());
    }

    private static int tagEnd(String xml, int lt) {
        boolean quote = false;
        char q = 0;
        for (int i = lt + 1; i < xml.length(); i++) {
            char c = xml.charAt(i);
            if (quote) {
                if (c == q) quote = false;
            } else if (c == '"' || c == '\'') {
                quote = true;
                q = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static String localName(String tag) {
        if (tag == null) return "";
        int start = 0;
        while (start < tag.length() && tag.charAt(start) == '/') start++;
        while (start < tag.length() && Character.isWhitespace(tag.charAt(start))) start++;
        int end = start;
        while (end < tag.length() && !Character.isWhitespace(tag.charAt(end))
                && tag.charAt(end) != '/') end++;
        String name = tag.substring(start, end);
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    private static void trimTrailingSpaces(StringBuilder b) {
        while (b.length() > 0) {
            char c = b.charAt(b.length() - 1);
            if (c != ' ' && c != '\t') break;
            b.setLength(b.length() - 1);
        }
    }

    private static String cleanup(String raw) {
        String s = raw.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder out = new StringBuilder(s.length());
        int blank = 0;
        int lineStart = 0;
        int n = s.length();
        for (int i = 0; i <= n; i++) {
            if (i == n || s.charAt(i) == '\n') {
                int end = i;
                while (end > lineStart && (s.charAt(end - 1) == ' '
                        || s.charAt(end - 1) == '\t')) end--;
                String line = s.substring(lineStart, end);
                if (line.trim().isEmpty()) {
                    blank++;
                    if (blank <= 1 && out.length() > 0) out.append('\n');
                } else {
                    blank = 0;
                    out.append(line);
                    if (i < n) out.append('\n');
                }
                lineStart = i + 1;
            }
        }
        while (out.length() > 0 && (out.charAt(out.length() - 1) == '\n'
                || out.charAt(out.length() - 1) == ' ')) {
            out.setLength(out.length() - 1);
        }
        return out.toString();
    }

    private static String decodeEntities(String s) {
        if (s.indexOf('&') < 0) return s;
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '&') {
                out.append(c);
                continue;
            }
            int semi = s.indexOf(';', i + 1);
            if (semi < 0 || semi - i > 12) {
                out.append(c);
                continue;
            }
            String ent = s.substring(i + 1, semi);
            if (ent.startsWith("#x") || ent.startsWith("#X")) {
                try {
                    out.appendCodePoint(Integer.parseInt(ent.substring(2), 16));
                    i = semi;
                    continue;
                } catch (Exception ignored) { }
            } else if (ent.startsWith("#")) {
                try {
                    out.appendCodePoint(Integer.parseInt(ent.substring(1)));
                    i = semi;
                    continue;
                } catch (Exception ignored) { }
            } else if ("amp".equals(ent)) {
                out.append('&');
            } else if ("lt".equals(ent)) {
                out.append('<');
            } else if ("gt".equals(ent)) {
                out.append('>');
            } else if ("quot".equals(ent)) {
                out.append('"');
            } else if ("apos".equals(ent)) {
                out.append('\'');
            } else if ("nbsp".equals(ent)) {
                out.append('\u00A0');
            } else {
                out.append(c);
                continue;
            }
            i = semi;
        }
        return out.toString();
    }
}
