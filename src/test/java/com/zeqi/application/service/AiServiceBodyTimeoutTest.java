package com.zeqi.application.service;

import com.sun.net.httpserver.HttpServer;
import com.zeqi.application.ai.AiRoutingModels.*;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class AiServiceBodyTimeoutTest {

    @Test
    void slowResponseBodyIsCancelledWithinTotalBudget() throws Exception {
        CountDownLatch headersSent = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/slow", exchange -> {
            byte[] part1 = "{\"partial\":".getBytes(StandardCharsets.UTF_8);
            byte[] part2 = "true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            // 立即发送 200 响应头与第一段正文，随后故意挂起正文传输
            exchange.sendResponseHeaders(200, part1.length + part2.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(part1);
                os.flush();
                headersSent.countDown();
                releaseServer.await(5, TimeUnit.SECONDS);
                os.write(part2);
                os.flush();
            } catch (Exception ignore) {
                // 客户端超时取消后连接断开属预期行为
            }
        });
        server.createContext("/fast", exchange -> {
            byte[] ok = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            AiService ai = new AiService(mock(ConfigService.class), null);
            JSONObject payload = new JSONObject().put("model", "demo");

            // 1. 慢正文场景：响应头已立即返回，但正文超过 500ms 预算时必须强制超时取消，不得等满 5 秒
            long startMs = System.currentTimeMillis();
            assertThrows(HttpTimeoutException.class, () -> ai.sendRawJsonWithBudgetMs(
                    "http://127.0.0.1:" + port + "/slow", "sk-test", null, payload, 500L
            ));
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertTrue(headersSent.await(2, TimeUnit.SECONDS), "服务端应已发出响应头");
            assertTrue(elapsedMs < 2_500L, "超时取消耗时不应等待慢正文结束，实际耗时=" + elapsedMs + "ms");

            // 2. 正常快速响应场景：在预算内完整读取响应正文
            HttpResponse<String> fast = ai.sendRawJsonWithBudgetMs(
                    "http://127.0.0.1:" + port + "/fast", "sk-test", null, payload, 2_000L
            );
            assertEquals(200, fast.statusCode());
            assertEquals("{\"ok\":true}", fast.body());
        } finally {
            releaseServer.countDown();
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    void customHeadersAreSentAcrossModelsTestChatAndWebSearchAndRedactedInErrors() throws Exception {
        Map<String, Map<String, List<String>>> capturedByPath = new ConcurrentHashMap<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/v1/models", exchange -> {
            capturedByPath.put("/v1/models", new LinkedHashMap<>(exchange.getRequestHeaders()));
            byte[] body = "{\"data\":[{\"id\":\"demo-model\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/v1/chat/completions", exchange -> {
            capturedByPath.put("/v1/chat/completions", new LinkedHashMap<>(exchange.getRequestHeaders()));
            byte[] body = "{\"model\":\"demo-model\",\"choices\":[{\"message\":{\"content\":\"{\\\"ok\\\":true,\\\"reply\\\":\\\"pong\\\"}\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/v1/responses", exchange -> {
            capturedByPath.put("/v1/responses", new LinkedHashMap<>(exchange.getRequestHeaders()));
            byte[] body = """
                    {"model":"demo-model","output":[
                      {"type":"web_search_call","status":"completed"},
                      {"type":"message","content":[{"type":"output_text","text":"ok","annotations":[
                        {"type":"url_citation","url":"https://example.com/news","title":"Example"}
                      ]}]}
                    ]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            String baseUrl = "http://127.0.0.1:" + port + "/v1";
            Map<String, String> customHeaders = new LinkedHashMap<>();
            customHeaders.put("HTTP-Referer", "https://github.com/banbanzhige/zeqi");
            customHeaders.put("X-Title", "ZeQi");
            customHeaders.put("User-Agent", "OpenCode-Go/1.2");
            customHeaders.put("x-opencode-session", "sess-secret-9988");

            ResolvedAiTarget target = new ResolvedAiTarget(
                    "p_custom", "Custom Gateway", AiProtocol.OPENAI_COMPAT, baseUrl, "sk-demo-key",
                    "demo-model", ProxyDirective.direct(), null, ProviderCapabilities.empty(),
                    null, null, "CNY", customHeaders
            );
            AiService ai = new AiService(mock(ConfigService.class), null);

            Map<String, Object> modelsRes = ai.fetchAvailableModels(target);
            assertEquals(Boolean.TRUE, modelsRes.get("success"));

            Map<String, Object> testRes = ai.testTargetConnection(target);
            assertEquals(Boolean.TRUE, testRes.get("success"));

            AiService.AiChatResult searchRes = ai.sendWebSearchCompletionWithDirective(
                    target.baseUrl(), target.apiKey(), target.model(),
                    target.proxyDirective(), target.reasoningEffort(),
                    "sys", "user", 15, null, true, target.customHeaders()
            );
            assertTrue(searchRes.webSearchApplied());

            for (String path : List.of("/v1/models", "/v1/chat/completions", "/v1/responses")) {
                Map<String, List<String>> hdrs = capturedByPath.get(path);
                assertNotNull(hdrs, "应真实收到请求: " + path);
                assertEquals(List.of("https://github.com/banbanzhige/zeqi"), hdrs.get("Http-referer"));
                assertEquals(List.of("ZeQi"), hdrs.get("X-title"));
                assertEquals(List.of("OpenCode-Go/1.2"), hdrs.get("User-agent"),
                        "自定义 User-Agent 应精确覆写默认 UA 且不重复: " + path);
                assertEquals(List.of("sess-secret-9988"), hdrs.get("X-opencode-session"));
            }

            // 报错回显含敏感自定义头值时必须脱敏
            String redacted = AiService.sanitizeDiagnosticText(
                    "upstream rejected session sess-secret-9988 for key sk-demo-key",
                    "sk-demo-key", customHeaders, 200);
            assertFalse(redacted.contains("sess-secret-9988"), "诊断文本严禁泄露敏感自定义头值: " + redacted);
            assertFalse(redacted.contains("sk-demo-key"), "诊断文本严禁泄露 API Key: " + redacted);
            assertTrue(redacted.contains("[已隐藏自定义头]"));
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    void visionAndNativeWebSearchRedactCustomHeadersAndBearerTokensOnError() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        byte[] errBody = ("{\"error\":{\"code\":\"forbidden\",\"message\":\"rejected token cf-secret-7788 and session sess-secret-9988 for sk-demo-key\"}}")
                .getBytes(StandardCharsets.UTF_8);
        server.createContext("/v1/responses", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(403, errBody.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(errBody);
            }
        });
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(403, errBody.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(errBody);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            String baseUrl = "http://127.0.0.1:" + port + "/v1";
            Map<String, String> customHeaders = new LinkedHashMap<>();
            customHeaders.put("cf-aig-authorization", "Bearer cf-secret-7788");
            customHeaders.put("x-opencode-session", "sess-secret-9988");

            ResolvedAiTarget target = new ResolvedAiTarget(
                    "p_custom", "Custom Gateway", AiProtocol.OPENAI_COMPAT, baseUrl, "sk-demo-key",
                    "demo-model", ProxyDirective.direct(), null, ProviderCapabilities.empty(),
                    null, null, "CNY", customHeaders
            );
            AiService ai = new AiService(mock(ConfigService.class), null);

            // 1. 原生联网 403 回显敏感头值（含 Bearer 裸 token）必须脱敏
            AiService.AiChatResult searchRes = ai.sendWebSearchCompletionWithDirective(
                    target.baseUrl(), target.apiKey(), target.model(),
                    target.proxyDirective(), target.reasoningEffort(),
                    "sys", "user", 15, null, true, target.customHeaders()
            );
            assertFalse(searchRes.webSearchApplied());
            assertNotNull(searchRes.webSearchFailure());
            String searchErr = searchRes.webSearchFailure().providerErrorMessage();
            assertFalse(searchErr.contains("cf-secret-7788"), "原生联网报错严禁泄露 Bearer 裸 token: " + searchErr);
            assertFalse(searchErr.contains("sess-secret-9988"), "原生联网报错严禁泄露会话自定义头: " + searchErr);
            assertFalse(searchErr.contains("sk-demo-key"), "原生联网报错严禁泄露 API Key: " + searchErr);
            assertTrue(searchErr.contains("[已隐藏自定义头]"));

            // 2. AI 识图 403 回显敏感头值必须脱敏
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            AiService.AiInvocationException visionEx = assertThrows(AiService.AiInvocationException.class,
                    () -> ai.sendVisionCompletionWithTarget(
                            target, "sys", "user", List.of("data:image/png;base64,AA=="), 15, deadlineNanos));
            String visionErr = visionEx.getMessage();
            assertFalse(visionErr.contains("cf-secret-7788"), "识图报错严禁泄露 Bearer 裸 token: " + visionErr);
            assertFalse(visionErr.contains("sess-secret-9988"), "识图报错严禁泄露会话自定义头: " + visionErr);
            assertFalse(visionErr.contains("sk-demo-key"), "识图报错严禁泄露 API Key: " + visionErr);
            assertTrue(visionErr.contains("[已隐藏自定义头]"));
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    void cleartextHttpUsesHttp11WithoutH2cUpgradeHeadersAndPreservesHttpsHttp2() throws Exception {
        AtomicReference<Map<String, List<String>>> capturedHeaders = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/v1/chat/completions", exchange -> {
            capturedHeaders.set(new LinkedHashMap<>(exchange.getRequestHeaders()));
            capturedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"model\":\"demo-model\",\"choices\":[{\"message\":{\"content\":\"{\\\"ok\\\":true,\\\"reply\\\":\\\"pong\\\"}\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            AiService ai = new AiService(mock(ConfigService.class), null);

            // 1. 真实明文 HTTP POST：严禁附带 h2c 升级头，服务端必须完整读取 JSON 正文
            ResolvedAiTarget target = new ResolvedAiTarget(
                    "p_lan", "LAN Local", AiProtocol.OPENAI_COMPAT, "http://127.0.0.1:" + port + "/v1",
                    "sk-local-test", "demo-model", ProxyDirective.direct(), null,
                    ProviderCapabilities.empty(), null, null, "CNY"
            );
            Map<String, Object> res = ai.testTargetConnection(target);
            assertEquals(Boolean.TRUE, res.get("success"), "明文 HTTP 连通测试应成功: " + res);

            Map<String, List<String>> hdrs = capturedHeaders.get();
            assertNotNull(hdrs, "服务端应收到请求头");
            for (Map.Entry<String, List<String>> entry : hdrs.entrySet()) {
                String lowerName = entry.getKey() == null ? "" : entry.getKey().toLowerCase(Locale.ROOT);
                assertNotEquals("upgrade", lowerName, "明文 HTTP 严禁发送 Upgrade: h2c 头: " + hdrs);
                assertNotEquals("http2-settings", lowerName, "明文 HTTP 严禁发送 HTTP2-Settings 头: " + hdrs);
                if ("connection".equals(lowerName) && entry.getValue() != null) {
                    String joined = String.join(",", entry.getValue()).toLowerCase(Locale.ROOT);
                    assertFalse(joined.contains("upgrade") || joined.contains("http2-settings"),
                            "Connection 头不应包含 h2c 升级指令: " + joined);
                }
            }

            String rawBody = capturedBody.get();
            assertNotNull(rawBody);
            assertFalse(rawBody.isBlank(), "服务端应完整读取到 POST JSON 正文");
            JSONObject parsed = new JSONObject(rawBody);
            assertEquals("demo-model", parsed.getString("model"));
            assertTrue(parsed.has("messages") && !parsed.getJSONArray("messages").isEmpty());

            // 2. 协议偏好选择：所有明文 http:// 走 HTTP/1.1（含局域网 IP / Tailscale / Docker 服务名），https:// 保持默认 HTTP/2
            assertEquals(HttpClient.Version.HTTP_1_1,
                    ai.buildHttpClientForTesting(URI.create("http://192.168.1.110:8888/v1/chat/completions"), ProxyDirective.direct(), 15).version());
            assertEquals(HttpClient.Version.HTTP_1_1,
                    ai.buildHttpClientForTesting(URI.create("http://100.64.0.10:8000/v1/chat/completions"), ProxyDirective.direct(), 15).version());
            assertEquals(HttpClient.Version.HTTP_1_1,
                    ai.buildHttpClientForTesting(URI.create("http://vllm:8000/v1/chat/completions"), ProxyDirective.followGlobal(), 15).version());
            assertEquals(HttpClient.Version.HTTP_2,
                    ai.buildHttpClientForTesting(URI.create("https://api.deepseek.com/v1/chat/completions"), ProxyDirective.direct(), 15).version());
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
