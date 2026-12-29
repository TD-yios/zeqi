package com.zeqi.application.ai;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.ai.AiRoutingModels.*;
import com.zeqi.application.ai.entity.AiProviderProfileEntity;
import com.zeqi.application.ai.entity.AiSceneRouteEntity;
import com.zeqi.application.ai.mapper.AiProviderProfileMapper;
import com.zeqi.application.ai.mapper.AiSceneRouteMapper;
import com.zeqi.application.ai.mapper.AiTokenUsageLogMapper;
import com.zeqi.application.ai.service.AiGatewayMirrorStore;
import com.zeqi.application.ai.service.AiProviderHealthTracker;
import com.zeqi.application.ai.service.AiRouteResolverService;
import com.zeqi.application.entity.ConfigEntity;
import com.zeqi.application.mapper.ConfigMapper;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.service.ConfigService;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class AiGatewayMirrorStoreAndRoutingTest {

    @TempDir
    Path tempDir;

    private SingleConnectionDataSource dataSource;
    private SqlSessionFactory sqlSessionFactory;
    private ConfigMapper configMapper;
    private AiProviderProfileMapper providerMapper;
    private AiSceneRouteMapper routeMapper;
    private AiTokenUsageLogMapper usageMapper;
    private AiGatewayMirrorStore mirrorStore;
    private AiProviderHealthTracker healthTracker;
    private AiRouteResolverService routeResolver;
    private ConfigService configService;

    @BeforeEach
    void setUp() throws Exception {
        Path dbFile = tempDir.resolve("t31-test.db");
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

        configMapper = autoCommitMapper(ConfigMapper.class);
        providerMapper = autoCommitMapper(AiProviderProfileMapper.class);
        routeMapper = autoCommitMapper(AiSceneRouteMapper.class);
        usageMapper = autoCommitMapper(AiTokenUsageLogMapper.class);

        mirrorStore = new AiGatewayMirrorStore(configMapper, providerMapper, routeMapper);
        healthTracker = new AiProviderHealthTracker();
        routeResolver = new AiRouteResolverService(mirrorStore, healthTracker);
        configService = new ConfigService(configMapper, null, null, null, null);
        configService.setAiGatewayMirrorStoreForTesting(mirrorStore);
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) {
            dataSource.destroy();
        }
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
    void legacyMigrationRunsOnceAndDoesNotResurrectAfterUserClearsPool() {
        // 预置旧 config 表数据
        insertLegacyConfig("BASE_URL", "https://api.deepseek.com/v1");
        insertLegacyConfig("API_KEY", "sk-legacy-real-secret-9a2f");
        insertLegacyConfig("MODEL", "deepseek-chat");
        insertLegacyConfig("AI_REASONING_EFFORT", "medium");

        mirrorStore.ensureLegacyMigratedIfNeeded();

        List<ProviderSummaryDto> providers = routeResolver.listProviderSummaries();
        assertEquals(1, providers.size());
        ProviderSummaryDto primary = providers.get(0);
        assertEquals("primary", primary.getId());
        assertTrue(primary.isPrimary());
        assertEquals("DeepSeek", primary.getName());
        assertEquals("sk-****9a2f", primary.getApiKeyMasked());
        assertEquals("medium", primary.getReasoningEffort());
        assertEquals("1", configService.getConfigValue(AiGatewayMirrorStore.KEY_MIGRATED_V1));

        // 用户主动清空唯一卡进入 0-Key
        routeResolver.deleteProvider("primary");
        assertTrue(routeResolver.listProviderSummaries().isEmpty());
        assertEquals("", configService.getConfigValue("API_KEY"));
        assertEquals("1", configService.getConfigValue(AiGatewayMirrorStore.KEY_MIGRATED_V1));

        // 模拟重新写入旧值前/或应用重启：即使再次触发迁移，也不应复活已清空的模型
        mirrorStore.ensureLegacyMigratedIfNeeded();
        assertTrue(routeResolver.listProviderSummaries().isEmpty(), "已打一次性迁移标记，重启不应误复活已清空模型");
    }

    @Test
    void singlePrimaryUniqueIndexAndBidirectionalMirrorWithOptimisticLock() throws Exception {
        ProviderSummaryDto p1 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("DeepSeek 官方")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-deepseek-11112222")
                .defaultModel("deepseek-chat")
                .proxyMode("DIRECT")
                .build());
        assertTrue(p1.isPrimary());
        assertEquals("https://api.deepseek.com/v1", configService.getConfigValue("BASE_URL"));
        assertEquals("sk-deepseek-11112222", configService.getConfigValue("API_KEY"));

        ProviderSummaryDto p2 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("阿里云百炼")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-dashscope-33334444")
                .defaultModel("qwen-plus")
                .proxyMode("DIRECT")
                .allowAsFallback(true)
                .build());
        assertFalse(p2.isPrimary());

        // 数据库级唯一部分索引物理防双主力
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            assertThrows(Exception.class, () -> stmt.executeUpdate(
                    "UPDATE ai_provider_profile SET is_primary = 1 WHERE id = '" + p2.getId() + "'"));
        }

        // 合法切主并同步镜像到 config
        ProviderSummaryDto promoted = routeResolver.setPrimary(p2.getId());
        assertTrue(promoted.isPrimary());
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1", configService.getConfigValue("BASE_URL"));
        assertEquals("sk-dashscope-33334444", configService.getConfigValue("API_KEY"));
        assertEquals("qwen-plus", configService.getConfigValue("MODEL"));

        // 反向镜像：通过旧 ConfigService 写 MODEL / API_KEY 自动同步至当前主力卡
        configService.batchUpdateConfigs(Map.of("MODEL", "qwen-max"));
        AiProviderProfileEntity syncedPrimary = mirrorStore.findPrimaryProvider();
        assertEquals("qwen-max", syncedPrimary.getDefaultModel());

        // 乐观锁：使用过期 version 提交更新必须拒绝
        assertThrows(IllegalStateException.class, () -> routeResolver.saveProvider(SaveProviderRequest.builder()
                .id(p2.getId())
                .version(1)
                .name("过期版本修改")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1")
                .apiKeyAction("KEEP")
                .defaultModel("qwen-max")
                .proxyMode("DIRECT")
                .build()));
    }

    @Test
    void triStateApiKeyOriginGuardSentinelRejectionAndOllamaBlankKey() {
        ProviderSummaryDto p1 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("主模型")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-real-secret-9988")
                .defaultModel("deepseek-chat")
                .proxyMode("DIRECT")
                .build());

        // 1. 拒收掩码哨兵值
        assertThrows(IllegalArgumentException.class, () -> routeResolver.saveProvider(SaveProviderRequest.builder()
                .id(p1.getId())
                .name("主模型")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-****9988")
                .defaultModel("deepseek-chat")
                .build()));
        assertThrows(IllegalArgumentException.class, () ->
                configService.batchUpdateConfigs(Map.of("API_KEY", "sk-****9988")));

        // 2. 换域 Origin 变更禁止 KEEP 复用旧密钥
        assertThrows(IllegalArgumentException.class, () -> routeResolver.saveProvider(SaveProviderRequest.builder()
                .id(p1.getId())
                .name("换域测试")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://evil.example.com/v1")
                .apiKeyAction("KEEP")
                .defaultModel("deepseek-chat")
                .build()));
        assertThrows(IllegalArgumentException.class, () -> routeResolver.resolveProbeTarget(
                ProviderProbeRequest.builder()
                        .id(p1.getId())
                        .baseUrl("https://evil.example.com/v1")
                        .apiKeyAction("KEEP")
                        .model("deepseek-chat")
                        .build(), true));

        // 3. 本地 Ollama 允许 CLEAR 免 Key 且默认强制直连
        ProviderSummaryDto ollama = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("本地 Ollama")
                .protocol("OLLAMA")
                .baseUrl("http://127.0.0.1:11434/v1")
                .apiKeyAction("CLEAR")
                .defaultModel("qwen2.5:14b")
                .proxyMode("FOLLOW_GLOBAL")
                .build());
        assertFalse(ollama.isHasApiKey());
        assertEquals("DIRECT", ollama.getProxyMode());

        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder()
                        .sceneKey("QUICK_ASSIST")
                        .providerId(ollama.getId())
                        .fallbackMode("OFF")
                        .build()))
                .build());
        assertTrue(routeResolver.isSceneConfigured(AiScene.QUICK_ASSIST));
        ResolvedAiRoute resolved = routeResolver.resolve(AiScene.QUICK_ASSIST).orElseThrow();
        assertEquals("", resolved.primary().apiKey());
        assertEquals(ProxyMode.DIRECT, resolved.primary().proxyDirective().mode());
    }

    @Test
    void poolAutoFallbackRespectsAllowAsFallbackAndCapabilityFilterAndDeleteCleansRoutes() {
        ProviderSummaryDto deepseek = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("DeepSeek")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-ds-11111111")
                .defaultModel("deepseek-chat")
                .proxyMode("DIRECT")
                .capabilities(ProviderCapabilities.builder().supportsNativeSearch(false).supportsVision(false).build())
                .build());

        // 高价卡：未勾选 allowAsFallback，绝不能被 POOL_AUTO 自动选中
        ProviderSummaryDto expensive = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("昂贵高价卡")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.openai.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-oa-22222222")
                .defaultModel("gpt-5")
                .allowAsFallback(false)
                .capabilities(ProviderCapabilities.builder().supportsNativeSearch(true).supportsVision(true).build())
                .build());

        // 低价备选卡：勾选 allowAsFallback，支持联网但不支持识图
        ProviderSummaryDto bailian = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("百炼备选")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-bl-33333333")
                .defaultModel("qwen-plus")
                .allowAsFallback(true)
                .capabilities(ProviderCapabilities.builder().supportsNativeSearch(true).supportsVision(false).build())
                .modelMetaOverrides(Map.of("qwen-vl-max", ModelMetaOverride.builder()
                        .inputPricePer1m(3.0).outputPricePer1m(9.0).supportsVision(true).build()))
                .build());

        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(
                        SceneRouteItemRequest.builder().sceneKey("WEB_SEARCH").providerId(deepseek.getId()).fallbackMode("POOL_AUTO").build(),
                        SceneRouteItemRequest.builder().sceneKey("VISION_EXTRACT").providerId(deepseek.getId()).fallbackMode("POOL_AUTO").build(),
                        SceneRouteItemRequest.builder().sceneKey("RESUME_OPTIMIZE").providerId(bailian.getId()).modelOverride("qwen-vl-max").fallbackMode("SPECIFIC").fallbackProviderId(expensive.getId()).build()
                ))
                .build());

        // WEB_SEARCH 的 POOL_AUTO 应跳过未授权的高价卡，选中百炼
        ResolvedAiRoute webRoute = routeResolver.resolve(AiScene.WEB_SEARCH).orElseThrow();
        assertNotNull(webRoute.fallback());
        assertEquals(bailian.getId(), webRoute.fallback().providerId());

        // VISION_EXTRACT 的 POOL_AUTO：百炼不支持识图，高价卡未授权兜底，因此不应乱切高价卡
        ResolvedAiRoute visionRoute = routeResolver.resolve(AiScene.VISION_EXTRACT).orElseThrow();
        assertNull(visionRoute.fallback(), "绝不能擅自切到未勾选 allowAsFallback 的高价卡");

        // 同卡模型级单价覆写生效
        ResolvedAiRoute resumeRoute = routeResolver.resolve(AiScene.RESUME_OPTIMIZE).orElseThrow();
        assertEquals(3.0, resumeRoute.primary().inputPricePer1m());
        assertEquals(9.0, resumeRoute.primary().outputPricePer1m());

        // 删除百炼：同事务自动清理场景引用
        AiGatewayMirrorStore.DeleteProviderOutcome del = routeResolver.deleteProvider(bailian.getId());
        assertTrue(del.resetSceneKeys().contains("RESUME_OPTIMIZE"));
        AiSceneRouteEntity afterDel = mirrorStore.findRouteBySceneKey("RESUME_OPTIMIZE");
        assertNull(afterDel.getProviderId());
        assertNull(afterDel.getModelOverride());

        // 将已指派具体渠道的 WEB_SEARCH 改回“跟随主力（providerId = null）”也必须真正落 NULL
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder()
                        .sceneKey("WEB_SEARCH")
                        .providerId(null)
                        .modelOverride(null)
                        .fallbackMode("OFF")
                        .build()))
                .build());
        AiSceneRouteEntity resetWeb = mirrorStore.findRouteBySceneKey("WEB_SEARCH");
        assertNull(resetWeb.getProviderId());
        assertEquals("OFF", resetWeb.getFallbackMode());
    }

    @Test
    void templateDbWhitelistExcludesAllThreeNewTablesAndStaticGuardHasNoDirectLegacyAiChecks() throws Exception {
        // 1. 纯净模板库白名单审计：3 张新表绝不出现在 PRESERVED_DICTIONARY_TABLES
        String buildCleanSrc = Files.readString(Path.of("scripts/BuildCleanTemplateDb.java"));
        assertFalse(buildCleanSrc.contains("ai_provider_profile"), "ai_provider_profile 严禁加入纯净模板库白名单");
        assertFalse(buildCleanSrc.contains("ai_scene_route"), "ai_scene_route 严禁加入纯净模板库白名单");
        assertFalse(buildCleanSrc.contains("ai_token_usage_log"), "ai_token_usage_log 严禁加入纯净模板库白名单");

        // 2. 全仓静态门禁：除底层兼容/镜像类外，不允许业务 Service 残留直接读取 BASE_URL/API_KEY/MODEL 的旧判空
        Set<String> allowedFiles = Set.of(
                "ConfigService.java",
                "ConfigController.java",
                "AiService.java",
                "AiGatewayMirrorStore.java",
                "AiRouteResolverService.java",
                "WebSearchService.java"
        );
        Pattern directKeyRead = Pattern.compile("getConfigValue\\(\"BASE_URL\"\\)|getConfigValue\\(\"API_KEY\"\\)|getConfigValue\\(\"MODEL\"\\)");
        List<String> violations = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(Path.of("src/main/java"))) {
            for (Path p : walk.filter(f -> f.toString().endsWith(".java")).toList()) {
                String fileName = p.getFileName().toString();
                if (allowedFiles.contains(fileName)) continue;
                String src = Files.readString(p);
                if (directKeyRead.matcher(src).find()) {
                    violations.add(p.toString());
                }
            }
        }
        assertTrue(violations.isEmpty(), "检测到业务层残留直接读取旧 AI 键的判空，请统一收口至 AiRouteResolverService: " + violations);
    }

    @Test
    void editNonPrimaryPartialUpdateProxyValidationCooldownAndProbeMetadataRegressions() {
        ProviderSummaryDto p1 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("我的主力卡")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-p1-secret-1111")
                .defaultModel("deepseek-chat")
                .proxyMode("CUSTOM")
                .proxyUrl("http://127.0.0.1:7897")
                .reasoningEffort("high")
                .currency("USD")
                .inputPricePer1m(1.5)
                .outputPricePer1m(4.5)
                .allowAsFallback(true)
                .build());
        ProviderSummaryDto p2 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("备用百炼卡")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-p2-secret-2222")
                .defaultModel("qwen-plus")
                .proxyMode("DIRECT")
                .allowAsFallback(true)
                .build());

        // 1. 编辑非主力卡不应触发 is_primary=NULL SQLite NOT NULL 崩溃
        ProviderSummaryDto updatedP2 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .id(p2.getId())
                .version(p2.getVersion())
                .name("备用百炼卡-改名")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1")
                .apiKeyAction("KEEP")
                .defaultModel("qwen-max")
                .proxyMode("DIRECT")
                .primary(false)
                .allowAsFallback(true)
                .enabled(true)
                .build());
        assertFalse(updatedP2.isPrimary());
        assertEquals("qwen-max", updatedP2.getDefaultModel());
        assertEquals("备用百炼卡-改名", updatedP2.getName());

        // 2. 过期版本提交 makePrimary=true 拒绝时，绝不把原主力清成无主力
        assertThrows(IllegalStateException.class, () -> routeResolver.saveProvider(SaveProviderRequest.builder()
                .id(updatedP2.getId())
                .version(1)
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1")
                .apiKeyAction("KEEP")
                .defaultModel("qwen-max")
                .primary(true)
                .build()));
        assertNotNull(mirrorStore.findPrimaryProvider());
        assertEquals(p1.getId(), mirrorStore.findPrimaryProvider().getId());

        // 3. 局部更新（如新手引导省略可选字段）必须保留原有自定义名称、代理、思考强度、币种与容灾开关
        ProviderSummaryDto partialP1 = routeResolver.saveProvider(SaveProviderRequest.builder()
                .id(p1.getId())
                .version(p1.getVersion())
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyAction("KEEP")
                .defaultModel("deepseek-reasoner")
                .inputPricePer1m(1.5)
                .outputPricePer1m(4.5)
                .primary(true)
                .build());
        assertEquals("我的主力卡", partialP1.getName());
        assertEquals("CUSTOM", partialP1.getProxyMode());
        assertEquals("http://127.0.0.1:7897", partialP1.getProxyUrl());
        assertEquals("high", partialP1.getReasoningEffort());
        assertEquals("USD", partialP1.getCurrency());
        assertTrue(partialP1.isAllowAsFallback());

        // 3b. 跨厂商/跨协议切换已有卡且省略 name/capabilities/currency 时，必须按新地址重新推断，不粘连旧卡名、USD 与本地免费标记
        ProviderSummaryDto switchedToOllama = routeResolver.saveProvider(SaveProviderRequest.builder()
                .id(partialP1.getId())
                .version(partialP1.getVersion())
                .protocol("OLLAMA")
                .baseUrl("http://127.0.0.1:11434/v1")
                .apiKeyAction("CLEAR")
                .defaultModel("qwen2.5:14b")
                .primary(true)
                .build());
        assertEquals("本地 Ollama", switchedToOllama.getName());
        assertEquals("CNY", switchedToOllama.getCurrency());
        assertTrue(Boolean.TRUE.equals(switchedToOllama.getCapabilities().getIsFreeOrLocal()));

        ProviderSummaryDto switchedBackCloud = routeResolver.saveProvider(SaveProviderRequest.builder()
                .id(switchedToOllama.getId())
                .version(switchedToOllama.getVersion())
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-p1-secret-1111")
                .defaultModel("deepseek-chat")
                .primary(true)
                .build());
        assertEquals("DeepSeek", switchedBackCloud.getName());
        assertEquals("CNY", switchedBackCloud.getCurrency());
        assertNotEquals(Boolean.TRUE, switchedBackCloud.getCapabilities().getIsFreeOrLocal(), "从 Ollama 换回云端时严禁粘连 isFreeOrLocal=true");
        partialP1 = switchedBackCloud;

        // 4. CUSTOM 代理缺少端口或非法协议时必须在保存时拦截
        assertThrows(IllegalArgumentException.class, () -> routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("坏代理卡")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.openai.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-bad-proxy-1234")
                .defaultModel("gpt-4o-mini")
                .proxyMode("CUSTOM")
                .proxyUrl("http://127.0.0.1")
                .build()));
        assertThrows(IllegalArgumentException.class, () -> routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("坏协议代理卡")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.openai.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-bad-proxy-5678")
                .defaultModel("gpt-4o-mini")
                .proxyMode("CUSTOM")
                .proxyUrl("socks5://127.0.0.1:1080")
                .build()));

        // 5. POOL_AUTO 在唯一候选处于 QUOTA_EXHAUSTED 冷却时必须返回 null，且拉取模型缓存不应解冻 402 或洗掉测通结果
        routeResolver.recordProbeOutcome(updatedP2.getId(), false, "余额不足", 123, null, null);
        healthTracker.recordQuotaExhausted(updatedP2.getId(), "HTTP_402");
        routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder()
                        .sceneKey("DEEP_ANALYSIS")
                        .providerId(partialP1.getId())
                        .fallbackMode("POOL_AUTO")
                        .build()))
                .build());
        ResolvedAiRoute routeDuringCooldown = routeResolver.resolve(AiScene.DEEP_ANALYSIS).orElseThrow();
        assertNull(routeDuringCooldown.fallback(), "冷却/402 中的备选卡不应被 POOL_AUTO 返回");

        routeResolver.cacheProviderModels(updatedP2.getId(), List.of("qwen-plus", "qwen-max"));
        assertEquals(HealthStatus.QUOTA_EXHAUSTED, healthTracker.getHealth(updatedP2.getId()).status(), "拉取模型不得清除 402 冷却");
        AiProviderProfileEntity afterCache = mirrorStore.findProviderById(updatedP2.getId());
        assertEquals("FAIL", afterCache.getLastTestStatus(), "拉取模型不得覆盖最近测通状态");
        assertEquals("余额不足", afterCache.getLastTestMessage(), "拉取模型不得清空最近测通信息");

        // 6. 停用备用卡后：路由指派到停用卡应返回提醒；删掉主力仅剩停用卡时不应向旧 config 写入有效网关
        routeResolver.toggleProvider(updatedP2.getId(), ToggleProviderRequest.builder().enabled(false).build());
        AiRouteResolverService.SaveRoutesOutcome routeOut = routeResolver.saveSceneRoutes(SaveSceneRoutesRequest.builder()
                .routes(List.of(SceneRouteItemRequest.builder()
                        .sceneKey("QUICK_ASSIST")
                        .providerId(updatedP2.getId())
                        .fallbackMode("OFF")
                        .build()))
                .build());
        assertTrue(routeOut.warnings().stream().anyMatch(w -> w.contains("已停用")), "指向停用卡时应返回明确提示");

        routeResolver.deleteProvider(partialP1.getId());
        assertEquals("", configService.getConfigValue("API_KEY"), "接任主力处于停用态时不应镜像写入旧 config");
    }

    @Test
    void customHeadersPersistInExtraParamsValidateSecurityAndClearOnOriginChange() {
        Map<String, String> validHeaders = new LinkedHashMap<>();
        validHeaders.put("HTTP-Referer", "https://github.com/banbanzhige/zeqi");
        validHeaders.put("X-Title", "ZeQi");
        validHeaders.put("User-Agent", "OpenCode-Go/1.0");
        validHeaders.put("x-opencode-session", "sess-topsecret-9988");

        ProviderSummaryDto saved = routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("OpenRouter 自定义头渠道")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://openrouter.ai/api/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-or-secret-12345")
                .defaultModel("openai/gpt-4o-mini")
                .proxyMode("DIRECT")
                .modelMetaOverrides(Map.of("openai/gpt-4o-mini", ModelMetaOverride.builder()
                        .inputPricePer1m(0.15).outputPricePer1m(0.60).currency("USD").build()))
                .customHeaders(validHeaders)
                .primary(true)
                .build());

        assertEquals(validHeaders, saved.getCustomHeaders());
        assertEquals(0.15, saved.getModelMetaOverrides().get("openai/gpt-4o-mini").getInputPricePer1m());

        // 解析路由透传 customHeaders，但 toString 严禁打印头值
        ResolvedAiTarget resolved = routeResolver.resolve(AiScene.QUICK_ASSIST).orElseThrow().primary();
        assertEquals(validHeaders, resolved.customHeaders());
        assertFalse(resolved.toString().contains("sess-topsecret-9988"), "ResolvedAiTarget.toString() 严禁泄露自定义请求头值");
        assertFalse(resolved.toString().contains("sk-or-secret-12345"), "ResolvedAiTarget.toString() 严禁泄露 API Key");

        // 同 Origin 未传 customHeaders 的局部更新应保留已存自定义头
        ProviderSummaryDto partialSameOrigin = routeResolver.saveProvider(SaveProviderRequest.builder()
                .id(saved.getId())
                .version(saved.getVersion())
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://openrouter.ai/api/v1")
                .apiKeyAction("KEEP")
                .defaultModel("openai/gpt-4o")
                .primary(true)
                .build());
        assertEquals(validHeaders, partialSameOrigin.getCustomHeaders());

        // 同 Origin 探活与变更 customHeaders 的探活匹配判断
        assertTrue(routeResolver.isProbeMatchingSavedProvider(ProviderProbeRequest.builder()
                .id(partialSameOrigin.getId())
                .baseUrl("https://openrouter.ai/api/v1")
                .model("openai/gpt-4o")
                .customHeaders(validHeaders)
                .build(), true));
        assertFalse(routeResolver.isProbeMatchingSavedProvider(ProviderProbeRequest.builder()
                .id(partialSameOrigin.getId())
                .baseUrl("https://openrouter.ai/api/v1")
                .model("openai/gpt-4o")
                .customHeaders(Map.of("X-Title", "DraftChanged"))
                .build(), true), "草稿修改了自定义头时不得写脏已保存渠道状态");

        // 换 Origin 探活时若未显式提供新 customHeaders，绝不能把旧网关自定义头带给新域名
        ResolvedAiTarget crossOriginProbe = routeResolver.resolveProbeTarget(ProviderProbeRequest.builder()
                .id(partialSameOrigin.getId())
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-new-origin-key")
                .model("deepseek-chat")
                .build(), true);
        assertTrue(crossOriginProbe.customHeaders().isEmpty(), "换 Origin 探活绝不能复用原网关自定义请求头");

        // 换 Origin 保存且未传 customHeaders 时自动清空旧自定义头
        ProviderSummaryDto switchedOrigin = routeResolver.saveProvider(SaveProviderRequest.builder()
                .id(partialSameOrigin.getId())
                .version(partialSameOrigin.getVersion())
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://api.deepseek.com/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-new-origin-key")
                .defaultModel("deepseek-chat")
                .primary(true)
                .build());
        assertTrue(switchedOrigin.getCustomHeaders().isEmpty(), "换 Origin 保存未传新头时必须清空旧自定义头防串漏");

        // 安全红线校验：保留头、CRLF、中文/非法字符、大小写重复与超限均必须拒绝
        for (String forbidden : List.of("Host", "Authorization", "api-key", "Content-Length", "Transfer-Encoding", "Connection", "Cookie")) {
            assertThrows(IllegalArgumentException.class,
                    () -> AiRouteResolverService.sanitizeAndValidateCustomHeaders(Map.of(forbidden, "evil")),
                    "保留头必须被拒绝: " + forbidden);
        }
        assertThrows(IllegalArgumentException.class,
                () -> AiRouteResolverService.sanitizeAndValidateCustomHeaders(Map.of("Bad Header", "v")),
                "含空格的 Header 名必须被拒绝");
        assertThrows(IllegalArgumentException.class,
                () -> AiRouteResolverService.sanitizeAndValidateCustomHeaders(Map.of("X-Test", "abc\r\nInjected: 1")),
                "含 CRLF 注入的 Header 值必须被拒绝");
        assertThrows(IllegalArgumentException.class,
                () -> AiRouteResolverService.sanitizeAndValidateCustomHeaders(Map.of("X-Title", "择栖")),
                "含非 ASCII 中文字符的 Header 值必须被拒绝");
        Map<String, String> dupCase = new LinkedHashMap<>();
        dupCase.put("X-Title", "A");
        dupCase.put("x-title", "B");
        assertThrows(IllegalArgumentException.class,
                () -> AiRouteResolverService.sanitizeAndValidateCustomHeaders(dupCase),
                "大小写重复的自定义请求头必须被拒绝");
        Map<String, String> tooMany = new LinkedHashMap<>();
        for (int i = 0; i < 21; i++) {
            tooMany.put("X-Custom-" + i, "val-" + i);
        }
        assertThrows(IllegalArgumentException.class,
                () -> AiRouteResolverService.sanitizeAndValidateCustomHeaders(tooMany),
                "超过 20 项自定义请求头必须被拒绝");
    }

    @Test
    void legacyConfigCrossOriginUpdateClearsPrimaryCustomHeadersButPreservesOtherExtraFields() {
        Map<String, String> headers = Map.of(
                "x-opencode-session", "sess-legacy-secret-7788",
                "X-Title", "ZeQi"
        );
        routeResolver.saveProvider(SaveProviderRequest.builder()
                .name("OpenRouter 渠道")
                .protocol("OPENAI_COMPAT")
                .baseUrl("https://openrouter.ai/api/v1")
                .apiKeyAction("REPLACE")
                .apiKey("sk-or-origin-a-12345")
                .defaultModel("openai/gpt-4o-mini")
                .proxyMode("DIRECT")
                .modelMetaOverrides(Map.of("openai/gpt-4o-mini", ModelMetaOverride.builder()
                        .inputPricePer1m(0.15).outputPricePer1m(0.60).currency("USD").build()))
                .customHeaders(headers)
                .primary(true)
                .build());

        // 同 Origin 通过旧配置改模型：保留自定义请求头
        configService.batchUpdateConfigs(Map.of(
                "BASE_URL", "https://openrouter.ai/api/v1",
                "MODEL", "openai/gpt-4o"
        ));
        ResolvedAiTarget sameOriginTarget = routeResolver.resolve(AiScene.QUICK_ASSIST).orElseThrow().primary();
        assertEquals(headers, sameOriginTarget.customHeaders(), "同 Origin 旧接口更新应保留自定义请求头");

        // 跨 Origin 通过旧配置切网关：必须清空旧自定义头，同时保留 modelMetaOverrides
        configService.batchUpdateConfigs(Map.of(
                "BASE_URL", "https://api.deepseek.com/v1",
                "API_KEY", "sk-deepseek-origin-b-67890",
                "MODEL", "deepseek-chat"
        ));
        ResolvedAiTarget crossOriginTarget = routeResolver.resolve(AiScene.QUICK_ASSIST).orElseThrow().primary();
        assertEquals("https://api.deepseek.com/v1", crossOriginTarget.baseUrl());
        assertTrue(crossOriginTarget.customHeaders().isEmpty(),
                "旧接口跨 Origin 切换 BASE_URL 时必须清空原网关自定义请求头，严禁跨域名串漏");

        ProviderSummaryDto summary = routeResolver.listProviderSummaries().stream()
                .filter(ProviderSummaryDto::isPrimary)
                .findFirst()
                .orElseThrow();
        assertTrue(summary.getCustomHeaders().isEmpty());
        assertNotNull(summary.getModelMetaOverrides().get("openai/gpt-4o-mini"),
                "清理 customHeaders 时应保留 extraParamsJson 中的其他无关配置");
    }

    private void insertLegacyConfig(String key, String value) {
        ConfigEntity e = new ConfigEntity();
        e.setConfigKey(key);
        e.setConfigValue(value);
        e.setConfigType("string");
        e.setCategory("ai");
        configMapper.insert(e);
    }
}
