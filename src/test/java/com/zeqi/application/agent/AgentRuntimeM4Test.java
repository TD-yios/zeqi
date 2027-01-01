package com.zeqi.application.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.ai.AiRoutingModels.AiScene;
import com.zeqi.application.ai.service.AiTokenUsageService;
import com.zeqi.application.career.AgentCoreContextProvider;
import com.zeqi.application.career.AgentMemoryService;
import com.zeqi.application.career.CareerDossierService;
import com.zeqi.application.career.CareerFactSelectorService;
import com.zeqi.application.career.CareerModels;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.service.AiChatStreamClient;
import com.zeqi.application.service.AiService;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.sqlite.SQLiteDataSource;

import javax.tools.ToolProvider;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.zeqi.application.agent.AgentModels.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AgentRuntimeM4Test {
    @TempDir Path temp;
    SQLiteDataSource ds;
    AgentStore store;
    AgentProposalService proposals;
    AgentToolRegistry registry;
    AgentRuntimeService runtime;
    AgentWorkbenchService workbench;
    AgentController controller;
    AiTokenUsageService usageService;
    AgentMemoryService careerMemory;

    @BeforeEach
    void setUp() throws Exception {
        ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + temp.resolve("agent-m4.db"));
        new ScoringSchemaInitializer(ds).ensureSchema();
        var tx = new DataSourceTransactionManager(ds);
        var json = new ObjectMapper();
        var emptyMaint = new DefaultListableBeanFactory().getBeanProvider(PlatformMonitorCoordinator.class);

        // Reflectively construct CareerStore (package-private) via CareerMemoryService wiring
        var careerStoreCtor = Class.forName("com.zeqi.application.career.CareerStore")
                .getDeclaredConstructor(javax.sql.DataSource.class, ObjectMapper.class,
                        org.springframework.transaction.PlatformTransactionManager.class,
                        org.springframework.beans.factory.ObjectProvider.class);
        careerStoreCtor.setAccessible(true);
        Object careerStore = careerStoreCtor.newInstance(ds, json, tx, emptyMaint);
        var selectorCtor = CareerFactSelectorService.class.getDeclaredConstructors()[0];
        selectorCtor.setAccessible(true);
        CareerFactSelectorService selector = (CareerFactSelectorService) selectorCtor.newInstance(careerStore);
        var memCtor = AgentMemoryService.class.getDeclaredConstructors()[0];
        memCtor.setAccessible(true);
        careerMemory = (AgentMemoryService) memCtor.newInstance(careerStore, selector, null);
        var dossierCtor = CareerDossierService.class.getDeclaredConstructor(
                Class.forName("com.zeqi.application.career.CareerStore"),
                com.zeqi.application.scoring.service.JobTrackService.class);
        dossierCtor.setAccessible(true);
        CareerDossierService dossiers = (CareerDossierService) dossierCtor.newInstance(careerStore, null);
        var coreCtor = AgentCoreContextProvider.class.getDeclaredConstructors()[0];
        coreCtor.setAccessible(true);
        AgentCoreContextProvider coreCtx = (AgentCoreContextProvider) coreCtor.newInstance(careerStore, dossiers, selector);

        store = new AgentStore(ds, json, tx, emptyMaint);
        usageService = new AiTokenUsageService(null);
        proposals = new AgentProposalService(store, careerMemory);
        registry = new AgentToolRegistry(json, null, null, null, null, selector, coreCtx, proposals);
        runtime = new AgentRuntimeService(store, registry, null, null, null, usageService);
        workbench = new AgentWorkbenchService(store, runtime, usageService);
        controller = new AgentController(store, workbench, runtime, proposals);
    }

    @Test
    void zeroKeyNeverCallsModelAndWorkbenchWorksDeterministically() throws Exception {
        assertFalse(runtime.isAiConfigured());
        WorkbenchBrief brief = workbench.buildBrief();
        assertFalse(brief.aiConfigured());
        assertEquals(0, brief.masterCount());
        assertFalse(brief.highlights().isEmpty());
        assertEquals("ONBOARDING", brief.highlights().getFirst().kind());

        TurnResult res = runtime.runTurn(new ChatRequest(null, "帮我看看有哪些岗位", null, null, null, null, null), null);
        assertEquals(RuntimeTier.ZERO_KEY, res.tierUsed());
        assertTrue(res.reply().contains("设置 → AI 模型"));
        assertEquals(1, store.listSessions(10).size());
        assertEquals(2, store.listMessages(res.sessionId(), 10).size());
    }

    @Test
    void workbenchBriefCollectsInterviewAndAnalyzedPendingTailorAgainstRealSchema() {
        String now = java.time.LocalDateTime.now().toString().substring(0, 19);
        store.db.update("""
                INSERT INTO user_resume(title,file_name,file_ext,file_size,file_sha256,relative_path,resume_kind,is_active,created_at,updated_at)
                VALUES ('电商运营主管','resume.md','md',100,'sha_demo','resumes/demo.md','MASTER',1,?,?)
                """, now, now);
        store.db.update("""
                INSERT INTO job_evaluation(platform,source_row_id,job_key,company_name,eval_stage,total_score,grade,veto_triggered,stale_flag,created_at,updated_at)
                VALUES ('boss',101,'jk_1','青禾健康食品','AI_DEEP',88,'S',0,0,?,?)
                """, now, now);
        store.db.update("""
                INSERT INTO job_application_tracker(platform,job_key,source_row_id,company_name,job_name,stage,next_action_at,created_at,updated_at)
                VALUES ('boss','jk_2',102,'桂林山韵茶业','品牌增长经理','INTERVIEW_SCHEDULED','2027-01-02T15:00:00',?,?)
                """, now, now);
        store.db.update("""
                INSERT INTO job_application_tracker(platform,job_key,source_row_id,company_name,job_name,stage,removed_at,created_at,updated_at)
                VALUES ('boss','jk_3',103,'已删除公司','已删除岗位','INTERVIEWING',?,?,?)
                """, now, now, now);

        WorkbenchBrief brief = workbench.buildBrief();
        assertEquals(1, brief.masterCount());
        assertEquals(1, brief.highScoreJobsCount());
        assertEquals(2, brief.recentProgress().size());
        assertEquals("INTERVIEW", brief.recentProgress().get(0).kind());
        assertEquals("桂林山韵茶业", brief.recentProgress().get(0).company());
        assertEquals("TAILOR_PENDING", brief.recentProgress().get(1).kind());
        assertEquals("青禾健康食品", brief.recentProgress().get(1).company());
    }

    @Test
    void tier1NativeToolsExecutesProposeMemoryAndUiHandoffWithoutSilentWrite() {
        AtomicInteger callCount = new AtomicInteger(0);
        runtime.setCallerForTesting((messages, tools, expectJson, timeout, onDelta) -> {
            assertNotNull(tools);
            int step = callCount.incrementAndGet();
            if (step == 1) {
                return new AiService.ToolChatResult("", List.of(
                        new AiService.ToolCall("tc_1", AgentToolRegistry.TOOL_PROPOSE_MEMORY,
                                new JSONObject()
                                        .put("isCareerFact", true)
                                        .put("title", "双十一 8 人团队排班")
                                        .put("content", "双十一期间带领 8 人团队实现月销售额 300 万元")
                                        .put("experienceAnchor", "青禾电商 · 运营主管")
                                        .toString()),
                        new AiService.ToolCall("tc_2", AgentToolRegistry.TOOL_OPEN_DELIVER_CONFIRM,
                                new JSONObject().put("platform", "boss").put("jobId", 42).toString())
                ), "gpt-mock", "/chat/completions", 100, 50, 150, 0, 50L, false);
            }
            String reply = "已整理你的双十一管理经历供确认记住，也为你准备好了人工投递确认入口。";
            if (onDelta != null) onDelta.accept(reply);
            return new AiService.ToolChatResult(reply, List.of(), "gpt-mock", "/chat/completions", 120, 40, 160, 0, 40L, false);
        });

        List<String> deltas = new ArrayList<>();
        TurnResult res = runtime.runTurn(
                new ChatRequest(null, "我之前双十一带过 8 个人做到 300 万，另外帮我准备投递岗位 42", null, "boss", 42L, null, null),
                new AgentRuntimeService.TurnListener() {
                    @Override public void onDelta(String text) { deltas.add(text); }
                });

        assertEquals(RuntimeTier.NATIVE_TOOLS, res.tierUsed());
        assertEquals(2, res.traces().size());
        assertEquals(2, res.cards().size());
        assertEquals("MEMORY_PROPOSAL", res.cards().get(0).type());
        assertEquals("UI_HANDOFF", res.cards().get(1).type());
        assertEquals("OPEN_DELIVER_CONFIRM", res.cards().get(1).payload().get("action"));
        assertEquals(1, deltas.size());

        // 确认前绝不静默写入 agent_memory_item
        assertEquals(0, store.db.queryForObject("SELECT count(*) FROM agent_memory_item WHERE status='ACTIVE'", Integer.class));

        // 确认提案 -> 写入 CAREER_FACT；撤销提案 -> 正常撤销；若已被锁定或修改 -> 409 拒绝覆盖
        String proposalId = String.valueOf(res.cards().get(0).payload().get("proposalId"));
        ProposalDto applied = proposals.confirm(proposalId, Map.of("reuseScope", "ALL_RELATED"));
        assertEquals("APPLIED", applied.status());
        assertNotNull(applied.appliedTargetId());
        assertEquals(1, store.db.queryForObject("SELECT count(*) FROM agent_memory_item WHERE status='ACTIVE'", Integer.class));

        // 锁定后撤销必须 409 拒绝
        careerMemory.toggleLock(careerMemory.workspaceRevision(), applied.appliedTargetId());
        assertThrows(ConflictException.class, () -> proposals.undo(proposalId));
        careerMemory.toggleLock(careerMemory.workspaceRevision(), applied.appliedTargetId());

        // 正常解锁后可撤销
        ProposalDto undone = proposals.undo(proposalId);
        assertEquals("UNDONE", undone.status());
        assertEquals(0, store.db.queryForObject("SELECT count(*) FROM agent_memory_item WHERE status='ACTIVE'", Integer.class));
    }

    @Test
    void tier2JsonPlanAndTier3DeterministicFallbackDegradeGracefully() {
        // Tier 2: native tools unsupported -> JSON plan -> whitelist filters out unknown tool
        AtomicInteger t2Step = new AtomicInteger(0);
        runtime.setCallerForTesting((messages, tools, expectJson, timeout, onDelta) -> {
            int s = t2Step.incrementAndGet();
            if (s == 1 && tools != null) {
                return new AiService.ToolChatResult("", List.of(), "ollama-local", "/chat/completions", 0, 0, 0, 0, 10L, true);
            }
            if (s == 2 && expectJson) {
                return new AiService.ToolChatResult("""
                        {"actions":[{"tool":"evil_shell_exec","args":{}},{"tool":"get_resume_and_facts","args":{}}],"directReply":""}
                        """, List.of(), "ollama-local", "/chat/completions", 50, 20, 70, 0, 20L, false);
            }
            return new AiService.ToolChatResult("已根据本地资料完成分析。", List.of(), "ollama-local", "/chat/completions", 60, 20, 80, 0, 20L, false);
        });
        TurnResult r2 = runtime.runTurn(new ChatRequest(null, "帮我看看我的简历背景", null, null, null, null, null), null);
        assertEquals(RuntimeTier.JSON_PLAN, r2.tierUsed());
        assertEquals(1, r2.traces().size());
        assertEquals(AgentToolRegistry.TOOL_GET_RESUME_AND_FACTS, r2.traces().getFirst().toolName());

        // Tier 3: native tools unsupported AND JSON plan returns malformed text -> deterministic fallback
        runtime.setCallerForTesting((messages, tools, expectJson, timeout, onDelta) -> {
            if (tools != null) {
                return new AiService.ToolChatResult("", List.of(), "weak-local", "/chat/completions", 0, 0, 0, 0, 10L, true);
            }
            if (expectJson) {
                return new AiService.ToolChatResult("我不太懂JSON格式", List.of(), "weak-local", "/chat/completions", 20, 10, 30, 0, 10L, false);
            }
            return new AiService.ToolChatResult("弱模型兜底归纳结果。", List.of(), "weak-local", "/chat/completions", 30, 15, 45, 0, 10L, false);
        });
        TurnResult r3 = runtime.runTurn(new ChatRequest(null, "帮我挑岗位", "RECOMMEND_JOBS", null, null, null, null), null);
        assertEquals(RuntimeTier.DETERMINISTIC_FALLBACK, r3.tierUsed());
        assertTrue(r3.reply().contains("弱模型兜底"));
    }

    @Test
    void casBudgetPreventsOvershootAndCancelScopeStopsImmediately() throws Exception {
        // 并发 CAS 预留：预算 5000，每次估算 2500，10 个线程同时在途最多只有 2 个能拿到额度
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<AiTokenUsageService.BudgetReservation>> futures = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            futures.add(pool.submit(() -> {
                startGate.await();
                return usageService.tryReserveDailyBudget(Set.of(AiScene.AGENT_CHAT), 5000L, 2500L);
            }));
        }
        startGate.countDown();
        int allowed = 0;
        List<AiTokenUsageService.BudgetReservation> acquired = new ArrayList<>();
        for (var f : futures) {
            var r = f.get(5, TimeUnit.SECONDS);
            if (r.allowed()) {
                allowed++;
                acquired.add(r);
            }
        }
        for (var r : acquired) {
            usageService.releaseDailyBudgetReservation(r.reserved());
        }
        pool.shutdownNow();
        assertEquals(2, allowed, "CAS 预算并发预留绝不可穿顶");
        assertEquals(0L, usageService.getReservedAgentTokensForTesting());

        // 运行时预算超限拒绝
        store.updateDailyTokenBudget(1000L);
        runtime.setCallerForTesting((m, t, j, to, d) -> fail("超出预算绝不能发出模型请求"));
        assertThrows(BudgetExceededException.class,
                () -> runtime.runTurn(new ChatRequest(null, "你好", null, null, null, null, null), null));

        // 预算设 0 关闭硬上限，且 cancelScope 取消时立即返回 cancelled=true
        store.updateDailyTokenBudget(0L);
        AiChatStreamClient.RequestCancelScope scope = new AiChatStreamClient.RequestCancelScope();
        scope.cancel();
        try (var ignored = scope.bindToCurrentThread()) {
            TurnResult cancelled = runtime.runTurn(new ChatRequest(null, "帮我看看岗位", null, null, null, null, null), null);
            assertTrue(cancelled.cancelled());
        }
    }

    @Test
    void egressSanitizerBlocksSecretsAndCleanTemplateZerosM4Tables() throws Exception {
        String dirty = "我的手机号 13800138000，sk-secret99999，路径 C:\\Users\\test\\key.txt";
        String cleaned = AgentEgressSanitizer.sanitizeUserMessage(dirty);
        assertFalse(cleaned.contains("13800138000"));
        assertFalse(cleaned.contains("sk-secret99999"));
        assertFalse(cleaned.contains("C:\\Users\\test"));

        // Local access + CSRF protection on AgentController
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(get("/api/agent/workbench").with(r -> { r.setRemoteAddr("192.0.2.9"); return r; }))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/agent/workbench"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(post("/api/agent/chat").contentType("application/json").content("{\"message\":\"hi\"}"))
                .andExpect(status().isForbidden());

        // Populate all 3 new M4 tables and verify BuildCleanTemplateDb zeros them 100%
        var s = store.ensureSession(null, "私有对话");
        store.appendMessage(s.id(), "user", "私有内容", List.of(), List.of(), null, null);
        store.insertProposal(s.id(), AgentProposalService.TYPE_SAVE_CAREER_FACT, "私有提案", "内容", Map.of());

        var tool = ToolProvider.getSystemJavaCompiler();
        assertEquals(0, tool.run(null, null, null, "-encoding", "UTF-8", "-d", temp.toString(), "scripts/BuildCleanTemplateDb.java"));
        Path template = temp.resolve("clean-m4-template.db");
        try (var loader = new URLClassLoader(new URL[]{temp.toUri().toURL()}, getClass().getClassLoader())) {
            loader.loadClass("BuildCleanTemplateDb").getMethod("main", String[].class)
                    .invoke(null, (Object) new String[]{temp.resolve("agent-m4.db").toString(), template.toString()});
        }
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + template); var stmt = conn.createStatement()) {
            for (String tbl : List.of("agent_chat_session", "agent_chat_message", "agent_action_proposal")) {
                assertTrue(store.db.queryForObject("SELECT count(*) FROM " + tbl, Integer.class) > 0);
                try (var rs = stmt.executeQuery("SELECT count(*) FROM " + tbl)) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1), "Clean template must zero " + tbl);
                }
            }
        }
    }
}
