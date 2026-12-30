package com.zeqi.application.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.sun.net.httpserver.HttpServer;
import com.zeqi.application.ai.AiRoutingModels.*;
import com.zeqi.application.ai.mapper.AiProviderProfileMapper;
import com.zeqi.application.ai.mapper.AiSceneRouteMapper;
import com.zeqi.application.ai.mapper.AiTokenUsageLogMapper;
import com.zeqi.application.ai.service.AiGatewayMirrorStore;
import com.zeqi.application.ai.service.AiProviderHealthTracker;
import com.zeqi.application.ai.service.AiRouteResolverService;
import com.zeqi.application.ai.service.AiTokenUsageService;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.diagnostics.DiagnosticLogSanitizer;
import com.zeqi.application.diagnostics.DiagnosticMode;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.mapper.ConfigMapper;
import com.zeqi.application.scoring.dto.Phase3Models.AnalysisTaskDto;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobAnalysisTaskEntity;
import com.zeqi.application.scoring.mapper.JobAnalysisTaskMapper;
import com.zeqi.application.scoring.service.*;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiLongTaskStreamingAndCancelTest {

    @TempDir
    Path tempDir;

    private SingleConnectionDataSource dataSource;
    private SqlSessionFactory sqlSessionFactory;
    private AiGatewayMirrorStore mirrorStore;
    private AiProviderHealthTracker healthTracker;
    private AiRouteResolverService routeResolver;
    private AiTokenUsageService usageService;
    private BrowserDiagnosticsService diagnosticsService;
    private AiService aiService;
    private HttpServer server;
    private ExecutorService serverExecutor;

    @BeforeEach
    void setUp() throws Exception {
        Path dbFile = tempDir.resolve("ai-streaming-test.db");
        dataSource = new SingleConnectionDataSource("jdbc:sqlite:" + dbFile.toAbsolutePath(), true);
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS config (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        config_key TEXT UNIQUE NOT NULL,
                        config_value TEXT,
                        config_type TEXT,
                        category TEXT,
                        description TEXT,
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
            ScoringSchemaInitializer.ensureAiRoutingTables(stmt);
            stmt.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS job_analysis_task (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        platform TEXT NOT NULL DEFAULT 'boss',
                        source_row_id INTEGER,
                        job_key TEXT NOT NULL,
                        track_id INTEGER NOT NULL DEFAULT 1,
                        company_name TEXT,
                        job_name TEXT,
                        status TEXT NOT NULL,
                        task_source TEXT NOT NULL DEFAULT 'MANUAL',
                        priority INTEGER DEFAULT 0,
                        force_refresh_company INTEGER DEFAULT 0,
                        error_message TEXT,
                        retry_count INTEGER DEFAULT 0,
                        created_at TEXT,
                        started_at TEXT,
                        finished_at TEXT,
                        last_attempt_at TEXT
                    )
                    """);
        }

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(ConfigMapper.class);
        cfg.addMapper(AiProviderProfileMapper.class);
        cfg.addMapper(AiSceneRouteMapper.class);
        cfg.addMapper(AiTokenUsageLogMapper.class);
        cfg.addMapper(JobAnalysisTaskMapper.class);
        cfg.setEnvironment(new Environment("test", new JdbcTransactionFactory(), dataSource));
        sqlSessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);

        ConfigMapper configMapper = autoCommitMapper(ConfigMapper.class);
        AiProviderProfileMapper providerMapper = autoCommitMapper(AiProviderProfileMapper.class);
        AiSceneRouteMapper routeMapper = autoCommitMapper(AiSceneRouteMapper.class);
        AiTokenUsageLogMapper usageMapper = autoCommitMapper(AiTokenUsageLogMapper.class);

        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-30T06:00:00Z"), ZoneId.of("Asia/Shanghai"));
        mirrorStore = new AiGatewayMirrorStore(configMapper, providerMapper, routeMapper);
        healthTracker = new AiProviderHealthTracker(fixedClock);
        routeResolver = new AiRouteResolverService(mirrorStore, healthTracker);
        usageService = new AiTokenUsageService(usageMapper, fixedClock);
        diagnosticsService = new BrowserDiagnosticsService(new DiagnosticLogSanitizer());

        ConfigService mockConfig = mock(ConfigService.class);
        aiService = new AiService(mockConfig, null);
        aiService.setRoutingCollaboratorsForTesting(routeResolver, healthTracker, usageService);
        aiService.setDiagnosticsServiceForTesting(diagnosticsService);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool();
        server.setExecutor(serverExecutor);
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
        if (serverExecutor != null) serverExecutor.shutdownNow();
        if (usageService != null) usageService.shutdown();
        if (dataSource != null) dataSource.destroy();
    }

    @SuppressWarnings("unchecked")
    private <T> T autoCommitMapper(Class<T> mapperClass) {
        return (T) Proxy.newProxyInstance(
                mapperClass.getClassLoader(),
                new Class<?>[]{mapperClass},
                (proxy, method, args) -> {
                    try (SqlSession session = sqlSessionFactory.openSession(true)) {
                        T delegate = session.getMapper(mapperClass);
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                }
        );
    }

    private String baseUrl(String pathPrefix) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + pathPrefix;
    }

    private ProviderSummaryDto registerProvider(String name, String pathPrefix, String model, String effort, boolean fallback) {
        return routeResolver.saveProvider(SaveProviderRequest.builder()
                .name(name)
                .protocol("OPENAI_COMPAT")
                .baseUrl(baseUrl(pathPrefix))
                .apiKeyAction("REPLACE")
                .apiKey("sk-secret-test-key-999999")
                .defaultModel(model)
                .reasoningEffort(effort)
                .proxyMode("DIRECT")
                .allowAsFallback(fallback)
                .currency("CNY")
                .inputPricePer1m(2.0)
                .outputPricePer1m(8.0)
                .build());
    }

    @Test
    void continuousThinkingExceedingOldSingleWindowCompletesAndReadsTrailingUsage() {
        server.createContext("/think/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                // 持续思考 650ms（超过 350ms 的首字/空闲窗口，但在 3000ms 总预算内）
                for (int i = 0; i < 6; i++) {
                    writeSse(os, "{\"id\":\"req-1\",\"model\":\"doubao-seed-2-1-turbo\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"深度思考片段" + i + "\"}}]}");
                    Thread.sleep(110);
                }
                writeSse(os, "{\"id\":\"req-1\",\"model\":\"doubao-seed-2-1-turbo\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"verdict\\\":\\\"GO\\\"}\"}}]}");
                // finish_reason 先发，随后空 choices 块携带 usage 与 cached_tokens
                writeSse(os, "{\"id\":\"req-1\",\"model\":\"doubao-seed-2-1-turbo\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}");
                writeSse(os, "{\"id\":\"req-1\",\"model\":\"doubao-seed-2-1-turbo\",\"choices\":[],\"usage\":{\"prompt_tokens\":1200,\"completion_tokens\":300,\"total_tokens\":1500,\"prompt_tokens_details\":{\"cached_tokens\":200}}}");
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Exception ignore) {
            }
        });

        registerProvider("慢思考主力", "/think/v1", "doubao-seed-2-0-pro", "auto", false);
        aiService.setLongTaskTimeoutsForTesting(3_000L, 350L, 350L);

        AiService.AiChatResult res = aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
        assertEquals("{\"verdict\":\"GO\"}", res.content(), "思考片段不应混入正文内容");
        assertEquals("doubao-seed-2-1-turbo", res.modelUsed());
        assertEquals(1500, res.totalTokens());
        assertEquals(200, res.cachedTokens());

        var events = diagnosticsService.getRecentEvents(5);
        assertEquals(1, events.size());
        var meta = events.getFirst().meta();
        assertEquals("SUCCESS", meta.get("result"));
        assertEquals(200, meta.get("httpStatus"));
        assertEquals("NONE", meta.get("compatFallback"));
        assertEquals("auto", meta.get("reasoningEffortApplied"));
        assertEquals(true, meta.get("usageKnown"));
        assertTrue(((Number) meta.get("reasoningChars")).intValue() > 0);
        assertFalse(events.getFirst().summary().contains("深度思考片段"), "诊断摘要绝不可包含思考原文");
        assertFalse(events.getFirst().summary().contains("127.0.0.1"), "诊断摘要绝不可包含自定义网关 URL");
        assertFalse(events.getFirst().summary().contains("sk-secret"), "诊断摘要绝不可包含 API Key");
    }

    @Test
    void sseKeepAliveOnlyTriggersFirstTokenTimeoutAndAllowsSingleHopFallback() {
        AtomicInteger primaryHits = new AtomicInteger(0);
        AtomicInteger fallbackHits = new AtomicInteger(0);

        server.createContext("/keepalive/v1/chat/completions", exchange -> {
            primaryHits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                for (int i = 0; i < 20; i++) {
                    os.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                    writeSse(os, "{\"id\":\"ka\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"}}]}");
                    os.flush();
                    Thread.sleep(60);
                }
            } catch (Exception ignore) {
            }
        });
        server.createContext("/backup/v1/chat/completions", exchange -> {
            fallbackHits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"fb-1\",\"model\":\"fast-backup\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}]}");
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Exception ignore) {
            }
        });

        ProviderSummaryDto p1 = registerProvider("心跳假死主卡", "/keepalive/v1", "slow-model", "auto", false);
        registerProvider("快速兜底", "/backup/v1", "fast-backup", "low", true);
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder()
                        .sceneKey("DEEP_ANALYSIS")
                        .providerId(p1.getId())
                        .fallbackMode("POOL_AUTO")
                        .build()))
                .build());

        aiService.setLongTaskTimeoutsForTesting(3_000L, 350L, 350L);

        AiService.AiChatResult res = aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
        assertEquals("{\"ok\":true}", res.content());
        assertEquals(1, primaryHits.get());
        assertEquals(1, fallbackHits.get(), "首有效 Token 前超时应触发单跳兜底");
    }

    @Test
    void midStreamDisconnectAfterThinkingForbidsFallbackAndJsonRepair() {
        AtomicInteger primaryHits = new AtomicInteger(0);
        AtomicInteger fallbackHits = new AtomicInteger(0);

        server.createContext("/drop/v1/chat/completions", exchange -> {
            primaryHits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"d1\",\"model\":\"think-pro\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"已经消耗了大量思考令牌\"}}]}");
                writeSse(os, "{\"id\":\"d1\",\"model\":\"think-pro\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"actionVerdict\\\":\\\"GO\\\",\\\"dimensions\\\":{\"}}]}");
                // 无 finish_reason 且无 [DONE] 直接断开连接（模拟中途断流截断）
            } catch (Exception ignore) {
            }
        });
        server.createContext("/drop-backup/v1/chat/completions", exchange -> {
            fallbackHits.incrementAndGet();
            byte[] ok = "{\"model\":\"backup\",\"choices\":[{\"message\":{\"content\":\"{}\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(ok);
            }
        });

        ProviderSummaryDto p1 = registerProvider("思考中断流主卡", "/drop/v1", "think-pro", "auto", false);
        registerProvider("禁止触发的兜底卡", "/drop-backup/v1", "backup", "low", true);
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder()
                        .sceneKey("DEEP_ANALYSIS")
                        .providerId(p1.getId())
                        .fallbackMode("POOL_AUTO")
                        .build()))
                .build());
        aiService.setLongTaskTimeoutsForTesting(3_000L, 500L, 500L);

        // 1. 直接验证 AiService 抛不可兜底的 STREAM_INTERRUPTED，且不碰备用卡
        AiService.AiInvocationException ex = assertThrows(AiService.AiInvocationException.class,
                () -> aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true));
        assertEquals("STREAM_INTERRUPTED", ex.getErrorCode());
        assertFalse(ex.isRetryable());
        assertEquals(1, primaryHits.get());
        assertEquals(0, fallbackHits.get(), "已吐出思考内容后断流严禁自动切备用模型");

        // 2. 通过 AiDeepAnalysisService 端到端验证：断流不会进入 parseOrRepairJson 二次请求
        BossJobDataEntity job = new BossJobDataEntity();
        job.setId(1L);
        job.setEncryptId("job-drop-1");
        job.setJobName("后端开发");
        job.setCompanyName("测试科技");
        job.setSalary("20-30K");
        job.setLocation("深圳");
        job.setJobDescription("负责核心系统研发");

        PreferenceProfileService prefService = mock(PreferenceProfileService.class);
        when(prefService.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder().homeCity("深圳").build());
        CompanyResearchService researchService = mock(CompanyResearchService.class);
        var snap = com.zeqi.application.scoring.dto.Phase3Models.CompanySnapshotDto.builder()
                .companyName("测试科技").cityHint("深圳").industry("").build();
        CompanyResearchService.CompanyResearchContext ctx = new CompanyResearchService.CompanyResearchContext(
                "测试科技", false, "NONE", true, 1, null, null, snap, List.of(), List.of(), List.of(), 0);
        when(researchService.getOrResearchCompany(any(), any(), any(), anyBoolean(), any())).thenReturn(ctx);

        AiDeepAnalysisService deepService = new AiDeepAnalysisService(
                aiService, mock(ConfigService.class), mock(BossService.class),
                prefService, null, researchService, mock(WebSearchService.class));

        primaryHits.set(0);
        AiService.AiInvocationException stage1Ex = assertThrows(AiService.AiInvocationException.class,
                () -> deepService.analyzeBossJob(job, ctx));
        assertEquals("STREAM_INTERRUPTED", stage1Ex.getErrorCode());
        assertEquals(1, primaryHits.get(), "断流异常绝不可流入 parseOrRepairJson 发起第二次付费请求");
        assertEquals(0, fallbackHits.get());
    }

    @Test
    void plainJson200ResponseParsesInPlaceWithOnlySingleHttpRequest() {
        AtomicInteger hits = new AtomicInteger(0);
        server.createContext("/plainjson/v1/chat/completions", exchange -> {
            hits.incrementAndGet();
            byte[] body = "{\"id\":\"pj-1\",\"model\":\"plain-m\",\"choices\":[{\"message\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        registerProvider("无视流式的网关", "/plainjson/v1", "plain-m", "low", false);
        aiService.setLongTaskTimeoutsForTesting(3_000L, 1_000L, 1_000L);

        AiService.AiChatResult res = aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
        assertEquals("{\"ok\":true}", res.content());
        assertEquals(15, res.totalTokens());
        assertEquals(1, hits.get(), "网关返回 HTTP 200 普通 JSON 必须原地解析，禁止重复请求");

        var meta = diagnosticsService.getRecentEvents(1).getFirst().meta();
        assertEquals("NON_SSE_JSON_INPLACE", meta.get("compatFallback"));
    }

    @Test
    void directionalCompatBackoffStripsStreamOptionsAndMapsNoneToMinimalWithoutLosingResponseFormat() {
        List<JSONObject> capturedPayloads = Collections.synchronizedList(new ArrayList<>());
        server.createContext("/compat/v1/chat/completions", exchange -> {
            String reqStr = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JSONObject reqJson = new JSONObject(reqStr);
            capturedPayloads.add(reqJson);

            if (reqJson.has("stream_options")) {
                byte[] err = "{\"error\":{\"message\":\"unknown parameter: stream_options\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            if ("none".equals(reqJson.optString("reasoning_effort", ""))) {
                byte[] err = "{\"error\":{\"message\":\"InvalidParameter: reasoning_effort 'none' is not supported, use minimal/low/medium/high\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"c1\",\"model\":\"doubao-seed-2-0-pro\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}]}");
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        });

        registerProvider("兼容退避测试", "/compat/v1", "doubao-seed-2-0-pro", "none", false);
        aiService.setLongTaskTimeoutsForTesting(5_000L, 2_000L, 2_000L);

        AiService.AiChatResult res = aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
        assertEquals("{\"ok\":true}", res.content());
        assertEquals("minimal", res.reasoningEffortApplied());
        assertEquals(3, capturedPayloads.size());

        // 第 2 次仅移除 stream_options，保留 stream/response_format/reasoning_effort=none
        assertFalse(capturedPayloads.get(1).has("stream_options"));
        assertTrue(capturedPayloads.get(1).optBoolean("stream"));
        assertTrue(capturedPayloads.get(1).has("response_format"));
        assertEquals("none", capturedPayloads.get(1).optString("reasoning_effort"));

        // 第 3 次仅把 none 降为 minimal，仍保留 response_format 和 stream
        assertTrue(capturedPayloads.get(2).optBoolean("stream"));
        assertTrue(capturedPayloads.get(2).has("response_format"));
        assertEquals("minimal", capturedPayloads.get(2).optString("reasoning_effort"));

        var meta = diagnosticsService.getRecentEvents(1).getFirst().meta();
        assertEquals("EFFORT_NONE_TO_MINIMAL", meta.get("compatFallback"));
        assertEquals("minimal", meta.get("reasoningEffortApplied"));
    }

    @Test
    void missingUsageInStreamMarksUsageUnknownWithoutFabricatingTokens() {
        server.createContext("/nousage/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"nu-1\",\"model\":\"m-nu\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"一段很长的思考内容\"}}]}");
                writeSse(os, "{\"id\":\"nu-1\",\"model\":\"m-nu\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}]}");
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        });

        registerProvider("无用量网关", "/nousage/v1", "m-nu", "low", false);
        aiService.setLongTaskTimeoutsForTesting(3_000L, 1_000L, 1_000L);

        AiService.AiChatResult res = aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
        assertEquals("{\"ok\":true}", res.content());
        assertEquals(-1, res.totalTokens(), "缺失 usage 时不得把思考字符数充当 token 数");
        assertEquals(0L, usageService.getTodayTokens(Set.of(AiScene.DEEP_ANALYSIS)));
        usageService.flushForTesting();
        var summary = usageService.summarize(7);
        assertEquals(1, summary.getToday().getCalls());
        assertEquals(0L, summary.getToday().getTotalTokens());
        assertTrue(summary.getToday().getCostByCurrency().isEmpty());

        var meta = diagnosticsService.getRecentEvents(1).getFirst().meta();
        assertEquals(false, meta.get("usageKnown"));
    }

    @Test
    void diagnosticsOffProducesZeroAiDiagnosticEvents() throws Exception {
        diagnosticsService.setMode(DiagnosticMode.OFF);
        server.createContext("/diagoff/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"do-1\",\"model\":\"m-do\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}]}");
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        });

        registerProvider("关闭诊断测试", "/diagoff/v1", "m-do", "low", false);
        aiService.setLongTaskTimeoutsForTesting(3_000L, 1_000L, 1_000L);

        AiService.AiChatResult res = aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
        assertEquals("{\"ok\":true}", res.content());
        assertEquals(0, diagnosticsService.getEventCount(), "关闭诊断后绝不能产生 AI 诊断事件");
    }

    @Test
    void cancellingRunningStreamTaskAbortsHttpImmediatelyAndNextQueuedTaskSucceedsCleanly() throws Exception {
        CountDownLatch task1Streaming = new CountDownLatch(1);
        CountDownLatch releaseHungTask1 = new CountDownLatch(1);
        AtomicInteger callSeq = new AtomicInteger(0);

        server.createContext("/queue/v1/chat/completions", exchange -> {
            int seq = callSeq.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                if (seq == 1) {
                    writeSse(os, "{\"id\":\"q1\",\"model\":\"q-m\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"开始长时间思考...\"}}]}");
                    task1Streaming.countDown();
                    releaseHungTask1.await(10, TimeUnit.SECONDS);
                } else {
                    writeSse(os, "{\"id\":\"q2\",\"model\":\"q-m\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}]}");
                    os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            } catch (Exception ignore) {
            }
        });

        ProviderSummaryDto p = registerProvider("队列取消测试", "/queue/v1", "q-m", "low", false);
        aiService.setLongTaskTimeoutsForTesting(15_000L, 5_000L, 5_000L);

        JobAnalysisTaskMapper taskMapper = autoCommitMapper(JobAnalysisTaskMapper.class);
        BossService bossService = mock(BossService.class);
        BossJobDataEntity job1 = new BossJobDataEntity();
        job1.setId(101L);
        job1.setEncryptId("job-cancel-1");
        job1.setCompanyName("甲公司");
        job1.setJobName("岗位一");
        BossJobDataEntity job2 = new BossJobDataEntity();
        job2.setId(102L);
        job2.setEncryptId("job-cancel-2");
        job2.setCompanyName("乙公司");
        job2.setJobName("岗位二");
        when(bossService.getBossJobById(101L)).thenReturn(job1);
        when(bossService.getBossJobById(102L)).thenReturn(job2);

        CompanyResearchService researchService = mock(CompanyResearchService.class);
        when(researchService.getOrResearchCompany(any(), any(), any(), anyBoolean(), any()))
                .thenAnswer(inv -> new CompanyResearchService.CompanyResearchContext(
                        inv.getArgument(0), false, "NONE", true, 1, null, null, null, List.of(), List.of(), List.of(), 0));

        AiDeepAnalysisService deepMock = mock(AiDeepAnalysisService.class);
        when(deepMock.isAiConfigured()).thenReturn(true);
        when(deepMock.analyzeJob(any(), any(), any(), any(), any())).thenAnswer(inv -> {
            Runnable beforeWrite = inv.getArgument(3);
            AiService.AiChatResult res = aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
            assertEquals("{\"ok\":true}", res.content());
            if (beforeWrite != null) beforeWrite.run();
            var eval = new com.zeqi.application.scoring.entity.JobEvaluationEntity();
            eval.setTotalScore(88.0);
            eval.setGrade("A");
            return eval;
        });

        JobAnalysisQueueService queue = new JobAnalysisQueueService(taskMapper, bossService, researchService, deepMock);
        queue.setConcurrency(1);
        try {
            var enq = queue.enqueueBossJobs(List.of(101L, 102L), false);
            assertEquals(2, enq.queuedTasks().size());
            Long task1Id = enq.queuedTasks().get(0).getId();
            Long task2Id = enq.queuedTasks().get(1).getId();

            assertTrue(task1Streaming.await(3, TimeUnit.SECONDS), "任务1应进入流式读取阶段");

            long cancelStart = System.currentTimeMillis();
            queue.cancelTask(task1Id);

            // 等待单并发工作线程完成任务1取消并继续执行任务2成功（绝不能拖满 10s 服务端挂起时长）
            long deadline = System.currentTimeMillis() + 5_000L;
            JobAnalysisTaskEntity t1 = null;
            JobAnalysisTaskEntity t2 = null;
            while (System.currentTimeMillis() < deadline) {
                t1 = taskMapper.selectById(task1Id);
                t2 = taskMapper.selectById(task2Id);
                if (t1 != null && t2 != null
                        && JobAnalysisQueueService.STATUS_CANCELLED.equals(t1.getStatus())
                        && JobAnalysisQueueService.STATUS_DONE.equals(t2.getStatus())) {
                    break;
                }
                Thread.sleep(50);
            }
            long totalMs = System.currentTimeMillis() - cancelStart;
            assertNotNull(t1);
            assertNotNull(t2);
            assertEquals(JobAnalysisQueueService.STATUS_CANCELLED, t1.getStatus(), "运行中流式任务应立即取消");
            assertEquals(JobAnalysisQueueService.STATUS_DONE, t2.getStatus(), "同一工作线程复用后下一条排队任务必须正常完成");
            assertTrue(totalMs < 4_000L, "主动取消应在毫秒/秒级生效而非苦等服务端挂起，实际耗时=" + totalMs + "ms");
            assertEquals(HealthStatus.HEALTHY, healthTracker.getHealth(p.getId()).status(),
                    "用户主动取消绝不可计入模型健康故障");
        } finally {
            releaseHungTask1.countDown();
            queue.onShutdown();
        }
    }

    @Test
    void streamingUnsupported400FallsBackToNonStreamPreservingJsonFormatAndEffortWithinSharedBudget() {
        List<JSONObject> payloads = Collections.synchronizedList(new ArrayList<>());
        server.createContext("/nostream/v1/chat/completions", exchange -> {
            String reqStr = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JSONObject reqJson = new JSONObject(reqStr);
            payloads.add(reqJson);
            if (reqJson.optBoolean("stream", false)) {
                byte[] err = "{\"error\":{\"message\":\"stream is unsupported for this deployment\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, err.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(err);
                }
                return;
            }
            byte[] ok = "{\"id\":\"ns-1\",\"model\":\"m-ns\",\"choices\":[{\"message\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":10,\"total_tokens\":30}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(ok);
            }
        });

        registerProvider("不支持流式网关", "/nostream/v1", "m-ns", "low", false);
        aiService.setLongTaskTimeoutsForTesting(4_000L, 1_500L, 1_500L);

        AiService.AiChatResult res = aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
        assertEquals("{\"ok\":true}", res.content());
        assertEquals(2, payloads.size());
        assertTrue(payloads.get(0).optBoolean("stream"));
        assertFalse(payloads.get(1).optBoolean("stream", false));
        assertTrue(payloads.get(1).has("response_format"), "降级非流式时不得误丢 response_format");
        assertEquals("low", payloads.get(1).optString("reasoning_effort"), "降级非流式时不得误丢 reasoning_effort");

        var meta = diagnosticsService.getRecentEvents(1).getFirst().meta();
        assertEquals("NON_STREAM_FALLBACK", meta.get("compatFallback"));
        assertEquals("low", meta.get("reasoningEffortApplied"));
    }

    @Test
    void failureMessageClassificationMatchesExactStructuredAiErrorCodes() {
        var streamInterrupted = new AiService.AiInvocationException(-1, "STREAM_INTERRUPTED", false, false, "p1", "m1", "mid drop", null);
        var truncated = new AiService.AiInvocationException(200, "OUTPUT_TRUNCATED", false, false, "p1", "m1", "length", null);
        var filtered = new AiService.AiInvocationException(200, "CONTENT_FILTERED", false, false, "p1", "m1", "filter", null);
        var idleTimeout = new AiService.AiInvocationException(-1, "TIMEOUT_IDLE", false, false, "p1", "m1", "idle", null);
        var firstTokenTimeout = new AiService.AiInvocationException(-1, "TIMEOUT_FIRST_TOKEN", true, false, "p1", "m1", "first", null);
        var cancelled = new AiService.AiInvocationException(-1, "CANCELLED", false, false, "p1", "m1", "cancelled", null);

        assertTrue(invokeClassifyFailure(streamInterrupted).contains("中途断流"));
        assertTrue(invokeClassifyFailure(truncated).contains("长度上限"));
        assertTrue(invokeClassifyFailure(filtered).contains("内容审核"));
        assertTrue(invokeClassifyFailure(idleTimeout).contains("思考或生成时间过长"));
        assertTrue(invokeClassifyFailure(firstTokenTimeout).contains("降低思考强度"));
        assertEquals("用户已取消", invokeClassifyFailure(cancelled));
    }

    @Test
    void batchCancelSkipsRunningTaskWithoutAbortingInFlightStream() throws Exception {
        CountDownLatch task1Streaming = new CountDownLatch(1);
        CountDownLatch releaseTask1 = new CountDownLatch(1);

        server.createContext("/batchcancel/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"bc1\",\"model\":\"bc-m\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"处理中\"}}]}");
                task1Streaming.countDown();
                releaseTask1.await(5, TimeUnit.SECONDS);
                writeSse(os, "{\"id\":\"bc1\",\"model\":\"bc-m\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}]}");
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Exception ignore) {
            }
        });

        registerProvider("批量取消边界测试", "/batchcancel/v1", "bc-m", "low", false);
        aiService.setLongTaskTimeoutsForTesting(15_000L, 5_000L, 5_000L);

        JobAnalysisTaskMapper taskMapper = autoCommitMapper(JobAnalysisTaskMapper.class);
        BossService bossService = mock(BossService.class);
        BossJobDataEntity job1 = new BossJobDataEntity();
        job1.setId(201L);
        job1.setEncryptId("job-bc-1");
        job1.setCompanyName("甲公司");
        job1.setJobName("运行中岗");
        BossJobDataEntity job2 = new BossJobDataEntity();
        job2.setId(202L);
        job2.setEncryptId("job-bc-2");
        job2.setCompanyName("乙公司");
        job2.setJobName("排队中岗");
        when(bossService.getBossJobById(201L)).thenReturn(job1);
        when(bossService.getBossJobById(202L)).thenReturn(job2);

        CompanyResearchService researchService = mock(CompanyResearchService.class);
        when(researchService.getOrResearchCompany(any(), any(), any(), anyBoolean(), any()))
                .thenAnswer(inv -> new CompanyResearchService.CompanyResearchContext(
                        inv.getArgument(0), false, "NONE", true, 1, null, null, null, List.of(), List.of(), List.of(), 0));

        AiDeepAnalysisService deepMock = mock(AiDeepAnalysisService.class);
        when(deepMock.isAiConfigured()).thenReturn(true);
        when(deepMock.analyzeJob(any(), any(), any(), any(), any())).thenAnswer(inv -> {
            Runnable beforeWrite = inv.getArgument(3);
            AiService.AiChatResult res = aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
            assertEquals("{\"ok\":true}", res.content());
            if (beforeWrite != null) beforeWrite.run();
            var eval = new com.zeqi.application.scoring.entity.JobEvaluationEntity();
            eval.setTotalScore(90.0);
            eval.setGrade("S");
            return eval;
        });

        JobAnalysisQueueService queue = new JobAnalysisQueueService(taskMapper, bossService, researchService, deepMock);
        queue.setConcurrency(1);
        try {
            var enq = queue.enqueueBossJobs(List.of(201L, 202L), false);
            Long task1Id = enq.queuedTasks().get(0).getId();
            Long task2Id = enq.queuedTasks().get(1).getId();

            assertTrue(task1Streaming.await(3, TimeUnit.SECONDS), "任务1应已开始流式请求");

            var decision = queue.changeSelected(List.of(task1Id, task2Id), "CANCEL");
            assertEquals(1, decision.changed(), "批量取消仅应取消排队中的任务2");
            assertEquals(1, decision.skipped().get("状态已变化"), "运行中的任务1应标记为状态已变化并跳过");

            // 放行任务1：由于未被误杀，应正常完成 DONE，而不是 CANCELLED
            releaseTask1.countDown();
            long deadline = System.currentTimeMillis() + 5_000L;
            JobAnalysisTaskEntity t1 = null;
            JobAnalysisTaskEntity t2 = null;
            while (System.currentTimeMillis() < deadline) {
                t1 = taskMapper.selectById(task1Id);
                t2 = taskMapper.selectById(task2Id);
                if (t1 != null && JobAnalysisQueueService.STATUS_DONE.equals(t1.getStatus())
                        && t2 != null && JobAnalysisQueueService.STATUS_CANCELLED.equals(t2.getStatus())) {
                    break;
                }
                Thread.sleep(50);
            }
            assertNotNull(t1);
            assertNotNull(t2);
            assertEquals(JobAnalysisQueueService.STATUS_DONE, t1.getStatus(), "批量取消跳过运行中任务后严禁误杀在途请求");
            assertEquals(JobAnalysisQueueService.STATUS_CANCELLED, t2.getStatus());
        } finally {
            releaseTask1.countDown();
            queue.onShutdown();
        }
    }

    @Test
    void truncatedFinishReasonsAndCorruptedSseChunkForbidFallbackAndJsonRepair() {
        AtomicInteger lengthHits = new AtomicInteger(0);
        AtomicInteger filterHits = new AtomicInteger(0);
        AtomicInteger corruptHits = new AtomicInteger(0);
        AtomicInteger backupHits = new AtomicInteger(0);

        server.createContext("/trunc-len/v1/chat/completions", exchange -> {
            lengthHits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"tl\",\"model\":\"m-tl\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"actionVerdict\\\":\\\"GO\\\",\\\"dimensions\\\":{\"},\"finish_reason\":\"length\"}]}");
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        });
        server.createContext("/trunc-flt/v1/chat/completions", exchange -> {
            filterHits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"tf\",\"model\":\"m-tf\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"partial\\\":\"},\"finish_reason\":\"content_filter\"}]}");
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        });
        server.createContext("/corrupt/v1/chat/completions", exchange -> {
            corruptHits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"cr\",\"model\":\"m-cr\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"before\"}}]}");
                os.write("data: {broken_json_chunk\n\n".getBytes(StandardCharsets.UTF_8));
                writeSse(os, "{\"id\":\"cr\",\"model\":\"m-cr\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"after\"},\"finish_reason\":\"stop\"}]}");
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        });
        server.createContext("/trunc-backup/v1/chat/completions", exchange -> {
            backupHits.incrementAndGet();
            byte[] ok = "{\"model\":\"bk\",\"choices\":[{\"message\":{\"content\":\"{}\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(ok);
            }
        });

        ProviderSummaryDto pLen = registerProvider("长度截断", "/trunc-len/v1", "m-tl", "auto", false);
        ProviderSummaryDto pFlt = registerProvider("内容拦截", "/trunc-flt/v1", "m-tf", "auto", false);
        ProviderSummaryDto pCor = registerProvider("数据块损坏", "/corrupt/v1", "m-cr", "auto", false);
        registerProvider("禁止兜底", "/trunc-backup/v1", "bk", "low", true);
        aiService.setLongTaskTimeoutsForTesting(3_000L, 1_000L, 1_000L);

        BossJobDataEntity job = new BossJobDataEntity();
        job.setId(3L);
        job.setEncryptId("job-trunc-1");
        job.setJobName("算法工程师");
        job.setCompanyName("截断科技");
        job.setSalary("25-35K");
        job.setLocation("深圳");
        job.setJobDescription("负责算法建模");

        PreferenceProfileService prefService = mock(PreferenceProfileService.class);
        when(prefService.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder().homeCity("深圳").build());
        CompanyResearchService researchService = mock(CompanyResearchService.class);
        var snap = com.zeqi.application.scoring.dto.Phase3Models.CompanySnapshotDto.builder()
                .companyName("截断科技").cityHint("深圳").industry("").build();
        CompanyResearchService.CompanyResearchContext ctx = new CompanyResearchService.CompanyResearchContext(
                "截断科技", false, "NONE", true, 1, null, null, snap, List.of(), List.of(), List.of(), 0);
        when(researchService.getOrResearchCompany(any(), any(), any(), anyBoolean(), any())).thenReturn(ctx);
        AiDeepAnalysisService deepService = new AiDeepAnalysisService(
                aiService, mock(ConfigService.class), mock(BossService.class),
                prefService, null, researchService, mock(WebSearchService.class));

        // 1. finish_reason=length -> OUTPUT_TRUNCATED，不兜底、不进 JSON 修复
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder().sceneKey("DEEP_ANALYSIS")
                        .providerId(pLen.getId()).fallbackMode("POOL_AUTO").build()))
                .build());
        var lenEx = assertThrows(AiService.AiInvocationException.class, () -> deepService.analyzeBossJob(job, ctx));
        assertEquals("OUTPUT_TRUNCATED", lenEx.getErrorCode());
        assertFalse(lenEx.isRetryable());
        assertEquals(1, lengthHits.get(), "finish_reason=length 严禁流入 parseOrRepairJson 发起第二次付费请求");
        assertEquals(0, backupHits.get());

        // 2. finish_reason=content_filter -> CONTENT_FILTERED，不兜底、不进 JSON 修复
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder().sceneKey("DEEP_ANALYSIS")
                        .providerId(pFlt.getId()).fallbackMode("POOL_AUTO").build()))
                .build());
        var fltEx = assertThrows(AiService.AiInvocationException.class, () -> deepService.analyzeBossJob(job, ctx));
        assertEquals("CONTENT_FILTERED", fltEx.getErrorCode());
        assertFalse(fltEx.isRetryable());
        assertEquals(1, filterHits.get(), "finish_reason=content_filter 严禁流入 parseOrRepairJson");
        assertEquals(0, backupHits.get());

        // 3. 中间损坏 SSE 数据块 -> STREAM_INTERRUPTED，绝不静默拼成 beforeafter
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder().sceneKey("DEEP_ANALYSIS")
                        .providerId(pCor.getId()).fallbackMode("POOL_AUTO").build()))
                .build());
        var corEx = assertThrows(AiService.AiInvocationException.class,
                () -> aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true));
        assertEquals("STREAM_INTERRUPTED", corEx.getErrorCode());
        assertFalse(corEx.isRetryable());
        assertEquals(1, corruptHits.get());
        assertEquals(0, backupHits.get());
    }

    @Test
    void sseInlineAuthErrorForbidsFallbackWhilePreTokenRateLimitTriggersSingleHopFallback() {
        AtomicInteger authHits = new AtomicInteger(0);
        AtomicInteger rlHits = new AtomicInteger(0);
        AtomicInteger backupHits = new AtomicInteger(0);

        server.createContext("/sse-auth/v1/chat/completions", exchange -> {
            authHits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"error\":{\"code\":\"invalid_api_key\",\"message\":\"Incorrect API key provided\"}}");
            }
        });
        server.createContext("/sse-rl/v1/chat/completions", exchange -> {
            rlHits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"error\":{\"status\":429,\"code\":\"rate_limit_exceeded\",\"message\":\"Too many requests\"}}");
            }
        });
        server.createContext("/sse-bk/v1/chat/completions", exchange -> {
            backupHits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"sb\",\"model\":\"bk-m\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}]}");
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
        });

        ProviderSummaryDto pAuth = registerProvider("流内鉴权错", "/sse-auth/v1", "m-auth", "low", false);
        ProviderSummaryDto pRl = registerProvider("流内限流", "/sse-rl/v1", "m-rl", "low", false);
        registerProvider("流内兜底", "/sse-bk/v1", "bk-m", "low", true);
        aiService.setLongTaskTimeoutsForTesting(3_000L, 1_000L, 1_000L);

        // 1. SSE 内 invalid_api_key 禁止兜底，诊断准确记录 HTTP 401
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder().sceneKey("DEEP_ANALYSIS")
                        .providerId(pAuth.getId()).fallbackMode("POOL_AUTO").build()))
                .build());
        var authEx = assertThrows(AiService.AiInvocationException.class,
                () -> aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true));
        assertEquals(401, authEx.getHttpStatus());
        assertEquals("HTTP_401", authEx.getErrorCode());
        assertFalse(authEx.isRetryable());
        assertEquals(1, authHits.get());
        assertEquals(0, backupHits.get(), "SSE 内 invalid_api_key 严禁触发备用模型");

        // 2. SSE 首字前 429 限流允许单跳兜底
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder().sceneKey("DEEP_ANALYSIS")
                        .providerId(pRl.getId()).fallbackMode("POOL_AUTO").build()))
                .build());
        AiService.AiChatResult rlRes = aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
        assertEquals("{\"ok\":true}", rlRes.content());
        assertEquals(1, rlHits.get());
        assertEquals(1, backupHits.get());
    }

    @Test
    void slowPlainJson200ExitsStreamIdleTimeoutAndCompletesWithinTotalBudget() {
        AtomicInteger hits = new AtomicInteger(0);
        server.createContext("/slowjson/v1/chat/completions", exchange -> {
            hits.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            // 先立即下发 200 + application/json 响应头，随后延迟 650ms（大于 300ms 流式空闲超时）再输出完整正文
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                Thread.sleep(650);
                byte[] body = "{\"id\":\"sj\",\"model\":\"sj-m\",\"choices\":[{\"message\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":8,\"total_tokens\":20}}"
                        .getBytes(StandardCharsets.UTF_8);
                os.write(body);
                os.flush();
            } catch (Exception ignore) {
            }
        });

        registerProvider("慢普通JSON网关", "/slowjson/v1", "sj-m", "low", false);
        aiService.setLongTaskTimeoutsForTesting(3_000L, 1_200L, 300L);

        AiService.AiChatResult res = aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
        assertEquals("{\"ok\":true}", res.content());
        assertEquals(20, res.totalTokens());
        assertEquals(1, hits.get(), "普通 JSON 慢响应应只发 1 次请求且不被流式空闲超时误杀");
    }

    @Test
    void customRemoteFinishReasonIsWhitelistedToUnknownInDiagnostics() {
        server.createContext("/customfr/v1/chat/completions", exchange -> {
            byte[] body = "{\"id\":\"cf\",\"model\":\"cf-m\",\"choices\":[{\"message\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"PrivateCustomerMarkerABC\"}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });

        registerProvider("自定义结束原因", "/customfr/v1", "cf-m", "low", false);
        aiService.setLongTaskTimeoutsForTesting(3_000L, 1_000L, 1_000L);

        aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
        var event = diagnosticsService.getRecentEvents(1).getFirst();
        assertEquals("UNKNOWN", event.meta().get("finishReason"));
        assertFalse(event.summary().contains("PrivateCustomerMarkerABC"), "远端任意 finish_reason 字符串绝不可进入诊断摘要");
    }

    @Test
    void applicationShutdownPreservesInterruptedRecoverySemanticsInsteadOfMarkingUserCancelled() throws Exception {
        CountDownLatch taskStreaming = new CountDownLatch(1);
        CountDownLatch holdForever = new CountDownLatch(1);

        server.createContext("/shutdown/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"sd\",\"model\":\"sd-m\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"持续思考\"}}]}");
                taskStreaming.countDown();
                holdForever.await(10, TimeUnit.SECONDS);
            } catch (Exception ignore) {
            }
        });

        registerProvider("关停恢复测试", "/shutdown/v1", "sd-m", "low", false);
        aiService.setLongTaskTimeoutsForTesting(15_000L, 5_000L, 5_000L);

        JobAnalysisTaskMapper taskMapper = autoCommitMapper(JobAnalysisTaskMapper.class);
        BossService bossService = mock(BossService.class);
        BossJobDataEntity job = new BossJobDataEntity();
        job.setId(301L);
        job.setEncryptId("job-sd-1");
        job.setCompanyName("丙公司");
        job.setJobName("关停测试岗");
        when(bossService.getBossJobById(301L)).thenReturn(job);

        CompanyResearchService researchService = mock(CompanyResearchService.class);
        when(researchService.getOrResearchCompany(any(), any(), any(), anyBoolean(), any()))
                .thenReturn(new CompanyResearchService.CompanyResearchContext(
                        "丙公司", false, "NONE", true, 1, null, null, null, List.of(), List.of(), List.of(), 0));

        AiDeepAnalysisService deepMock = mock(AiDeepAnalysisService.class);
        when(deepMock.isAiConfigured()).thenReturn(true);
        when(deepMock.analyzeJob(any(), any(), any(), any(), any())).thenAnswer(inv -> {
            aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true);
            return new com.zeqi.application.scoring.entity.JobEvaluationEntity();
        });

        JobAnalysisQueueService queue = new JobAnalysisQueueService(taskMapper, bossService, researchService, deepMock);
        queue.setConcurrency(1);
        try {
            var enq = queue.enqueueBossJobs(List.of(301L), false);
            Long taskId = enq.queuedTasks().get(0).getId();
            assertTrue(taskStreaming.await(3, TimeUnit.SECONDS), "任务应进入流式请求");

            long start = System.currentTimeMillis();
            queue.onShutdown();
            long shutdownMs = System.currentTimeMillis() - start;
            assertTrue(shutdownMs < 3_500L, "应用关停应立即断开在途流，不卡满 5s 等待，实际耗时=" + shutdownMs + "ms");

            JobAnalysisTaskEntity afterShutdown = taskMapper.selectById(taskId);
            assertNotNull(afterShutdown);
            assertNotEquals(JobAnalysisQueueService.STATUS_CANCELLED, afterShutdown.getStatus(),
                    "应用关停绝不可把任务误标为用户主动取消");

            // 模拟重启恢复：原中断任务恢复为可重试 FAILED
            int recovered = queue.recoverInterruptedTasks();
            assertEquals(1, recovered);
            JobAnalysisTaskEntity afterRecover = taskMapper.selectById(taskId);
            assertEquals(JobAnalysisQueueService.STATUS_FAILED, afterRecover.getStatus());
            assertTrue(afterRecover.getErrorMessage().contains("服务重启中断"));
        } finally {
            holdForever.countDown();
        }
    }

    @Test
    void trailingIdleTimeoutAfterUsageReceivedPreservesRealTokensInLedger() {
        CountDownLatch holdAfterUsage = new CountDownLatch(1);
        server.createContext("/usagehang/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"id\":\"uh\",\"model\":\"uh-m\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"{\\\"ok\\\":true}\"},\"finish_reason\":\"stop\"}]}");
                writeSse(os, "{\"id\":\"uh\",\"model\":\"uh-m\",\"choices\":[],\"usage\":{\"prompt_tokens\":40,\"completion_tokens\":16,\"total_tokens\":56}}");
                // 故意不发 [DONE] 也不关闭连接，等待空闲超时
                holdAfterUsage.await(5, TimeUnit.SECONDS);
            } catch (Exception ignore) {
            }
        });

        registerProvider("流尾挂起记账测试", "/usagehang/v1", "uh-m", "low", false);
        aiService.setLongTaskTimeoutsForTesting(3_000L, 1_000L, 300L);

        try {
            var ex = assertThrows(AiService.AiInvocationException.class,
                    () -> aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true));
            assertEquals("TIMEOUT_IDLE", ex.getErrorCode());
            assertTrue(ex.isUsageKnown(), "已收到真实 usage 后即便流尾超时也不得丢失已知用量");
            assertEquals(56, ex.getTotalTokens());

            assertEquals(56L, usageService.getTodayTokens(Set.of(AiScene.DEEP_ANALYSIS)));
            usageService.flushForTesting();
            var summary = usageService.summarize(7);
            assertEquals(56L, summary.getToday().getTotalTokens());
            assertEquals(true, diagnosticsService.getRecentEvents(1).getFirst().meta().get("usageKnown"));
        } finally {
            holdAfterUsage.countDown();
        }
    }

    @Test
    void nonStreamFallbackAfterStreamRejectedStillEnforcesLengthAndContentFilterWithoutRepair() {
        AtomicInteger lenHits = new AtomicInteger(0);
        AtomicInteger fltHits = new AtomicInteger(0);
        AtomicInteger backupHits = new AtomicInteger(0);

        server.createContext("/legacy-len/v1/chat/completions", exchange -> {
            lenHits.incrementAndGet();
            String reqStr = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JSONObject reqJson = new JSONObject(reqStr);
            if (reqJson.optBoolean("stream", false)) {
                byte[] err = "{\"error\":{\"message\":\"stream is not supported\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, err.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
                return;
            }
            byte[] body = "{\"id\":\"ll\",\"model\":\"m-ll\",\"choices\":[{\"message\":{\"content\":\"{\\\"partial\\\":\"},\"finish_reason\":\"length\"}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":10,\"total_tokens\":30}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
        });
        server.createContext("/legacy-flt/v1/chat/completions", exchange -> {
            fltHits.incrementAndGet();
            String reqStr = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JSONObject reqJson = new JSONObject(reqStr);
            if (reqJson.optBoolean("stream", false)) {
                byte[] err = "{\"error\":{\"message\":\"stream is not supported\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(400, err.length);
                try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
                return;
            }
            byte[] body = "{\"id\":\"lf\",\"model\":\"m-lf\",\"choices\":[{\"message\":{\"content\":\"{\\\"partial\\\":\"},\"finish_reason\":\"content_filter\"}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":10,\"total_tokens\":30}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
        });
        server.createContext("/legacy-bk/v1/chat/completions", exchange -> {
            backupHits.incrementAndGet();
            byte[] ok = "{\"model\":\"bk\",\"choices\":[{\"message\":{\"content\":\"{}\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, ok.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(ok); }
        });

        ProviderSummaryDto pLen = registerProvider("降级非流式长度截断", "/legacy-len/v1", "m-ll", "low", false);
        ProviderSummaryDto pFlt = registerProvider("降级非流式内容拦截", "/legacy-flt/v1", "m-lf", "low", false);
        registerProvider("降级兜底", "/legacy-bk/v1", "bk", "low", true);
        aiService.setLongTaskTimeoutsForTesting(4_000L, 1_500L, 1_500L);

        BossJobDataEntity job = new BossJobDataEntity();
        job.setId(4L);
        job.setEncryptId("job-legacy-trunc");
        job.setJobName("后端研发");
        job.setCompanyName("老中转科技");
        job.setSalary("20-30K");
        job.setLocation("北京");
        job.setJobDescription("负责服务端架构");

        PreferenceProfileService prefService = mock(PreferenceProfileService.class);
        when(prefService.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder().homeCity("北京").build());
        CompanyResearchService researchService = mock(CompanyResearchService.class);
        var snap = com.zeqi.application.scoring.dto.Phase3Models.CompanySnapshotDto.builder()
                .companyName("老中转科技").cityHint("北京").industry("").build();
        CompanyResearchService.CompanyResearchContext ctx = new CompanyResearchService.CompanyResearchContext(
                "老中转科技", false, "NONE", true, 1, null, null, snap, List.of(), List.of(), List.of(), 0);
        when(researchService.getOrResearchCompany(any(), any(), any(), anyBoolean(), any())).thenReturn(ctx);
        AiDeepAnalysisService deepService = new AiDeepAnalysisService(
                aiService, mock(ConfigService.class), mock(BossService.class),
                prefService, null, researchService, mock(WebSearchService.class));

        // 1. 400 降级非流式后命中 finish_reason=length -> 仅 2 次请求（无第 3 次 JSON 修复），且保留 30 token 账本
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder().sceneKey("DEEP_ANALYSIS")
                        .providerId(pLen.getId()).fallbackMode("POOL_AUTO").build()))
                .build());
        var lenEx = assertThrows(AiService.AiInvocationException.class, () -> deepService.analyzeBossJob(job, ctx));
        assertEquals("OUTPUT_TRUNCATED", lenEx.getErrorCode());
        assertFalse(lenEx.isRetryable());
        assertEquals(2, lenHits.get(), "400 降级非流式后遇到 length 截断绝不可触发第 3 次 JSON 修复");
        assertEquals(0, backupHits.get());
        assertEquals(30, lenEx.getTotalTokens());
        assertEquals("OUTPUT_TRUNCATED", diagnosticsService.getRecentEvents(1).getFirst().meta().get("result"));

        // 2. 400 降级非流式后命中 finish_reason=content_filter -> 仅 2 次请求，保留 30 token 账本
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder().sceneKey("DEEP_ANALYSIS")
                        .providerId(pFlt.getId()).fallbackMode("POOL_AUTO").build()))
                .build());
        var fltEx = assertThrows(AiService.AiInvocationException.class, () -> deepService.analyzeBossJob(job, ctx));
        assertEquals("CONTENT_FILTERED", fltEx.getErrorCode());
        assertFalse(fltEx.isRetryable());
        assertEquals(2, fltHits.get(), "400 降级非流式后遇到 content_filter 绝不可触发第 3 次 JSON 修复");
        assertEquals(0, backupHits.get());
        assertEquals(30, fltEx.getTotalTokens());
        assertEquals("CONTENT_FILTERED", diagnosticsService.getRecentEvents(1).getFirst().meta().get("result"));

        assertEquals(60L, usageService.getTodayTokens(Set.of(AiScene.DEEP_ANALYSIS)));
    }

    @Test
    void emptyPlainJsonWithUsageAndSseSameChunkErrorWithUsagePreserveLedgerTokensAndClampCustomErrorCode() {
        server.createContext("/empty-len/v1/chat/completions", exchange -> {
            byte[] body = "{\"id\":\"el\",\"model\":\"m-el\",\"choices\":[{\"message\":{\"content\":\"\"},\"finish_reason\":\"length\"}],\"usage\":{\"prompt_tokens\":18,\"completion_tokens\":12,\"total_tokens\":30}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
        });
        server.createContext("/empty-stop/v1/chat/completions", exchange -> {
            byte[] body = "{\"id\":\"es\",\"model\":\"m-es\",\"choices\":[{\"message\":{\"content\":\"\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":10,\"total_tokens\":30}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
        });
        server.createContext("/sse-err-usage/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                writeSse(os, "{\"error\":{\"code\":\"PrivateCustomerMarkerABC\",\"message\":\"custom upstream fail\"},\"usage\":{\"prompt_tokens\":40,\"completion_tokens\":16,\"total_tokens\":56}}");
            }
        });

        ProviderSummaryDto pEmptyLen = registerProvider("空正文长度截断", "/empty-len/v1", "m-el", "low", false);
        ProviderSummaryDto pEmptyStop = registerProvider("空正文正常结束", "/empty-stop/v1", "m-es", "low", false);
        ProviderSummaryDto pSseErr = registerProvider("同块错误与用量", "/sse-err-usage/v1", "m-se", "low", false);
        aiService.setLongTaskTimeoutsForTesting(3_000L, 1_000L, 1_000L);

        // 1. 普通 JSON 正文为空 + finish_reason=length -> 保留 30 token
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder().sceneKey("DEEP_ANALYSIS").providerId(pEmptyLen.getId()).build()))
                .build());
        var e1 = assertThrows(AiService.AiInvocationException.class,
                () -> aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true));
        assertEquals("OUTPUT_TRUNCATED", e1.getErrorCode());
        assertTrue(e1.isUsageKnown());
        assertEquals(30, e1.getTotalTokens());

        // 2. 普通 JSON 正文为空 + finish_reason=stop -> EMPTY_RESPONSE 且保留 30 token
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder().sceneKey("DEEP_ANALYSIS").providerId(pEmptyStop.getId()).build()))
                .build());
        var e2 = assertThrows(AiService.AiInvocationException.class,
                () -> aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true));
        assertEquals("EMPTY_RESPONSE", e2.getErrorCode());
        assertTrue(e2.getMessage().contains("AI 返回内容为空"));
        assertTrue(e2.isUsageKnown());
        assertEquals(30, e2.getTotalTokens());

        // 3. SSE 同块 error + usage -> 保留 56 token 且未知自定义错码收敛为 SSE_UNKNOWN，绝不泄露远端自定义标记
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder().sceneKey("DEEP_ANALYSIS").providerId(pSseErr.getId()).build()))
                .build());
        var e3 = assertThrows(AiService.AiInvocationException.class,
                () -> aiService.sendLongChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true));
        assertEquals("SSE_UNKNOWN", e3.getErrorCode());
        assertFalse(e3.isRetryable());
        assertTrue(e3.isUsageKnown());
        assertEquals(56, e3.getTotalTokens());

        var diagEvent = diagnosticsService.getRecentEvents(1).getFirst();
        assertEquals("SSE_ERROR", diagEvent.meta().get("result"));
        assertEquals("SSE_UNKNOWN", diagEvent.meta().get("errorCode"));
        assertEquals(true, diagEvent.meta().get("usageKnown"));
        assertFalse(diagEvent.summary().contains("PrivateCustomerMarkerABC"),
                "诊断摘要绝不可包含服务商自定义 error.code");

        // 账本累计 30 + 30 + 56 = 116 tokens
        assertEquals(116L, usageService.getTodayTokens(Set.of(AiScene.DEEP_ANALYSIS)));
        usageService.flushForTesting();
        assertEquals(116L, usageService.summarize(7).getToday().getTotalTokens());
    }

    private static String invokeClassifyFailure(Throwable t) {
        try {
            var m = JobAnalysisQueueService.class.getDeclaredMethod("classifyFailureMessage", Throwable.class);
            m.setAccessible(true);
            return (String) m.invoke(null, t);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void writeSse(OutputStream os, String json) throws java.io.IOException {
        os.write(("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8));
        os.flush();
    }
}
