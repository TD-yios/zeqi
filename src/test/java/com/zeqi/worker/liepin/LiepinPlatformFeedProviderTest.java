package com.zeqi.worker.liepin;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.diagnostics.DiagnosticMode;
import com.zeqi.application.scoring.dto.PlatformExpectationModels;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.utils.PlatformWebReadUtils.CapturedJson;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LiepinPlatformFeedProviderTest {

    @Test
    void disagreeingPageSnapshotsAreIncremental() {
        var empty = new com.zeqi.worker.utils.PlatformFeedSnapshots.ExpectationSnapshot(List.of(), true);
        var job = new PlatformExpectationModels.DetectedExpectation("e1", "测试岗位", null, null, null, null,
                null, null, null);
        var list = new com.zeqi.worker.utils.PlatformFeedSnapshots.ExpectationSnapshot(List.of(job), true);
        var merged = LiepinPlatformFeedProvider.combinePageExpectations(List.of(empty, list));
        assertEquals(List.of(job), merged.items());
        assertFalse(merged.authoritativeComplete());
    }

    @Test
    void primaryEntryUsesResumeEditAndCapturesBatchParallelExpectations() {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        Page page = mock(Page.class);
        AtomicReference<String> location = new AtomicReference<>("about:blank");
        AtomicReference<Consumer<Request>> requestFinishedListener = new AtomicReference<>();

        when(manager.isLoggedIn("liepin")).thenReturn(true);
        when(page.url()).thenAnswer(inv -> location.get());
        doAnswer(inv -> {
            requestFinishedListener.set(inv.getArgument(0));
            return null;
        }).when(page).onRequestFinished(any());
        when(page.locator(anyString())).thenReturn(mock(com.microsoft.playwright.Locator.class));
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            String target = inv.getArgument(0);
            location.set(target);
            if (LiepinPlatformFeedProvider.LIEPIN_RESUME_URL.equals(target) && requestFinishedListener.get() != null) {
                requestFinishedListener.get().accept(mockFinishedRequest(
                        "https://api-c.liepin.com/api-batch/parallel",
                        """
                        {"flag":1,"data":[
                          {"flag":1,"data":{"completeFlag":true}},
                          {"flag":0,"data":{"expectList":[{"jobTitle":"失败子响应不应入库"}]}},
                          {"flag":1,"data":{"resExpects":[
                            {"expectId":"lp-batch-1","jobTitle":"产品经理","dqName":"上海","salaryDesc":"20-35K"}
                          ]}}
                        ]}
                        """));
            }
            return null;
        });
        when(manager.<PlatformExpectationModels.ExpectationDetectionResult>callWithReadOnlyTab(eq("liepin"), any()))
                .thenAnswer(inv -> inv.<Function<Page, PlatformExpectationModels.ExpectationDetectionResult>>getArgument(1).apply(page));

        var result = new LiepinPlatformFeedProvider(manager).detectExpectations("liepin");
        assertEquals(PlatformExpectationModels.STATUS_SUCCESS, result.status());
        assertEquals(1, result.expectations().size());
        assertEquals("产品经理", result.expectations().getFirst().positionName());
        assertEquals("上海", result.expectations().getFirst().cityName());

        verify(page).navigate(eq("https://c.liepin.com/resume/edit"), any(Page.NavigateOptions.class));
        verify(page, times(1)).navigate(anyString(), any(Page.NavigateOptions.class));
    }

    @Test
    void notFoundOnFirstEntryExitsEarlyAndFallsBackToZhaopin() {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        Page page = mock(Page.class);
        AtomicReference<String> location = new AtomicReference<>("about:blank");
        AtomicReference<Consumer<Request>> requestFinishedListener = new AtomicReference<>();

        when(manager.isLoggedIn("liepin")).thenReturn(true);
        when(page.url()).thenAnswer(inv -> location.get());
        doAnswer(inv -> {
            requestFinishedListener.set(inv.getArgument(0));
            return null;
        }).when(page).onRequestFinished(any());
        when(page.locator(anyString())).thenReturn(mock(com.microsoft.playwright.Locator.class));
        when(page.evaluate(anyString())).thenAnswer(inv -> {
            String script = inv.getArgument(0);
            if (script.contains("此页面似乎不存在")) {
                return LiepinPlatformFeedProvider.LIEPIN_RESUME_URL.equals(location.get());
            }
            return List.of();
        });
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            String target = inv.getArgument(0);
            location.set(target);
            if (LiepinPlatformFeedProvider.LIEPIN_ZHAOPIN_URL.equals(target) && requestFinishedListener.get() != null) {
                requestFinishedListener.get().accept(mockFinishedRequest(
                        "https://api-c.liepin.com/api/com.liepin.csearch.pc.get-valid-expect-info",
                        """
                        {"flag":1,"data":[
                          {"expectId":"lp-zp-1","expectJobTitle":"数据分析师","expectDqNames":["南宁"],"expectSalary":"10-15K"}
                        ]}
                        """));
            }
            return null;
        });
        when(manager.<PlatformExpectationModels.ExpectationDetectionResult>callWithReadOnlyTab(eq("liepin"), any()))
                .thenAnswer(inv -> inv.<Function<Page, PlatformExpectationModels.ExpectationDetectionResult>>getArgument(1).apply(page));

        var result = new LiepinPlatformFeedProvider(manager).detectExpectations("liepin");
        assertEquals(PlatformExpectationModels.STATUS_SUCCESS, result.status());
        assertEquals(1, result.expectations().size());
        assertEquals("数据分析师", result.expectations().getFirst().positionName());
        assertEquals("南宁", result.expectations().getFirst().cityName());

        verify(page).navigate(eq("https://c.liepin.com/resume/edit"), any(Page.NavigateOptions.class));
        verify(page).navigate(eq("https://www.liepin.com/zhaopin/"), any(Page.NavigateOptions.class));
        verify(page, times(2)).navigate(anyString(), any(Page.NavigateOptions.class));
    }

    @Test
    void parsesBatchMapDedicatedValidExpectInfoAndIgnoresTipsOrBanners() {
        var keyedBatch = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api-batch/parallel",
                """
                {"flag":1,"data":{
                  "com.liepin.cbp.baizhong.banner":{"flag":1,"data":{"title":"系统升级通知"}},
                  "com.liepin.csearch.pc.get-valid-expect-info":{"flag":1,"data":[
                    {"expectId":"e1","jobTitle":"电商运营","dqName":"广州","salaryDesc":"12-18K"}
                  ]}
                }}
                """));
        assertNotNull(keyedBatch);
        assertEquals(1, keyedBatch.items().size());
        assertEquals("电商运营", keyedBatch.items().getFirst().positionName());
        assertFalse(keyedBatch.authoritativeComplete());

        var singleDedicated = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api/com.liepin.csearch.pc.get-valid-expect-info",
                """
                {"flag":1,"data":{"expectId":"e2","expectJobTitle":"Java开发","dqName":"深圳","expectSalary":"25-35K"}}
                """));
        assertNotNull(singleDedicated);
        assertEquals(1, singleDedicated.items().size());
        assertEquals("Java开发", singleDedicated.items().getFirst().positionName());

        var emptyTips = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api/com.liepin.cvbusiness.rps.intention.get-intention-tips-for-c",
                "{\"flag\":1,\"data\":[],\"total\":0}"));
        assertNull(emptyTips, "提示文案接口的空数组绝不可误判为权威空求职意向");

        var bannerOnly = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api-batch/parallel",
                "{\"flag\":1,\"data\":[{\"flag\":1,\"data\":{\"title\":\"欢迎使用猎聘\"}}]}"));
        assertNull(bannerOnly, "批量响应中的普通通知 title 不可误解析为求职期望");
    }

    @Test
    void detectsLoginBackUrlRedirectAndAllowsBriefSsoBounce() {
        assertTrue(LiepinPlatformFeedProvider.isLiepinLoginUrl(
                "https://www.liepin.com/?loginBackUrl=https%3A%2F%2Fc.liepin.com%2Fresume%2Fedit"));
        assertTrue(LiepinPlatformFeedProvider.isLiepinLoginUrl("https://passport.liepin.com/login"));
        assertFalse(LiepinPlatformFeedProvider.isLiepinLoginUrl("https://c.liepin.com/resume/edit"));
        assertFalse(LiepinPlatformFeedProvider.isLiepinLoginUrl("https://c.liepin.com/im/?from=passport.liepin.com"));
        assertFalse(LiepinPlatformFeedProvider.isLiepinLoginUrl("https://www.liepin.com/zhaopin/?key=java"));

        // 1. 持续停留在 loginBackUrl 登录回跳页 -> 判定为登录失效
        PlaywrightManager expiredManager = mock(PlaywrightManager.class);
        Page expiredPage = mock(Page.class);
        when(expiredManager.isLoggedIn("liepin")).thenReturn(true);
        when(expiredPage.locator(anyString())).thenReturn(mock(com.microsoft.playwright.Locator.class));
        when(expiredPage.url()).thenReturn("https://www.liepin.com/?loginBackUrl=https%3A%2F%2Fc.liepin.com%2Fresume%2Fedit");
        when(expiredManager.<PlatformExpectationModels.ExpectationDetectionResult>callWithReadOnlyTab(eq("liepin"), any()))
                .thenAnswer(inv -> inv.<Function<Page, PlatformExpectationModels.ExpectationDetectionResult>>getArgument(1).apply(expiredPage));

        var expiredRes = new LiepinPlatformFeedProvider(expiredManager).detectExpectations("liepin");
        assertEquals(PlatformExpectationModels.STATUS_NOT_LOGGED_IN, expiredRes.status());

        // 2. 冷启短暂经过 passport.liepin.com 后迅速跳回简历页 -> 不应误判登出，正常同步成功
        PlaywrightManager ssoManager = mock(PlaywrightManager.class);
        Page ssoPage = mock(Page.class);
        AtomicInteger urlCalls = new AtomicInteger(0);
        AtomicReference<Consumer<Request>> listener = new AtomicReference<>();
        when(ssoManager.isLoggedIn("liepin")).thenReturn(true);
        when(ssoPage.locator(anyString())).thenReturn(mock(com.microsoft.playwright.Locator.class));
        doAnswer(inv -> {
            listener.set(inv.getArgument(0));
            return null;
        }).when(ssoPage).onRequestFinished(any());
        when(ssoPage.url()).thenAnswer(inv -> {
            int n = urlCalls.incrementAndGet();
            if (n <= 4) return "https://passport.liepin.com/sso/check";
            if (n == 5 && listener.get() != null) {
                listener.get().accept(mockFinishedRequest(
                        "https://api-c.liepin.com/api/com.liepin.csearch.pc.get-valid-expect-info",
                        "{\"flag\":1,\"data\":{\"expectList\":[{\"expectId\":\"sso-1\",\"jobTitle\":\"运维工程师\",\"dqName\":\"北京\"}]}}"));
            }
            return "https://c.liepin.com/resume/edit";
        });
        when(ssoManager.<PlatformExpectationModels.ExpectationDetectionResult>callWithReadOnlyTab(eq("liepin"), any()))
                .thenAnswer(inv -> inv.<Function<Page, PlatformExpectationModels.ExpectationDetectionResult>>getArgument(1).apply(ssoPage));

        var ssoRes = new LiepinPlatformFeedProvider(ssoManager).detectExpectations("liepin");
        assertEquals(PlatformExpectationModels.STATUS_SUCCESS, ssoRes.status());
        assertEquals(1, ssoRes.expectations().size());
        assertEquals("运维工程师", ssoRes.expectations().getFirst().positionName());
    }

    @Test
    void filtersNoiseApiUrlsAndDomFormLabels() {
        assertFalse(LiepinPlatformFeedProvider.isExpectationCandidateResponseUrl(
                "https://statistic.liepin.com/statisticPlatform/standardTLog.json"));
        assertFalse(LiepinPlatformFeedProvider.isExpectationCandidateResponseUrl(
                "https://api-wanda.liepin.com/api/com.liepin.cbp.baizhong.op.v2-show-4pc"));
        assertFalse(LiepinPlatformFeedProvider.isExpectationCandidateResponseUrl(
                "https://api-im.liepin.com/api/com.liepin.cbp.im.get-user-info"));
        assertFalse(LiepinPlatformFeedProvider.isExpectationCandidateResponseUrl(
                "https://api-c.liepin.com/api/com.liepin.cvbusiness.rps.intention.get-intention-tips-for-c"));
        assertTrue(LiepinPlatformFeedProvider.isExpectationCandidateResponseUrl(
                "https://api-c.liepin.com/api/com.liepin.csearch.pc.get-valid-expect-info"));
        assertTrue(LiepinPlatformFeedProvider.isExpectationCandidateResponseUrl(
                "https://api-c.liepin.com/api-batch/parallel"));

        var parsed = LiepinPlatformFeedProvider.parseDomExpectationLines(List.of(
                "求职意向 必填",
                "添加求职意向",
                "期望职位",
                "期望职位：",
                "期望职位：高级产品经理 · 上海 · 25-40K",
                "求职意向：增长产品经理 · 杭州 · 20-35K",
                "后端开发 ｜ 面议 ｜ 15-25K"
        ));
        assertEquals(3, parsed.size());
        assertEquals("高级产品经理", parsed.get(0).positionName());
        assertEquals("上海", parsed.get(0).cityName());
        assertEquals("25-40K", parsed.get(0).salaryDesc());
        assertEquals("增长产品经理", parsed.get(1).positionName());
        assertEquals("杭州", parsed.get(1).cityName());
        assertEquals("20-35K", parsed.get(1).salaryDesc());
        assertEquals("后端开发", parsed.get(2).positionName());
        assertNull(parsed.get(2).cityName());
        assertEquals("15-25K", parsed.get(2).salaryDesc());
    }

    @Test
    void parsesWrappedBatchItemsAndDirectExpectationArraysWhileRejectingBanners() {
        var wrappedBatch = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api-batch/parallel",
                """
                {"flag":1,"data":[
                  {"api":"com.liepin.cvbusiness.rps.intention.get-intention-tips-for-c","response":{"flag":1,"data":[]}},
                  {"api":"com.liepin.csearch.pc.get-valid-expect-info","response":{"flag":1,"data":[
                    {"expectId":"lp-w1","jobTitle":"商业分析","dqName":"杭州","salaryDesc":"18-30K"}
                  ]}}
                ]}
                """));
        assertNotNull(wrappedBatch);
        assertEquals(1, wrappedBatch.items().size());
        assertEquals("商业分析", wrappedBatch.items().getFirst().positionName());
        assertEquals("杭州", wrappedBatch.items().getFirst().cityName());

        var directArrayBatch = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api-batch/parallel",
                """
                {"flag":1,"data":[
                  {"flag":1,"data":[{"expectId":"lp-d1","jobTitle":"前端开发","dqName":"深圳","salaryDesc":"20-35K"}]}
                ]}
                """));
        assertNotNull(directArrayBatch);
        assertEquals(1, directArrayBatch.items().size());
        assertEquals("前端开发", directArrayBatch.items().getFirst().positionName());

        var bannerArray = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api-batch/parallel",
                """
                {"flag":1,"data":[
                  {"flag":1,"data":[{"title":"系统公告"},{"title":"升级通知"}]}
                ]}
                """));
        assertNull(bannerArray, "缺少求职期望强特征字段的普通数组绝不可误解析为求职期望");
    }

    @Test
    void discoverNavUrlsSkipsAlreadyTriedResumeEditAndFallsBackToSecondCandidate() {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        Page page = mock(Page.class);
        AtomicReference<String> location = new AtomicReference<>("about:blank");
        AtomicReference<Consumer<Request>> requestFinishedListener = new AtomicReference<>();

        when(manager.isLoggedIn("liepin")).thenReturn(true);
        when(page.url()).thenAnswer(inv -> location.get());
        doAnswer(inv -> {
            requestFinishedListener.set(inv.getArgument(0));
            return null;
        }).when(page).onRequestFinished(any());
        when(page.locator(anyString())).thenReturn(mock(com.microsoft.playwright.Locator.class));
        doThrow(new RuntimeException("fast-exit")).when(page).waitForTimeout(anyDouble());
        when(page.evaluate(anyString())).thenReturn(List.of());
        when(page.evaluate(anyString(), anyList())).thenAnswer(inv -> {
            if ("https://c.liepin.com/".equals(location.get())) {
                return List.of(
                        Map.of("href", "https://evil.example/resume", "text", "求职意向", "priority", 0),
                        Map.of("href", "https://c.liepin.com/resume/edit", "text", "在线简历", "priority", 0),
                        Map.of("href", "https://c.liepin.com/resume/intention-center", "text", "求职意向", "priority", 1)
                );
            }
            return List.of();
        });
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            String target = inv.getArgument(0);
            location.set(target);
            if ("https://c.liepin.com/resume/intention-center".equals(target) && requestFinishedListener.get() != null) {
                requestFinishedListener.get().accept(mockFinishedRequest(
                        "https://api-c.liepin.com/api/com.liepin.csearch.pc.get-valid-expect-info",
                        """
                        {"flag":1,"data":{"expectList":[
                          {"expectId":"lp-nav-2","jobTitle":"运营经理","dqName":"成都","salaryDesc":"15-22K"}
                        ]}}
                        """));
            }
            return null;
        });
        when(manager.<PlatformExpectationModels.ExpectationDetectionResult>callWithReadOnlyTab(eq("liepin"), any()))
                .thenAnswer(inv -> inv.<Function<Page, PlatformExpectationModels.ExpectationDetectionResult>>getArgument(1).apply(page));

        var result = new LiepinPlatformFeedProvider(manager).detectExpectations("liepin");
        assertEquals(PlatformExpectationModels.STATUS_SUCCESS, result.status());
        assertEquals(1, result.expectations().size());
        assertEquals("运营经理", result.expectations().getFirst().positionName());
        verify(page).navigate(eq("https://c.liepin.com/resume/intention-center"), any(Page.NavigateOptions.class));
        verify(page, never()).navigate(eq("https://evil.example/resume"), any(Page.NavigateOptions.class));
    }

    @Test
    void detailedDiagnosticsRecordsSanitizedSchemaAndSuppressesInBasicOrOffMode() throws Exception {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        Page page = mock(Page.class);
        AtomicReference<String> location = new AtomicReference<>("about:blank");
        AtomicReference<Consumer<Request>> requestFinishedListener = new AtomicReference<>();

        when(manager.isLoggedIn("liepin")).thenReturn(true);
        when(page.url()).thenAnswer(inv -> location.get());
        doAnswer(inv -> {
            requestFinishedListener.set(inv.getArgument(0));
            return null;
        }).when(page).onRequestFinished(any());
        when(page.locator(anyString())).thenReturn(mock(com.microsoft.playwright.Locator.class));
        doThrow(new RuntimeException("fast-exit")).when(page).waitForTimeout(anyDouble());
        when(page.evaluate(anyString())).thenReturn(List.of());
        when(page.evaluate(anyString(), anyList())).thenReturn(List.of());
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            String target = inv.getArgument(0);
            location.set(target + "?secretToken=tok998877");
            if (LiepinPlatformFeedProvider.LIEPIN_RESUME_URL.equals(target) && requestFinishedListener.get() != null) {
                requestFinishedListener.get().accept(mockFinishedRequest(
                        "https://api-c.liepin.com/api/com.liepin.cv.expect-info?auth=secretQuery123",
                        """
                        {"flag":1,"data":{"userName":"张三","mobile":"13800138000","13800138000":"phoneKeyVal","中文键":"敏感值","unknownExpectNodes":[]}}
                        """));
            }
            return null;
        });
        when(manager.<PlatformExpectationModels.ExpectationDetectionResult>callWithReadOnlyTab(eq("liepin"), any()))
                .thenAnswer(inv -> inv.<Function<Page, PlatformExpectationModels.ExpectationDetectionResult>>getArgument(1).apply(page));

        var diagnostics = new BrowserDiagnosticsService();
        var provider = new LiepinPlatformFeedProvider(manager);
        ReflectionTestUtils.setField(provider, "diagnosticsService", diagnostics);

        // 1. BASIC 模式不记录 COLLECT_DIAG
        assertEquals(PlatformExpectationModels.STATUS_ERROR, provider.detectExpectations("liepin").status());
        assertTrue(diagnostics.getRecentEvents(10).isEmpty());

        // 2. DETAILED 模式记录去参路径与严格无 PII 的字段结构摘要
        diagnostics.setMode(DiagnosticMode.DETAILED);
        assertEquals(PlatformExpectationModels.STATUS_ERROR, provider.detectExpectations("liepin").status());
        var events = diagnostics.getRecentEvents(10);
        assertEquals(1, events.size());
        var event = events.getFirst();
        assertEquals("LIEPIN_EXPECTATION_RESULT", event.code());
        assertEquals(BrowserDiagnosticsService.CAT_COLLECT_DIAG, event.category());
        assertEquals("UNCONFIRMED", event.meta().get("outcome"));
        assertTrue(String.valueOf(event.meta().get("apiPaths")).contains("api-c.liepin.com/api/com.liepin.cv.expect-info"));
        assertTrue(String.valueOf(event.meta().get("schemas")).contains("unknownExpectNodes[0]"));
        assertTrue(String.valueOf(event.meta().get("schemas")).contains("<key>"));
        String serialized = event.toString();
        assertFalse(serialized.contains("tok998877"));
        assertFalse(serialized.contains("secretQuery123"));
        assertFalse(serialized.contains("张三"));
        assertFalse(serialized.contains("13800138000"));
        assertFalse(serialized.contains("phoneKeyVal"));
        assertFalse(serialized.contains("中文键"));
        assertFalse(serialized.contains("敏感值"));

        // 3. OFF 模式清空详细缓存且静默不写入
        diagnostics.setMode(DiagnosticMode.OFF);
        assertEquals(PlatformExpectationModels.STATUS_ERROR, provider.detectExpectations("liepin").status());
        assertTrue(diagnostics.getRecentEvents(10).isEmpty());
    }

    @Test
    void parsesRealLiepinWireSchemasForValidExpectInfoWebResumeDetailAndRejectsHomePageDataFakeEmpty() {
        // 1. 真实 get-valid-expect-info：validExpects[] + expectJobtitleName 优先于 7 位编码 expectJobtitle + 元转 K + 非分页权威完整
        var validExpect = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api/com.liepin.csearch.pc.get-valid-expect-info",
                """
                {"flag":1,"data":{"validExpects":[
                  {"expectId":"88001","expectJobtitle":"2100123","expectJobtitleName":"运营总监",
                   "expectDq":"170020","expectDqName":"南宁","expectMonthSalaryLower":12000,"expectMonthSalaryUpper":18000},
                  {"expectId":"88002","expectJobtitle":"2100456","expectJobtitleName":"数据分析经理",
                   "expectDq":"170020","expectDqName":"南宁","expectMonthSalaryLower":15000,"expectMonthSalaryUpper":25000}
                ]}}
                """));
        assertNotNull(validExpect);
        assertTrue(validExpect.authoritativeComplete(), "get-valid-expect-info 权威返回 validExpects 应认定为完整快照");
        assertEquals(2, validExpect.items().size());
        assertEquals("运营总监", validExpect.items().get(0).positionName());
        assertEquals("170020", validExpect.items().get(0).cityCode());
        assertEquals("南宁", validExpect.items().get(0).cityName());
        assertEquals("12-18K", validExpect.items().get(0).salaryDesc());
        assertEquals(12, validExpect.items().get(0).salaryMinK());
        assertEquals(18, validExpect.items().get(0).salaryMaxK());

        // 2. 真实 get-valid-expect-info 空 validExpects -> 权威空快照（支持真正未配置期望的账号）
        var emptyValidExpect = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api/com.liepin.csearch.pc.get-valid-expect-info",
                """
                {"flag":1,"data":{"validExpects":[]}}
                """));
        assertNotNull(emptyValidExpect);
        assertTrue(emptyValidExpect.authoritativeComplete());
        assertTrue(emptyValidExpect.items().isEmpty());

        // 3. 真实 web-resume-detail：jobWants[] + wantSalaryLow/High 元转 K + 非分页权威完整
        assertTrue(LiepinPlatformFeedProvider.isExpectationCandidateResponseUrl(
                "https://api-c.liepin.com/api/com.liepin.cresume.web-resume-detail"));
        var webResumeExpect = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api/com.liepin.cresume.web-resume-detail",
                """
                {"flag":1,"data":{"resId":"res-abc-001","jobWants":[
                  {"id":"99001","jobTitleCode":"2100123","jobTitleName":"商业化产品经理",
                   "dqCode":"020","dqName":"上海","wantSalaryLow":20000,"wantSalaryHigh":30000}
                ]}}
                """));
        assertNotNull(webResumeExpect);
        assertTrue(webResumeExpect.authoritativeComplete(), "web-resume-detail 权威返回 jobWants 应认定为完整快照");
        assertEquals(1, webResumeExpect.items().size());
        assertEquals("商业化产品经理", webResumeExpect.items().getFirst().positionName());
        assertEquals("20-30K", webResumeExpect.items().getFirst().salaryDesc());

        // 4. 关键防回归：cbff.home.page-data 恒返回空占位 jobWants.validExpects:[]，必须彻底忽略，绝不污染权威对账
        assertFalse(LiepinPlatformFeedProvider.isExpectationCandidateResponseUrl(
                "https://api-c.liepin.com/api/com.liepin.cbff.home.page-data"));
        var fakeHomeEmpty = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api/com.liepin.cbff.home.page-data",
                """
                {"flag":1,"data":{"jobWants":{"validExpects":[],"invalidExpects":[]}}}
                """));
        assertNull(fakeHomeEmpty, "cbff.home.page-data 空占位必须彻底忽略");

        // 5. 猎聘 web-resume-detail 真实简历字段（selfDescr / additionalInfo / labels / 6位年月 YYYYMM / special / descr+duty+achievement）
        var parsedResume = LiepinPlatformResumeProvider.parseResumeJsonSnapshot("""
                {"flag":1,"data":{
                  "resId":"lp-res-1",
                  "baseInfo":{"eduLevel":"04","workAge":6,"cityName":"南宁","workStatusName":"在职-看看机会"},
                  "selfDescr":"六年互联网产品与运营增长经验，具备完整商业闭环操盘能力。",
                  "additionalInfo":"持有 PMP 认证与数据分析专业证书。",
                  "labels":[{"label":"数据分析","type":1},{"label":"用户增长","type":1}],
                  "jobWants":[{"id":"99001","jobTitleName":"运营总监","dqName":"南宁","wantSalaryLow":12000,"wantSalaryHigh":18000}],
                  "workExperiences":[{"compName":"示例科技","title":"运营负责人","start":"202203","end":"999999","duty":"负责核心渠道拉新与留存转化。"}],
                  "projectExperiences":[{"projectName":"会员体系升级","role":"项目负责人","start":"202304","end":"202408",
                    "descr":"重构会员积分与复购体系。","duty":"制定需求方案与跨团队推进。","achievement":"会员复购率提升 32%。"}],
                  "eduExperiences":[{"school":"示例大学","special":"市场营销","degreeName":"本科","start":"201509","end":"201906"}],
                  "attachmentResumeList":[{"fileName":"运营总监简历.pdf"}]
                }}
                """);
        assertNotNull(parsedResume);
        String md = parsedResume.markdown();
        assertFalse(md.contains("学历：04"), "纯数字学历编码 04 不应写入基础信息");
        assertTrue(md.contains("工作年限：6年"));
        assertTrue(md.contains("六年互联网产品与运营增长经验"));
        assertTrue(md.contains("持有 PMP 认证"));
        assertTrue(md.contains("运营总监 · 南宁 · 12-18K"));
        assertTrue(md.contains("数据分析"));
        assertTrue(md.contains("示例科技 · 运营负责人（2022.03 - 至今）"));
        assertTrue(md.contains("会员体系升级 · 项目负责人（2023.04 - 2024.08）"));
        assertTrue(md.contains("重构会员积分与复购体系"));
        assertTrue(md.contains("项目职责：制定需求方案与跨团队推进"));
        assertTrue(md.contains("项目业绩：会员复购率提升 32%"));
        assertTrue(md.contains("示例大学 · 市场营销 · 本科（2015.09 - 2019.06）"));
        assertEquals(List.of("运营总监简历.pdf"), parsedResume.attachments());
    }

    @Test
    void guardsAuthoritativePaginationFailedBatchNumericCodesInternSalaryLabelsThresholdAndResumeFailureDiag() throws Exception {
        // 1. 显式分页截断信号（hasMore=true / total=2）或重 ID 折叠时，非分页权威判定必须返回 false
        var truncatedEmpty = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api/com.liepin.csearch.pc.get-valid-expect-info",
                """
                {"flag":1,"data":{"validExpects":[],"total":2,"hasMore":true}}
                """));
        assertNotNull(truncatedEmpty);
        assertFalse(truncatedEmpty.authoritativeComplete(), "带 total/hasMore 截断信号绝不可认定为权威完整空列表");

        var dupIds = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api/com.liepin.csearch.pc.get-valid-expect-info",
                """
                {"flag":1,"data":{"validExpects":[
                  {"expectId":"88001","expectJobtitleName":"产品经理","expectDqName":"上海"},
                  {"expectId":"88001","expectJobtitleName":"增长产品","expectDqName":"上海"}
                ]}}
                """));
        assertNotNull(dupIds);
        assertFalse(dupIds.authoritativeComplete(), "存在重复 expectId 折叠时不可标为权威完整");

        // 2. web-resume-detail 缺 jobWants 时（含直接请求与 api-batch/parallel 数组/映射包装），绝不可回退把顶层 title 当期望
        var resumeNoWants = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api/com.liepin.cresume.web-resume-detail",
                """
                {"flag":1,"data":{"resId":"res-002","title":"我的在线简历","dqName":"北京"}}
                """));
        assertNull(resumeNoWants, "web-resume-detail 缺失 jobWants 时不可拿顶层 title 伪造期望");

        var batchArrayResumeNoWants = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api-batch/parallel",
                """
                {"flag":1,"data":[
                  {"api":"com.liepin.cresume.web-resume-detail","response":{"flag":1,"data":{"resId":"res-002","title":"My Resume","dqName":"北京"}}}
                ]}
                """));
        assertNull(batchArrayResumeNoWants, "api-batch/parallel 数组包装的 web-resume-detail 缺失 jobWants 时不可伪造期望");

        var batchMapResumeNoWants = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api-batch/parallel",
                """
                {"flag":1,"data":{
                  "com.liepin.cresume.web-resume-detail":{"flag":1,"data":{"resId":"res-002","title":"My Resume","dqName":"北京"}}
                }}
                """));
        assertNull(batchMapResumeNoWants, "api-batch/parallel 映射包装的 web-resume-detail 缺失 jobWants 时不可伪造期望");

        // 3. api-batch/parallel 显式 flag=0 失败子项（即使内层含 code=0）与通用推荐岗（无 expect* 特征）均必须拦截
        var failedBatchChild = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api-batch/parallel",
                """
                {"flag":1,"data":[
                  {"flag":0,"data":{"code":0,"expectList":[{"expectId":"bad-1","jobTitle":"失败子项不该入库","dqName":"上海"}]}}
                ]}
                """));
        assertNull(failedBatchChild, "外层 flag=0 显式失败子项绝不可解包内层 data");

        var recJobsBatch = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api-batch/parallel",
                """
                {"flag":1,"data":[
                  {"flag":1,"data":[{"jobId":"556677","jobTitle":"推荐岗位不应误判期望","dqName":"杭州"}]}
                ]}
                """));
        assertNull(recJobsBatch, "仅含 jobTitle + dqName 无 expect* 强特征的推荐岗列表不可误判为求职期望");

        // 4. 7 位数字 expectJobtitle 缺名称时不泄漏编码；实习跨千元月薪 800-2000 统一转 1-2K 不倒挂
        var numericOnlyCode = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api/com.liepin.csearch.pc.get-valid-expect-info",
                """
                {"flag":1,"data":{"validExpects":[{"expectId":"c1","expectJobtitle":"2100123","expectDqName":"南宁"}]}}
                """));
        assertNotNull(numericOnlyCode);
        assertTrue(numericOnlyCode.items().isEmpty(), "纯数字职位编码不得泄漏为期望职位名");
        assertFalse(numericOnlyCode.authoritativeComplete());

        var internSalary = LiepinPlatformFeedProvider.parseExpectationResponse(new CapturedJson(
                "https://api-c.liepin.com/api/com.liepin.cresume.web-resume-detail",
                """
                {"flag":1,"data":{"jobWants":[
                  {"id":"int-1","jobTitleName":"市场实习生","dqName":"上海","wantSalaryLow":800,"wantSalaryHigh":2000}
                ]}}
                """));
        assertNotNull(internSalary);
        assertEquals(1, internSalary.items().size());
        assertEquals("1-2K", internSalary.items().getFirst().salaryDesc());
        assertEquals(1, internSalary.items().getFirst().salaryMinK());
        assertEquals(2, internSalary.items().getFirst().salaryMaxK());

        // 5. 猎聘在线简历：纯 labels（即便超 30 字）不可单独过有效门槛；应届生 workAge=0 与数字学历码 040 不得泄漏
        assertNull(LiepinPlatformResumeProvider.parseResumeJsonSnapshot("""
                {"flag":1,"data":{"labels":[
                  {"label":"五险一金带薪年假年底双薪补充医疗保险"},
                  {"label":"弹性工作扁平管理定期体检免费下午茶餐补"}
                ]}}
                """), "纯 labels 不可单独满足简历有效门槛");

        var freshGradResume = LiepinPlatformResumeProvider.parseResumeJsonSnapshot("""
                {"flag":1,"data":{
                  "baseInfo":{"workAge":0,"cityName":"杭州"},
                  "selfDescr":"2026 届应届毕业生，主修数据科学与大数据技术，有两段数据分析实习经历。",
                  "eduExperiences":[{"school":"浙江示例大学","special":"数据科学","degree":"040","start":"202209","end":"202606"}]
                }}
                """);
        assertNotNull(freshGradResume);
        assertFalse(freshGradResume.markdown().contains("工作年限：0"), "应届生 workAge=0 不应输出工作年限：0");
        assertFalse(freshGradResume.markdown().contains("040"), "教育经历数字学历码 040 不得泄漏");
        assertTrue(freshGradResume.markdown().contains("浙江示例大学 · 数据科学（2022.09 - 2026.06）"));

        // 6. 猎聘在线简历失败分支（EMPTY / NOT_LOGGED_IN）在 DETAILED 模式下同样记录 LIEPIN_RESUME_SYNC_RESULT
        PlaywrightManager manager = mock(PlaywrightManager.class);
        Page page = mock(Page.class);
        when(manager.isLoggedIn("liepin")).thenReturn(true);
        when(page.url()).thenReturn("https://passport.liepin.com/login?token=secretLp99");
        when(page.locator(anyString())).thenReturn(mock(com.microsoft.playwright.Locator.class));
        doThrow(new RuntimeException("fast-exit")).when(page).waitForTimeout(anyDouble());
        when(manager.<com.zeqi.application.scoring.dto.PlatformResumeModels.PlatformResumeFetchResult>callWithReadOnlyTab(eq("liepin"), any()))
                .thenAnswer(inv -> inv.<Function<Page, com.zeqi.application.scoring.dto.PlatformResumeModels.PlatformResumeFetchResult>>getArgument(1).apply(page));

        var diagnostics = new BrowserDiagnosticsService();
        diagnostics.setMode(DiagnosticMode.DETAILED);
        var resumeProvider = new LiepinPlatformResumeProvider(manager);
        ReflectionTestUtils.setField(resumeProvider, "diagnosticsService", diagnostics);

        var res = resumeProvider.fetchOnlineResume("liepin");
        assertEquals(com.zeqi.application.scoring.dto.PlatformResumeModels.STATUS_NOT_LOGGED_IN, res.status());
        var events = diagnostics.getRecentEvents(10);
        assertEquals(1, events.size());
        assertEquals("LIEPIN_RESUME_SYNC_RESULT", events.getFirst().code());
        assertEquals("NOT_LOGGED_IN", events.getFirst().meta().get("outcome"));
        assertFalse(events.getFirst().toString().contains("secretLp99"));
    }

    private static Request mockFinishedRequest(String url, String body) {
        Request req = mock(Request.class);
        Response resp = mock(Response.class);
        when(req.response()).thenReturn(resp);
        when(resp.url()).thenReturn(url);
        when(resp.status()).thenReturn(200);
        when(resp.headers()).thenReturn(Map.of("content-type", "application/json;charset=UTF-8"));
        when(resp.text()).thenReturn(body);
        return req;
    }
}
