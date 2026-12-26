package com.zeqi.application.ai;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.ai.AiRoutingModels.*;
import com.zeqi.application.ai.mapper.AiProviderProfileMapper;
import com.zeqi.application.ai.mapper.AiSceneRouteMapper;
import com.zeqi.application.ai.mapper.AiTokenUsageLogMapper;
import com.zeqi.application.ai.service.AiGatewayMirrorStore;
import com.zeqi.application.ai.service.AiProviderHealthTracker;
import com.zeqi.application.ai.service.AiRouteResolverService;
import com.zeqi.application.ai.service.AiTokenUsageService;
import com.zeqi.application.mapper.ConfigMapper;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.ConfigService;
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

import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiFallbackAndUsageTest {

    @TempDir
    Path tempDir;

    private SingleConnectionDataSource dataSource;
    private SqlSessionFactory sqlSessionFactory;
    private AiGatewayMirrorStore mirrorStore;
    private AiProviderHealthTracker healthTracker;
    private AiRouteResolverService routeResolver;
    private AiTokenUsageService usageService;
    private AiService aiService;
    private AtomicReference<Instant> fakeNow;

    @BeforeEach
    void setUp() throws Exception {
        Path dbFile = tempDir.resolve("t31-fallback-usage.db");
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
        }

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(ConfigMapper.class);
        cfg.addMapper(AiProviderProfileMapper.class);
        cfg.addMapper(AiSceneRouteMapper.class);
        cfg.addMapper(AiTokenUsageLogMapper.class);
        cfg.setEnvironment(new Environment("test", new JdbcTransactionFactory(), dataSource));
        sqlSessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);

        ConfigMapper configMapper = autoCommitMapper(ConfigMapper.class);
        AiProviderProfileMapper providerMapper = autoCommitMapper(AiProviderProfileMapper.class);
        AiSceneRouteMapper routeMapper = autoCommitMapper(AiSceneRouteMapper.class);
        AiTokenUsageLogMapper usageMapper = autoCommitMapper(AiTokenUsageLogMapper.class);

        fakeNow = new AtomicReference<>(Instant.parse("2026-12-27T02:00:00Z"));
        Clock controllableClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("Asia/Shanghai"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return fakeNow.get(); }
        };

        mirrorStore = new AiGatewayMirrorStore(configMapper, providerMapper, routeMapper);
        healthTracker = new AiProviderHealthTracker(controllableClock);
        routeResolver = new AiRouteResolverService(mirrorStore, healthTracker);
        usageService = new AiTokenUsageService(usageMapper, controllableClock);

        ConfigService mockConfig = mock(ConfigService.class);
        when(mockConfig.getConfigValue("AI_PROXY")).thenReturn("http://127.0.0.1:7897");
        aiService = new AiService(mockConfig, null);
        aiService.setRoutingCollaboratorsForTesting(routeResolver, healthTracker, usageService);
    }

    @AfterEach
    void tearDown() {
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

    @Test
    void httpClientEnforcesRedirectNeverAndDirectSkipsGlobalProxy() throws Exception {
        URI external = URI.create("https://api.deepseek.com/v1/chat/completions");

        // ProxyMode.DIRECT 必须显式忽略数据库 AI_PROXY 与环境变量
        HttpClient directClient = invokeBuildHttpClient(external, ProxyDirective.direct(), 15);
        assertEquals(HttpClient.Redirect.NEVER, directClient.followRedirects());
        assertTrue(directClient.proxy().isEmpty(), "DIRECT 模式绝不能挂全局 AI_PROXY");

        // ProxyMode.FOLLOW_GLOBAL 读取全局 AI_PROXY
        HttpClient globalClient = invokeBuildHttpClient(external, ProxyDirective.followGlobal(), 15);
        assertEquals(HttpClient.Redirect.NEVER, globalClient.followRedirects());
        assertTrue(globalClient.proxy().isPresent(), "FOLLOW_GLOBAL 应应用全局 AI_PROXY");

        // 本机回环始终强制直连
        HttpClient localClient = invokeBuildHttpClient(URI.create("http://127.0.0.1:11434/v1/chat/completions"),
                ProxyDirective.custom("http://127.0.0.1:7897"), 15);
        assertTrue(localClient.proxy().isEmpty(), "本机回环端点必须强制直连");
    }

    private HttpClient invokeBuildHttpClient(URI uri, ProxyDirective directive, int timeout) throws Exception {
        var m = AiService.class.getDeclaredMethod("buildHttpClientForTesting", URI.class, ProxyDirective.class, int.class);
        m.setAccessible(true);
        return (HttpClient) m.invoke(aiService, uri, directive, timeout);
    }

    @Test
    void rateLimitAndQuotaExhaustedTriggerSingleHopFallbackAndHealthCooldownWithoutAmplification() {
        ProviderSummaryDto p1 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("主 DeepSeek")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-primary-secret-0001")
                .defaultModel("deepseek-chat")
                .proxyMode("DIRECT")
                .currency("CNY")
                .inputPricePer1m(2.0)
                .outputPricePer1m(8.0)
                .build());
        ProviderSummaryDto p2 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("兜底 OpenRouter")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://openrouter.ai/api/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-fallback-secret-0002")
                .defaultModel("openai/gpt-4o-mini")
                .proxyMode("DIRECT")
                .allowAsFallback(true)
                .currency("USD")
                .inputPricePer1m(0.15)
                .outputPricePer1m(0.6)
                .build());

        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder()
                        .sceneKey("DEEP_ANALYSIS")
                        .providerId(p1.getId())
                        .fallbackMode("POOL_AUTO")
                        .build()))
                .build());

        List<String> calledEndpoints = new ArrayList<>();
        aiService.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeoutSec) -> {
            calledEndpoints.add(endpoint);
            if (endpoint.contains("deepseek.com")) {
                return new AiService.RawJsonResponse(402, "{\"error\":{\"message\":\"insufficient balance sk-primary-secret-0001\"}}");
            }
            return new AiService.RawJsonResponse(200, """
                    {
                      "id": "fb-1",
                      "model": "openai/gpt-4o-mini",
                      "choices": [{"message": {"role": "assistant", "content": "{\\"ok\\":true}"}}],
                      "usage": {
                        "prompt_tokens": 1000,
                        "completion_tokens": 500,
                        "total_tokens": 1500,
                        "prompt_tokens_details": {"cached_tokens": 400}
                      }
                    }
                    """);
        });

        // 1. 主路返回 402 -> 内层立即早退（不切 Responses 放大）-> 外层精确单跳到 OpenRouter 成功
        AiService.AiChatResult res = aiService.sendChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true, 60);
        assertEquals("{\"ok\":true}", res.content());
        assertEquals(400, res.cachedTokens());
        assertEquals(2, calledEndpoints.size(), "主路早退 + 单跳兜底总共只能发出 2 次远端请求");
        assertTrue(calledEndpoints.get(0).contains("deepseek.com"));
        assertTrue(calledEndpoints.get(1).contains("openrouter.ai"));

        // 2. 主卡命中 402 应立即进入 10 分钟 QUOTA_EXHAUSTED 冷却
        HealthSnapshot snap = healthTracker.getHealth(p1.getId());
        assertEquals(HealthStatus.QUOTA_EXHAUSTED, snap.status());
        assertTrue(snap.cooldownRemainingSeconds() > 500);

        // 3. 冷却期间再次发起请求，应直接跳过主卡走兜底（仅发 1 次请求）
        calledEndpoints.clear();
        AiService.AiChatResult res2 = aiService.sendChatCompletion(AiScene.DEEP_ANALYSIS, "sys", "usr", true, 60);
        assertEquals(1, calledEndpoints.size());
        assertTrue(calledEndpoints.get(0).contains("openrouter.ai"));

        // 4. 账本验证：同步日计数零低估 + CNY/USD 分币种独立汇总 + 缓存 Token 解析
        assertEquals(3000L, usageService.getTodayTokens(Set.of(AiScene.DEEP_ANALYSIS)));
        usageService.flushForTesting();
        UsageSummaryDto summary = usageService.summarize(30);
        assertEquals(3, summary.getToday().getCalls(), "主路失败1次 + 兜底成功2次 = 3条实发记录");
        assertEquals(2, summary.getToday().getFallbackCalls());
        assertEquals(800L, summary.getToday().getCachedTokens());
        assertTrue(summary.getToday().getCostByCurrency().containsKey("USD"));
        assertFalse(summary.getToday().getCostByCurrency().containsKey("CNY"), "主路失败不应计入 CNY 费用");

        // 5. 手动测通成功（或冷却到期）立即解冻主卡
        healthTracker.clearCooldown(p1.getId());
        assertEquals(HealthStatus.HEALTHY, healthTracker.getHealth(p1.getId()).status());
    }

    @Test
    void nonRetryableErrorsDoNotFallbackAndSecretsAreRedacted() {
        ProviderSummaryDto p1 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("主卡")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-topsecret-do-not-leak")
                .defaultModel("deepseek-chat")
                .proxyMode("DIRECT")
                .build());
        ProviderSummaryDto p2 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("备卡")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://openrouter.ai/api/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-backup-key-9999")
                .defaultModel("openai/gpt-4o-mini")
                .allowAsFallback(true)
                .build());

        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder()
                        .sceneKey("QUICK_ASSIST")
                        .providerId(p1.getId())
                        .fallbackMode("SPECIFIC")
                        .fallbackProviderId(p2.getId())
                        .build()))
                .build());

        AtomicInteger calls = new AtomicInteger(0);
        aiService.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeoutSec) -> {
            calls.incrementAndGet();
            return new AiService.RawJsonResponse(401, "{\"error\":\"invalid key sk-topsecret-do-not-leak\"}");
        });

        AiService.AiInvocationException err = assertThrows(AiService.AiInvocationException.class,
                () -> aiService.sendChatCompletion(AiScene.QUICK_ASSIST, "sys", "usr", false, 30));
        assertEquals(401, err.getHttpStatus());
        assertFalse(err.isRetryable());
        assertEquals(1, calls.get(), "401 鉴权失败严禁触发兜底");
        assertFalse(err.getMessage().contains("sk-topsecret-do-not-leak"), "报错消息严禁包含明文 API Key");

        ResolvedAiTarget target = routeResolver.resolve(AiScene.QUICK_ASSIST).orElseThrow().primary();
        assertFalse(target.toString().contains("sk-topsecret-do-not-leak"), "ResolvedAiTarget.toString() 严禁包含明文 API Key");
    }

    @Test
    void webSearch429TriggersSingleHopFallback() {
        ProviderSummaryDto p1 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("主联网卡")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://open.bigmodel.cn/api/paas/v4")
                .apiKeyAction("REPLACE")
                .apiKey("sk-zhipu-111111")
                .defaultModel("glm-4.5")
                .capabilities(ProviderCapabilities.builder().supportsNativeSearch(true).build())
                .build());
        ProviderSummaryDto p2 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("备联网卡")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.hunyuan.cloud.tencent.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-hunyuan-222222")
                .defaultModel("hunyuan-turbos-latest")
                .allowAsFallback(true)
                .capabilities(ProviderCapabilities.builder().supportsNativeSearch(true).build())
                .build());

        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder()
                        .sceneKey("WEB_SEARCH")
                        .providerId(p1.getId())
                        .fallbackMode("POOL_AUTO")
                        .build()))
                .build());

        aiService.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeoutSec) -> {
            if (endpoint.contains("bigmodel.cn")) {
                return new AiService.RawJsonResponse(429, "{\"error\":{\"message\":\"rate limit\"}}");
            }
            return new AiService.RawJsonResponse(200, """
                    {
                      "choices": [{"message": {"role": "assistant", "content": "{\\"businessSummary\\":\\"正常运营\\"}"}}],
                      "search_info": {"search_results": [{"title": "新闻", "url": "https://example.com/news/1"}]}
                    }
                    """);
        });

        AiService.AiChatResult res = aiService.sendWebSearchCompletion(AiScene.WEB_SEARCH, "sys", "usr", 45);
        assertTrue(res.webSearchApplied());
        assertEquals(1, res.citations().size());
        assertTrue(res.endpointUsed().contains("hunyuan.cloud.tencent.com"));
    }

    @Test
    void multiDialectWebSearchBailsOutOnRetryableFailureAndUsageSortsDescendingAndQuotaNotShortened() {
        // 1. 多协议预设（阿里云百炼：[DASHSCOPE_NATIVE, OPENAI_RESPONSES]）协议 1 命中 503 必须立即早退触发单跳兜底，严禁继续发协议 2
        ProviderSummaryDto dashscope = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("阿里云百炼主联网")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-dashscope-111111")
                .defaultModel("qwen-plus")
                .capabilities(ProviderCapabilities.builder().supportsNativeSearch(true).build())
                .build());
        ProviderSummaryDto hunyuan = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("腾讯混元备联网")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.hunyuan.cloud.tencent.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-hunyuan-222222")
                .defaultModel("hunyuan-turbos-latest")
                .allowAsFallback(true)
                .capabilities(ProviderCapabilities.builder().supportsNativeSearch(true).build())
                .build());
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder()
                        .sceneKey("WEB_SEARCH")
                        .providerId(dashscope.getId())
                        .fallbackMode("POOL_AUTO")
                        .build()))
                .build());

        AtomicInteger dashscopeCalls = new AtomicInteger(0);
        aiService.setRawJsonTransportForTesting((endpoint, apiKey, proxy, payload, timeoutSec) -> {
            if (endpoint.contains("dashscope.aliyuncs.com")) {
                int n = dashscopeCalls.incrementAndGet();
                if (n == 1) {
                    return new AiService.RawJsonResponse(503, "{\"error\":{\"message\":\"service unavailable\"}}");
                }
                // 如果错误地继续尝试协议 2 并返回 400，旧实现会吞掉外层兜底
                return new AiService.RawJsonResponse(400, "{\"error\":{\"message\":\"unsupported responses\"}}");
            }
            return new AiService.RawJsonResponse(200, """
                    {
                      "choices": [{"message": {"role": "assistant", "content": "{\\"businessSummary\\":\\"正常运营\\"}"}}],
                      "search_info": {"search_results": [{"title": "新闻", "url": "https://example.com/news/2"}]}
                    }
                    """);
        });

        AiService.AiChatResult res = aiService.sendWebSearchCompletion(AiScene.WEB_SEARCH, "sys", "usr", 45);
        assertEquals(1, dashscopeCalls.get(), "百炼协议 1 返回 503 后必须立即早退，绝不再尝试协议 2 放大请求");
        assertTrue(res.webSearchApplied(), "必须成功触发外层单跳兜底到混元");
        assertTrue(res.endpointUsed().contains("hunyuan.cloud.tencent.com"));

        // 2. 用量账本 byScene / byProvider 必须按 totalTokens 降序排列
        usageService.clearAll();
        usageService.record(new UsageRecordEvent(AiScene.QUICK_ASSIST, dashscope.getId(), "低消耗卡", "qwen-plus",
                100, 50, 0, 150, true, 1.0, 2.0, false, "CNY", 100L, true, false, null, null));
        usageService.record(new UsageRecordEvent(AiScene.DEEP_ANALYSIS, hunyuan.getId(), "高消耗卡", "hunyuan",
                2000, 1000, 0, 3000, true, 1.0, 2.0, false, "CNY", 200L, true, false, null, null));
        usageService.flushForTesting();
        UsageSummaryDto summary = usageService.summarize(30);
        assertEquals(2, summary.getByScene().size());
        assertEquals("DEEP_ANALYSIS", summary.getByScene().get(0).getSceneKey(), "高消耗场景必须排在首位");
        assertEquals(hunyuan.getId(), summary.getByProvider().get(0).getProviderId(), "高消耗渠道必须排在首位");

        // 3. 命中 402 后并发再命中 503 不得把 10 分钟 QUOTA_EXHAUSTED 降级缩短为 3 分钟 COOLDOWN
        healthTracker.clearAll();
        healthTracker.recordQuotaExhausted("p_quota", "HTTP_402");
        healthTracker.recordRetryableFailure("p_quota", "HTTP_503");
        HealthSnapshot snap = healthTracker.getHealth("p_quota");
        assertEquals(HealthStatus.QUOTA_EXHAUSTED, snap.status());
        assertTrue(snap.cooldownRemainingSeconds() > 500, "402 的 10 分钟冷却不得被后续可重试故障缩短为 3 分钟");
    }

    @Test
    void cachedTokensExtractorSupportsMajorFormats() {
        assertEquals(120, AiService.extractCachedTokens(new JSONObject("{\"prompt_tokens_details\":{\"cached_tokens\":120}}")));
        assertEquals(240, AiService.extractCachedTokens(new JSONObject("{\"input_tokens_details\":{\"cached_tokens\":240}}")));
        assertEquals(360, AiService.extractCachedTokens(new JSONObject("{\"prompt_cache_hit_tokens\":360}")));
        assertEquals(480, AiService.extractCachedTokens(new JSONObject("{\"cache_read_input_tokens\":480}")));
        assertEquals(0, AiService.extractCachedTokens(new JSONObject("{}")));
    }
}
