package com.general000.griddeck.ext.alerts.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.general000.griddeck.ext.alerts.model.AlertRecord;
import com.google.gson.Gson;

/**
 * Pure-Java asynchronous-safe HTTP Webhook dispatcher with strict URL scheme validation
 * and multi-platform payload templates ({@code generic}, {@code discord}, {@code feishu}, {@code dingtalk}).
 */
public interface WebhookDispatcher {

    int TIMEOUT_MS = 5000;
    int MAX_URL_LENGTH = 2048;

    Set<String> VALID_TEMPLATES = Collections.unmodifiableSet(
        new LinkedHashSet<String>(Arrays.asList("generic", "discord", "feishu", "dingtalk")));

    /**
     * Dispatches an alert record to the configured webhook URL using the specified template.
     * Implementations MUST never throw uncaught exceptions and MUST return
     * {@code { ok: boolean, statusCode: int, message: String }}.
     */
    Map<String, Object> dispatch(String url, String template, AlertRecord record);

    static WebhookDispatcher defaultHttp() {
        return new HttpWebhookDispatcher();
    }

    /**
     * Strictly validates a Webhook URL.
     * Permits {@code https://} with a non-empty host OR loopback {@code http://127.0.0.1} / {@code http://localhost}
     * (and IPv6 loopback {@code http://[::1]}). Rejects external plaintext {@code http://} and non-HTTP schemes.
     *
     * @return trimmed valid URL
     * @throws IllegalArgumentException if the URL is invalid or violates the transport security policy
     */
    static String validateWebhookUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("Webhook URL 不能为空");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > MAX_URL_LENGTH) {
            throw new IllegalArgumentException("Webhook URL 长度不能超过 " + MAX_URL_LENGTH + " 字符");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= 0x20 || ch == 0x7F) {
                throw new IllegalArgumentException("Webhook URL 不能包含空白或控制字符");
            }
        }
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Webhook URL 格式无效: " + e.getMessage());
        }
        String scheme = uri.getScheme();
        if (scheme == null || scheme.isEmpty()) {
            throw new IllegalArgumentException("Webhook URL 缺少协议头（仅支持 https:// 或本机回环 http://）");
        }
        String host = uri.getHost();
        if (host == null || host.isEmpty()) {
            throw new IllegalArgumentException("Webhook URL 缺少有效主机名");
        }
        if ("http".equalsIgnoreCase(scheme)) {
            boolean loopback = "127.0.0.1".equals(host)
                || "localhost".equalsIgnoreCase(host)
                || "::1".equals(host)
                || "[::1]".equals(host);
            if (!loopback) {
                throw new IllegalArgumentException(
                    "外部 Webhook 必须使用 https://（明文 http:// 仅允许本机回环 127.0.0.1 或 localhost）");
            }
        } else if (!"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("不支持的 Webhook 协议: " + scheme + "（仅允许 https 或本机回环 http）");
        }
        try {
            uri.toURL();
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("Webhook URL 无法解析: " + e.getMessage());
        }
        return trimmed;
    }

    static boolean isValidWebhookUrl(String rawUrl) {
        try {
            validateWebhookUrl(rawUrl);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String normalizeTemplateOrDefault(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "generic";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return VALID_TEMPLATES.contains(norm) ? norm : "generic";
    }

    static String validateTemplate(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "generic";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_TEMPLATES.contains(norm)) {
            throw new IllegalArgumentException(
                "不支持的 Webhook 模板: " + raw + "（允许: generic|discord|feishu|dingtalk）");
        }
        return norm;
    }

    /**
     * Builds the structured JSON payload map for the requested webhook template.
     */
    static Map<String, Object> buildPayloadMap(String template, AlertRecord record) {
        String tpl = normalizeTemplateOrDefault(template);
        AlertRecord r = record != null ? record : new AlertRecord();
        String sev = (r.severity != null && !r.severity.isEmpty()) ? r.severity : "warn";
        String title = r.title != null ? r.title : "";
        String message = r.message != null ? r.message : "";
        String metric = r.metric != null ? r.metric : "";

        if ("discord".equals(tpl)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("content", formatPlainSummary(sev, title, message));
            return out;
        }
        if ("feishu".equals(tpl)) {
            Map<String, Object> content = new LinkedHashMap<String, Object>();
            content.put("text", formatPlainSummary(sev, title, message));
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("msg_type", "text");
            out.put("content", content);
            return out;
        }
        if ("dingtalk".equals(tpl)) {
            Map<String, Object> text = new LinkedHashMap<String, Object>();
            text.put("content", formatPlainSummary(sev, title, message));
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("msgtype", "text");
            out.put("text", text);
            return out;
        }

        // generic JSON template
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("source", "griddeck");
        out.put("severity", sev);
        out.put("title", title);
        out.put("message", message);
        out.put("metric", metric);
        out.put("value", Double.valueOf(r.value));
        out.put("threshold", Double.valueOf(r.threshold));
        out.put("ts", Long.valueOf(r.ts));
        return out;
    }

    static String formatPayloadJson(String template, AlertRecord record) {
        return HttpWebhookDispatcher.GSON.toJson(buildPayloadMap(template, record));
    }

    static String formatPlainSummary(String severity, String title, String message) {
        String sevUpper = severity != null ? severity.toUpperCase(Locale.ROOT) : "WARN";
        StringBuilder sb = new StringBuilder();
        sb.append("[GridDeck/").append(sevUpper).append("] ");
        if (title != null && !title.isEmpty()) {
            sb.append(title);
        }
        if (message != null && !message.isEmpty()) {
            if (title != null && !title.isEmpty()) {
                sb.append(" - ");
            }
            sb.append(message);
        }
        return sb.toString();
    }

    /**
     * Default pure-Java {@link HttpURLConnection} Webhook implementation with 5000ms connect/read timeouts.
     */
    final class HttpWebhookDispatcher implements WebhookDispatcher {

        static final Gson GSON = new Gson();
        private final int connectTimeoutMs;
        private final int readTimeoutMs;

        public HttpWebhookDispatcher() {
            this(TIMEOUT_MS, TIMEOUT_MS);
        }

        public HttpWebhookDispatcher(int connectTimeoutMs, int readTimeoutMs) {
            this.connectTimeoutMs = Math.max(500, connectTimeoutMs);
            this.readTimeoutMs = Math.max(500, readTimeoutMs);
        }

        @Override
        public Map<String, Object> dispatch(String url, String template, AlertRecord record) {
            String validUrl;
            try {
                validUrl = WebhookDispatcher.validateWebhookUrl(url);
            } catch (IllegalArgumentException e) {
                return result(false, 0, e.getMessage());
            }

            String jsonBody = WebhookDispatcher.formatPayloadJson(template, record);
            byte[] bodyBytes = jsonBody.getBytes(StandardCharsets.UTF_8);

            HttpURLConnection conn = null;
            try {
                URL target = new URL(validUrl);
                String h = target.getHost();
                boolean isLoopback = "127.0.0.1".equals(h)
                    || "localhost".equalsIgnoreCase(h)
                    || "::1".equals(h)
                    || "[::1]".equals(h);
                conn = (HttpURLConnection) (isLoopback
                    ? target.openConnection(java.net.Proxy.NO_PROXY)
                    : target.openConnection());
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(connectTimeoutMs);
                conn.setReadTimeout(readTimeoutMs);
                conn.setInstanceFollowRedirects(false);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setRequestProperty("User-Agent", "GridDeck-GTNH-Alerts/2.0");
                conn.setFixedLengthStreamingMode(bodyBytes.length);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bodyBytes);
                    os.flush();
                }

                int status = conn.getResponseCode();
                InputStream respStream = (status >= 200 && status < 400)
                    ? conn.getInputStream()
                    : conn.getErrorStream();
                String snippet = readSnippet(respStream, 256);

                boolean ok = status >= 200 && status < 300;
                String msg = ok
                    ? ("HTTP " + status + " OK")
                    : ("HTTP " + status + (snippet.isEmpty() ? "" : ": " + snippet));
                return result(ok, status, msg);
            } catch (Exception e) {
                String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                return result(false, 0, "Webhook 发送失败: " + errMsg);
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }

        private static Map<String, Object> result(boolean ok, int statusCode, String message) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("ok", Boolean.valueOf(ok));
            m.put("statusCode", Integer.valueOf(statusCode));
            m.put("message", message != null ? message : "");
            return m;
        }

        private static String readSnippet(InputStream in, int maxChars) {
            if (in == null) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                char[] buf = new char[128];
                int n;
                while ((n = br.read(buf)) >= 0 && sb.length() < maxChars) {
                    int take = Math.min(n, maxChars - sb.length());
                    sb.append(buf, 0, take);
                }
            } catch (IOException ignored) {
                // ignore response body drain error
            }
            return sb.toString().trim();
        }
    }
}
