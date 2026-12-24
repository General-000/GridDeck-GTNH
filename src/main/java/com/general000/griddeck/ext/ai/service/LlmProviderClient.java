package com.general000.griddeck.ext.ai.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.general000.griddeck.core.util.OutboundUrlGuard;
import com.general000.griddeck.ext.ai.model.AiProfile;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Pure-Java multi-protocol LLM provider client supporting {@code openai}, {@code gemini},
 * and {@code anthropic} wire protocols over strict transport-validated HTTP/HTTPS endpoints.
 */
public interface LlmProviderClient {

    String PROTOCOL_OPENAI = "openai";
    String PROTOCOL_GEMINI = "gemini";
    String PROTOCOL_ANTHROPIC = "anthropic";

    Set<String> VALID_PROTOCOLS = Collections.unmodifiableSet(
        new LinkedHashSet<String>(Arrays.asList(PROTOCOL_OPENAI, PROTOCOL_GEMINI, PROTOCOL_ANTHROPIC)));

    int DEFAULT_CONNECT_TIMEOUT_MS = 15_000;
    int DEFAULT_READ_TIMEOUT_MS = 35_000;
    int MAX_URL_LENGTH = 2048;
    int MAX_RESPONSE_CHARS = 524_288;

    final class LlmMessage {
        public final String role; // "user" | "assistant" | "system"
        public final String content;

        public LlmMessage(String role, String content) {
            this.role = role != null ? role : "user";
            this.content = content != null ? content : "";
        }
    }

    final class LlmResult {
        public final boolean ok;
        public final String provider;
        public final String model;
        public final String content;
        public final String errorMessage;
        public final int statusCode;
        public final long latencyMs;

        public LlmResult(boolean ok, String provider, String model, String content,
            String errorMessage, int statusCode, long latencyMs) {
            this.ok = ok;
            this.provider = provider != null ? provider : "";
            this.model = model != null ? model : "";
            this.content = content != null ? content : "";
            this.errorMessage = errorMessage != null ? errorMessage : "";
            this.statusCode = statusCode;
            this.latencyMs = Math.max(0L, latencyMs);
        }

        public static LlmResult ok(String provider, String model, String content, int statusCode, long latencyMs) {
            return new LlmResult(true, provider, model, content, "", statusCode, latencyMs);
        }

        public static LlmResult fail(String provider, String model, String errorMessage, int statusCode, long latencyMs) {
            return new LlmResult(false, provider, model, "", errorMessage, statusCode, latencyMs);
        }
    }

    /**
     * Executes a single chat completion call against the specified provider profile.
     * Implementations MUST never throw uncaught exceptions.
     */
    LlmResult complete(AiProfile profile, String apiKey, String systemPrompt, List<LlmMessage> messages);

    /**
     * Executes a chat completion call with explicit SSRF allowlist &amp; GridDeck server port context.
     */
    default LlmResult complete(AiProfile profile, String apiKey, String systemPrompt, List<LlmMessage> messages,
        Collection<String> allowedHosts, int serverPort) {
        return complete(profile, apiKey, systemPrompt, messages);
    }

    static LlmProviderClient defaultHttp() {
        return new HttpLlmProviderClient();
    }

    static String validateProtocol(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return PROTOCOL_OPENAI;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_PROTOCOLS.contains(norm)) {
            throw new IllegalArgumentException(
                "不支持的 AI 协议: " + raw + "（仅支持 openai|gemini|anthropic）");
        }
        return norm;
    }

    static String defaultBaseUrlForProtocol(String protocol) {
        String p = protocol != null ? protocol.trim().toLowerCase(Locale.ROOT) : PROTOCOL_OPENAI;
        if (PROTOCOL_GEMINI.equals(p)) {
            return "https://generativelanguage.googleapis.com/v1beta";
        }
        if (PROTOCOL_ANTHROPIC.equals(p)) {
            return "https://api.anthropic.com";
        }
        return "https://api.openai.com/v1";
    }

    static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        return "127.0.0.1".equals(host)
            || "localhost".equalsIgnoreCase(host)
            || "::1".equals(host)
            || "[::1]".equals(host);
    }

    /**
     * Strictly validates an LLM endpoint URL through {@link OutboundUrlGuard} (HTTPS-only by default,
     * DNS-resolved SSRF protection against loopback, RFC1918, CGNAT, metadata, and self-port).
     */
    static String validateBaseUrl(String rawUrl) {
        return validateBaseUrl(rawUrl, Collections.<String>emptyList(), 8090, null);
    }

    static String validateBaseUrl(String rawUrl, Collection<String> allowedHosts, int serverPort) {
        return validateBaseUrl(rawUrl, allowedHosts, serverPort, null);
    }

    static String validateBaseUrl(String rawUrl, Collection<String> allowedHosts, int serverPort,
        OutboundUrlGuard.DnsResolver dnsResolver) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("模型接口 Base URL 不能为空");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > MAX_URL_LENGTH) {
            throw new IllegalArgumentException("Base URL 长度不能超过 " + MAX_URL_LENGTH + " 字符");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch <= 0x20 || ch == 0x7F) {
                throw new IllegalArgumentException("Base URL 不能包含空白或控制字符");
            }
        }
        URI uri = dnsResolver != null
            ? OutboundUrlGuard.validateAndResolve(trimmed, allowedHosts, serverPort, dnsResolver)
            : OutboundUrlGuard.validateAndResolve(trimmed, allowedHosts, serverPort);
        String scheme = uri.getScheme();
        try {
            uri.toURL();
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("Base URL 无法解析: " + e.getMessage());
        }
        while (trimmed.endsWith("/") && scheme != null && trimmed.length() > scheme.length() + 3) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    static String resolveEndpointUrl(String protocol, String baseUrl, String model) {
        return resolveEndpointUrl(protocol, baseUrl, model, Collections.<String>emptyList(), 8090, null);
    }

    static String resolveEndpointUrl(String protocol, String baseUrl, String model,
        Collection<String> allowedHosts, int serverPort, OutboundUrlGuard.DnsResolver dnsResolver) {
        String validBase = validateBaseUrl(baseUrl, allowedHosts, serverPort, dnsResolver);
        String proto = validateProtocol(protocol);
        String lower = validBase.toLowerCase(Locale.ROOT);

        if (PROTOCOL_OPENAI.equals(proto)) {
            if (lower.endsWith("/chat/completions")) {
                return validBase;
            }
            return validBase + "/chat/completions";
        }
        if (PROTOCOL_GEMINI.equals(proto)) {
            if (validBase.contains(":generateContent")) {
                return validBase;
            }
            String cleanModel = model != null ? model.trim() : "";
            if (cleanModel.startsWith("models/")) {
                cleanModel = cleanModel.substring("models/".length());
            }
            String encodedModel;
            try {
                encodedModel = URLEncoder.encode(cleanModel, "UTF-8").replace("+", "%20");
            } catch (Exception e) {
                encodedModel = cleanModel;
            }
            if (lower.endsWith("/models")) {
                return validBase + "/" + encodedModel + ":generateContent";
            }
            if (lower.endsWith("/v1beta") || lower.endsWith("/v1")) {
                return validBase + "/models/" + encodedModel + ":generateContent";
            }
            return validBase + "/v1beta/models/" + encodedModel + ":generateContent";
        }
        // Anthropic
        if (lower.endsWith("/messages")) {
            return validBase;
        }
        if (lower.endsWith("/v1")) {
            return validBase + "/messages";
        }
        return validBase + "/v1/messages";
    }

    /**
     * Default pure-Java {@link HttpURLConnection} implementation supporting OpenAI, Gemini, and Anthropic.
     */
    final class HttpLlmProviderClient implements LlmProviderClient {

        private static final Gson GSON = new Gson();
        private static final JsonParser PARSER = new JsonParser();

        private final int maxConnectTimeoutMs;
        private final int defaultReadTimeoutMs;
        private final boolean allowLoopbackForTests;
        private final OutboundUrlGuard.DnsResolver dnsResolver;

        public HttpLlmProviderClient() {
            this(DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS, false, null);
        }

        public HttpLlmProviderClient(int maxConnectTimeoutMs, int defaultReadTimeoutMs) {
            this(maxConnectTimeoutMs, defaultReadTimeoutMs, false, null);
        }

        public HttpLlmProviderClient(int maxConnectTimeoutMs, int defaultReadTimeoutMs,
            boolean allowLoopbackForTests) {
            this(maxConnectTimeoutMs, defaultReadTimeoutMs, allowLoopbackForTests, null);
        }

        public HttpLlmProviderClient(int maxConnectTimeoutMs, int defaultReadTimeoutMs,
            boolean allowLoopbackForTests, OutboundUrlGuard.DnsResolver dnsResolver) {
            this.maxConnectTimeoutMs = Math.max(500, maxConnectTimeoutMs);
            this.defaultReadTimeoutMs = Math.max(1000, defaultReadTimeoutMs);
            this.allowLoopbackForTests = allowLoopbackForTests;
            this.dnsResolver = dnsResolver;
        }

        @Override
        public LlmResult complete(AiProfile profile, String apiKey, String systemPrompt, List<LlmMessage> messages) {
            return complete(profile, apiKey, systemPrompt, messages, Collections.<String>emptyList(), 8090);
        }

        @Override
        public LlmResult complete(AiProfile profile, String apiKey, String systemPrompt, List<LlmMessage> messages,
            Collection<String> allowedHosts, int serverPort) {
            long startNs = System.nanoTime();
            if (profile == null) {
                return LlmResult.fail("", "", "AI Profile 不能为空", 0, elapsedMs(startNs));
            }
            String protocol;
            String model = profile.model != null ? profile.model.trim() : "";
            String providerLabel = profile.protocol != null ? profile.protocol.trim().toLowerCase(Locale.ROOT) : PROTOCOL_OPENAI;
            String endpointUrl;
            try {
                protocol = LlmProviderClient.validateProtocol(profile.protocol);
                providerLabel = protocol;
                if (model.isEmpty()) {
                    return LlmResult.fail(providerLabel, "", "模型名称 model 不能为空", 0, elapsedMs(startNs));
                }
                String rawBase = (profile.baseUrl != null && !profile.baseUrl.trim().isEmpty())
                    ? profile.baseUrl
                    : LlmProviderClient.defaultBaseUrlForProtocol(protocol);
                Collection<String> effAllowed = allowedHosts;
                int effPort = serverPort;
                if (allowLoopbackForTests) {
                    List<String> merged = new ArrayList<String>();
                    if (allowedHosts != null) {
                        merged.addAll(allowedHosts);
                    }
                    merged.add("127.0.0.1");
                    merged.add("localhost");
                    merged.add("::1");
                    effAllowed = merged;
                    effPort = 0;
                }
                endpointUrl = LlmProviderClient.resolveEndpointUrl(
                    protocol, rawBase, model, effAllowed, effPort, dnsResolver);
            } catch (RuntimeException e) {
                return LlmResult.fail(providerLabel, model, scrubSecret(e.getMessage(), apiKey), 0, elapsedMs(startNs));
            }

            String requestJson;
            try {
                requestJson = buildRequestJson(protocol, model, systemPrompt, messages);
            } catch (Exception e) {
                return LlmResult.fail(providerLabel, model, "请求体构造失败: " + e.getMessage(), 0, elapsedMs(startNs));
            }

            int readTimeoutMs = profile.timeoutSec > 0
                ? Math.max(2000, Math.min(120_000, profile.timeoutSec * 1000))
                : defaultReadTimeoutMs;
            int connectTimeoutMs = Math.min(maxConnectTimeoutMs, readTimeoutMs);

            byte[] bodyBytes = requestJson.getBytes(StandardCharsets.UTF_8);
            HttpURLConnection conn = null;
            try {
                URL target = new URL(endpointUrl);
                boolean loopback = LlmProviderClient.isLoopbackHost(target.getHost());
                conn = (HttpURLConnection) (loopback
                    ? target.openConnection(Proxy.NO_PROXY)
                    : target.openConnection());
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(connectTimeoutMs);
                conn.setReadTimeout(readTimeoutMs);
                conn.setInstanceFollowRedirects(false);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("User-Agent", "GridDeck-GTNH-AI/2.6");

                String cleanKey = apiKey != null ? apiKey.trim() : "";
                if (PROTOCOL_OPENAI.equals(protocol)) {
                    if (!cleanKey.isEmpty()) {
                        conn.setRequestProperty("Authorization", "Bearer " + cleanKey);
                    }
                } else if (PROTOCOL_GEMINI.equals(protocol)) {
                    if (!cleanKey.isEmpty()) {
                        conn.setRequestProperty("x-goog-api-key", cleanKey);
                    }
                } else if (PROTOCOL_ANTHROPIC.equals(protocol)) {
                    if (!cleanKey.isEmpty()) {
                        conn.setRequestProperty("x-api-key", cleanKey);
                    }
                    conn.setRequestProperty("anthropic-version", "2023-06-01");
                }

                conn.setFixedLengthStreamingMode(bodyBytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bodyBytes);
                    os.flush();
                }

                int status = conn.getResponseCode();
                InputStream stream = (status >= 200 && status < 400)
                    ? conn.getInputStream()
                    : conn.getErrorStream();
                String rawResp = readBounded(stream, MAX_RESPONSE_CHARS);

                if (status < 200 || status >= 300) {
                    String errDetail = scrubSecret(extractErrorMessage(rawResp), cleanKey);
                    String msg = "HTTP " + status + (errDetail.isEmpty() ? "" : ": " + errDetail);
                    return LlmResult.fail(providerLabel, model, msg, status, elapsedMs(startNs));
                }

                String text = parseResponseContent(protocol, rawResp);
                if (text == null || text.trim().isEmpty()) {
                    return LlmResult.fail(providerLabel, model,
                        "上游返回空内容 (HTTP " + status + ")", status, elapsedMs(startNs));
                }
                return LlmResult.ok(providerLabel, model, text.trim(), status, elapsedMs(startNs));
            } catch (Exception e) {
                String err = scrubSecret(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), apiKey);
                return LlmResult.fail(providerLabel, model, "请求失败: " + err, 0, elapsedMs(startNs));
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }

        private static String scrubSecret(String msg, String apiKey) {
            if (msg == null) return "";
            if (apiKey == null || apiKey.trim().isEmpty()) return msg;
            String k = apiKey.trim();
            if (k.length() < 4) return msg;
            return msg.replace(k, "[REDACTED]");
        }

        static String buildRequestJson(String protocol, String model, String systemPrompt, List<LlmMessage> messages) {
            List<LlmMessage> safeMsgs = messages != null ? messages : Collections.<LlmMessage>emptyList();
            String sys = systemPrompt != null ? systemPrompt.trim() : "";

            if (PROTOCOL_OPENAI.equals(protocol)) {
                Map<String, Object> body = new LinkedHashMap<String, Object>();
                body.put("model", model);
                List<Map<String, Object>> msgList = new ArrayList<Map<String, Object>>();
                if (!sys.isEmpty()) {
                    Map<String, Object> sm = new LinkedHashMap<String, Object>();
                    sm.put("role", "system");
                    sm.put("content", sys);
                    msgList.add(sm);
                }
                for (int i = 0; i < safeMsgs.size(); i++) {
                    LlmMessage m = safeMsgs.get(i);
                    if (m == null || m.content.trim().isEmpty()) continue;
                    String role = "assistant".equalsIgnoreCase(m.role) ? "assistant"
                        : ("system".equalsIgnoreCase(m.role) ? "system" : "user");
                    Map<String, Object> item = new LinkedHashMap<String, Object>();
                    item.put("role", role);
                    item.put("content", m.content);
                    msgList.add(item);
                }
                body.put("messages", msgList);
                body.put("temperature", Double.valueOf(0.4D));
                return GSON.toJson(body);
            }

            if (PROTOCOL_GEMINI.equals(protocol)) {
                Map<String, Object> body = new LinkedHashMap<String, Object>();
                if (!sys.isEmpty()) {
                    Map<String, Object> part = new LinkedHashMap<String, Object>();
                    part.put("text", sys);
                    Map<String, Object> sysInst = new LinkedHashMap<String, Object>();
                    sysInst.put("parts", Collections.singletonList(part));
                    body.put("system_instruction", sysInst);
                }
                List<Map<String, Object>> contents = new ArrayList<Map<String, Object>>();
                for (int i = 0; i < safeMsgs.size(); i++) {
                    LlmMessage m = safeMsgs.get(i);
                    if (m == null || m.content.trim().isEmpty()) continue;
                    if ("system".equalsIgnoreCase(m.role)) continue;
                    String role = "assistant".equalsIgnoreCase(m.role) ? "model" : "user";
                    Map<String, Object> part = new LinkedHashMap<String, Object>();
                    part.put("text", m.content);
                    Map<String, Object> entry = new LinkedHashMap<String, Object>();
                    entry.put("role", role);
                    entry.put("parts", Collections.singletonList(part));
                    contents.add(entry);
                }
                if (contents.isEmpty()) {
                    Map<String, Object> part = new LinkedHashMap<String, Object>();
                    part.put("text", "Hello");
                    Map<String, Object> entry = new LinkedHashMap<String, Object>();
                    entry.put("role", "user");
                    entry.put("parts", Collections.singletonList(part));
                    contents.add(entry);
                }
                body.put("contents", contents);
                Map<String, Object> genCfg = new LinkedHashMap<String, Object>();
                genCfg.put("temperature", Double.valueOf(0.4D));
                body.put("generationConfig", genCfg);
                return GSON.toJson(body);
            }

            // Anthropic Messages API
            Map<String, Object> body = new LinkedHashMap<String, Object>();
            body.put("model", model);
            body.put("max_tokens", Integer.valueOf(2048));
            if (!sys.isEmpty()) {
                body.put("system", sys);
            }
            List<Map<String, Object>> msgList = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < safeMsgs.size(); i++) {
                LlmMessage m = safeMsgs.get(i);
                if (m == null || m.content.trim().isEmpty()) continue;
                if ("system".equalsIgnoreCase(m.role)) continue;
                String role = "assistant".equalsIgnoreCase(m.role) ? "assistant" : "user";
                Map<String, Object> item = new LinkedHashMap<String, Object>();
                item.put("role", role);
                item.put("content", m.content);
                msgList.add(item);
            }
            if (msgList.isEmpty()) {
                Map<String, Object> item = new LinkedHashMap<String, Object>();
                item.put("role", "user");
                item.put("content", "Hello");
                msgList.add(item);
            }
            body.put("messages", msgList);
            body.put("temperature", Double.valueOf(0.4D));
            return GSON.toJson(body);
        }

        static String parseResponseContent(String protocol, String rawJson) {
            if (rawJson == null || rawJson.trim().isEmpty()) {
                return "";
            }
            JsonElement parsed;
            try {
                parsed = PARSER.parse(rawJson);
            } catch (Exception e) {
                return "";
            }
            if (parsed == null || !parsed.isJsonObject()) {
                return "";
            }
            JsonObject root = parsed.getAsJsonObject();

            if (PROTOCOL_OPENAI.equals(protocol)) {
                if (root.has("choices") && root.get("choices").isJsonArray()) {
                    JsonArray choices = root.getAsJsonArray("choices");
                    if (choices.size() > 0 && choices.get(0).isJsonObject()) {
                        JsonObject first = choices.get(0).getAsJsonObject();
                        if (first.has("message") && first.get("message").isJsonObject()) {
                            JsonObject msg = first.getAsJsonObject("message");
                            JsonElement contentEl = msg.get("content");
                            if (contentEl != null && !contentEl.isJsonNull()) {
                                if (contentEl.isJsonPrimitive()) {
                                    return contentEl.getAsString();
                                }
                                if (contentEl.isJsonArray()) {
                                    return joinTextBlocks(contentEl.getAsJsonArray());
                                }
                            }
                        }
                        if (first.has("text") && first.get("text").isJsonPrimitive()) {
                            return first.get("text").getAsString();
                        }
                    }
                }
                return "";
            }

            if (PROTOCOL_GEMINI.equals(protocol)) {
                if (root.has("candidates") && root.get("candidates").isJsonArray()) {
                    JsonArray candidates = root.getAsJsonArray("candidates");
                    if (candidates.size() > 0 && candidates.get(0).isJsonObject()) {
                        JsonObject first = candidates.get(0).getAsJsonObject();
                        if (first.has("content") && first.get("content").isJsonObject()) {
                            JsonObject content = first.getAsJsonObject("content");
                            if (content.has("parts") && content.get("parts").isJsonArray()) {
                                return joinTextBlocks(content.getAsJsonArray("parts"));
                            }
                        }
                    }
                }
                return "";
            }

            // Anthropic: content[0].text
            if (root.has("content") && root.get("content").isJsonArray()) {
                return joinTextBlocks(root.getAsJsonArray("content"));
            }
            return "";
        }

        private static String joinTextBlocks(JsonArray arr) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.size(); i++) {
                JsonElement el = arr.get(i);
                if (el == null || !el.isJsonObject()) continue;
                JsonObject obj = el.getAsJsonObject();
                if (obj.has("text") && obj.get("text").isJsonPrimitive()) {
                    String t = obj.get("text").getAsString();
                    if (t != null && !t.isEmpty()) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(t);
                    }
                }
            }
            return sb.toString();
        }

        private static String extractErrorMessage(String rawResp) {
            if (rawResp == null || rawResp.trim().isEmpty()) {
                return "";
            }
            try {
                JsonElement parsed = PARSER.parse(rawResp);
                if (parsed != null && parsed.isJsonObject()) {
                    JsonObject root = parsed.getAsJsonObject();
                    if (root.has("error")) {
                        JsonElement err = root.get("error");
                        if (err.isJsonPrimitive()) {
                            return truncate(err.getAsString(), 240);
                        }
                        if (err.isJsonObject()) {
                            JsonObject eo = err.getAsJsonObject();
                            if (eo.has("message") && eo.get("message").isJsonPrimitive()) {
                                return truncate(eo.get("message").getAsString(), 240);
                            }
                        }
                    }
                    if (root.has("message") && root.get("message").isJsonPrimitive()) {
                        return truncate(root.get("message").getAsString(), 240);
                    }
                }
            } catch (Exception ignored) {
                // fall back to raw snippet
            }
            return truncate(rawResp.trim(), 240);
        }

        private static String readBounded(InputStream in, int maxChars) {
            if (in == null) return "";
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                char[] buf = new char[1024];
                int n;
                while ((n = br.read(buf)) >= 0 && sb.length() < maxChars) {
                    int take = Math.min(n, maxChars - sb.length());
                    sb.append(buf, 0, take);
                }
            } catch (IOException ignored) {
                // ignore stream close/drain errors
            }
            return sb.toString();
        }

        private static long elapsedMs(long startNs) {
            return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        }

        private static String truncate(String s, int max) {
            if (s == null) return "";
            return s.length() <= max ? s : s.substring(0, max);
        }
    }
}
