package com.zeqi.worker.boss;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.BossOptionEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.utils.Bot;
import com.zeqi.worker.utils.PlaywrightUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.zeqi.worker.boss.Boss.CardScanAction.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BossCollectionRegressionTest {

    @Test
    void verificationPauseEscapesBothNavigationRetries() {
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.zhipin.com/web/user/safe/verify-slider");
        Boss boss = new Boss(null, null, null);
        boss.setPage(page);
        boss.setExecutionMode(Boss.ExecutionMode.MONITOR_SCAN);
        String url = "https://www.zhipin.com/web/geek/jobs";
        try (var sleep = mockStatic(PlaywrightUtil.class)) {
            var pause = assertThrows(RuntimeException.class,
                    () -> ReflectionTestUtils.invokeMethod(boss, "openJobListWithRetry", "test", url, ""));
            assertEquals("SecurityVerifyPausedException", pause.getClass().getSimpleName());
            verify(page).navigate(eq(url), any(Page.NavigateOptions.class));
            verify(page, never()).waitForSelector(anyString(), any(Page.WaitForSelectorOptions.class));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void apiExpiryDuringFooterReadStopsBeforeScrollingAndPreservesVerification(boolean onVerificationPage) {
        String jobsUrl = "https://www.zhipin.com/web/geek/jobs";
        String verifyUrl = "https://www.zhipin.com/web/user/safe/verify-slider";
        AtomicReference<String> currentUrl = new AtomicReference<>(jobsUrl);
        Page page = mock(Page.class);
        when(page.url()).thenAnswer(call -> currentUrl.get());

        List<Consumer<Response>> listeners = new ArrayList<>();
        doAnswer(call -> {
            listeners.add(call.getArgument(0));
            return null;
        }).when(page).onResponse(any());
        Response response = mock(Response.class);
        when(response.url()).thenReturn("https://www.zhipin.com/wapi/zpgeek/search/joblist.json");
        when(response.status()).thenReturn(200);
        when(response.text()).thenReturn("{\"code\":1,\"message\":\"请先登录\"}");

        Locator footer = mock(Locator.class);
        when(page.locator("div#footer, #footer")).thenReturn(footer);
        when(footer.count()).thenAnswer(call -> {
            listeners.forEach(listener -> listener.accept(response));
            if (onVerificationPage) currentUrl.set(verifyUrl);
            return 0;
        });

        Boss boss = new Boss(mock(BossService.class), null, null);
        boss.setPage(page);
        boss.setExecutionMode(Boss.ExecutionMode.MONITOR_SCAN);
        try (var sleep = mockStatic(PlaywrightUtil.class); var notifications = mockStatic(Bot.class)) {
            var stop = assertThrows(RuntimeException.class, () -> ReflectionTestUtils.invokeMethod(
                    boss, "scanJobListSession", "fixture", jobsUrl, "", "fixture",
                    "KEYWORD", "fixture", null, null));
            assertEquals(onVerificationPage ? "SecurityVerifyPausedException" : "LoginExpiredException",
                    stop.getClass().getSimpleName());
        }
        assertEquals(true, ReflectionTestUtils.getField(boss, "hitLoginExpired"));
        assertEquals(onVerificationPage, ReflectionTestUtils.getField(boss, "hitSecurityVerify"));
        verify(page, never()).evaluate(contains("window.scroll"));
        verify(page, times(2)).offResponse(any());
    }

    @Test
    void expectationScanUsesTargetedSearchUrlResolvesCityAndDeduplicatesSameCityKeyword() {
        BossService bossService = mock(BossService.class);
        BossOptionEntity chengdu = new BossOptionEntity();
        chengdu.setCode("101270100");
        chengdu.setName("成都");
        when(bossService.normalizeCityToName("成都市")).thenReturn("成都");
        when(bossService.findOptionByTypeAndName("city", "成都")).thenReturn(chengdu);

        Boss boss = new Boss(bossService, null, null);
        BossConfig cfg = new BossConfig();
        cfg.setCityCode(List.of("101010100"));
        cfg.setDegree(List.of("203"));
        boss.setConfig(cfg);

        PlatformExpectationBindingEntity byCode = new PlatformExpectationBindingEntity();
        byCode.setExpectId("1592007972");
        byCode.setPositionName("运维工程师");
        byCode.setCityCode("101270100");
        byCode.setCityName("成都");
        assertEquals("运维工程师", Boss.resolveExpectQueryTerm(byCode));
        assertEquals("101270100", boss.resolveExpectCityCode(byCode));
        assertEquals(
                "https://www.zhipin.com/web/geek/jobs?city=101270100&degree=203&query=%E8%BF%90%E7%BB%B4%E5%B7%A5%E7%A8%8B%E5%B8%88",
                Boss.buildExpectationSearchUrl(cfg, "101270100", "运维工程师")
        );

        // 仅含城市中文名（如 DOM 兜底同步）时，从 Boss 城市字典解析城市编码
        PlatformExpectationBindingEntity byName = new PlatformExpectationBindingEntity();
        byName.setExpectId("dom:ops");
        byName.setPositionName("系统运维");
        byName.setCityName("成都市");
        assertEquals("101270100", boss.resolveExpectCityCode(byName));

        // 期望城市为「全国/不限」时映射为全国编码；无城市时回退配置城市
        PlatformExpectationBindingEntity nationwide = new PlatformExpectationBindingEntity();
        nationwide.setPositionName("SRE");
        nationwide.setCityName("全国");
        assertEquals(BossService.NATIONWIDE_CITY_CODE, boss.resolveExpectCityCode(nationwide));

        PlatformExpectationBindingEntity noCity = new PlatformExpectationBindingEntity();
        noCity.setPositionName("DevOps");
        assertEquals("101010100", boss.resolveExpectCityCode(noCity));

        // 平台接口偶发返回 cityCode="0"（未设置）时，必须拒绝 "0" 并回退到 cityName / 配置城市，禁止拼出 ?city=0
        PlatformExpectationBindingEntity zeroCodeWithCity = new PlatformExpectationBindingEntity();
        zeroCodeWithCity.setPositionName("系统运维");
        zeroCodeWithCity.setCityCode("0");
        zeroCodeWithCity.setCityName("成都");
        assertEquals("101270100", boss.resolveExpectCityCode(zeroCodeWithCity));

        PlatformExpectationBindingEntity zeroCodeOnly = new PlatformExpectationBindingEntity();
        zeroCodeOnly.setPositionName("系统运维");
        zeroCodeOnly.setCityCode("0");
        assertEquals("101010100", boss.resolveExpectCityCode(zeroCodeOnly));

        // positionName 为空回退 expectLabel 时，仅取「·」前的职位段，避免把城市和薪资拼进 ?query=
        PlatformExpectationBindingEntity labelOnly = new PlatformExpectationBindingEntity();
        labelOnly.setExpectLabel("运维工程师 · 成都 · 8-11K");
        assertEquals("运维工程师", Boss.resolveExpectQueryTerm(labelOnly));

        // 存量脏数据 positionName 为纯数字编码时，拒绝用编码开搜并回退 expectLabel
        PlatformExpectationBindingEntity numericPosWithLabel = new PlatformExpectationBindingEntity();
        numericPosWithLabel.setPositionName("100101");
        numericPosWithLabel.setExpectLabel("Java开发 · 上海");
        assertEquals("Java开发", Boss.resolveExpectQueryTerm(numericPosWithLabel));

        PlatformExpectationBindingEntity numericPosOnly = new PlatformExpectationBindingEntity();
        numericPosOnly.setPositionName("100101");
        numericPosOnly.setExpectLabel("100101 · 上海");
        assertNull(Boss.resolveExpectQueryTerm(numericPosOnly));

        // 平台 UI 栏目噪声标题必须被忽略，防止以「求职偏好」等泛词开搜
        PlatformExpectationBindingEntity noise = new PlatformExpectationBindingEntity();
        noise.setPositionName("求职偏好");
        assertNull(Boss.resolveExpectQueryTerm(noise));

        // 验证通道 1 与通道 2 同城同词去重：通道 1 已扫描 (101270100, 运维工程师) 后，通道 2 不再重复访问相同 URL
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.zhipin.com/web/geek/jobs?city=101270100&query=%E8%BF%90%E7%BB%B4%E5%B7%A5%E7%A8%8B%E5%B8%88");
        Locator footer = mock(Locator.class);
        when(footer.count()).thenReturn(1);
        when(footer.first()).thenReturn(footer);
        when(footer.isVisible()).thenReturn(true);
        Locator emptyCards = mock(Locator.class);
        when(emptyCards.count()).thenReturn(0);
        when(page.locator(anyString())).thenAnswer(inv -> {
            String sel = inv.getArgument(0);
            if ("div#footer, #footer".equals(sel)) return footer;
            return emptyCards;
        });

        List<String> navigatedUrls = new ArrayList<>();
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            navigatedUrls.add(inv.getArgument(0));
            return null;
        });
        when(bossService.listAllBossJobs()).thenReturn(List.of());

        Boss scanBoss = new Boss(bossService, null, null);
        BossConfig scanCfg = new BossConfig();
        scanCfg.setAutoGreet(false);
        scanCfg.setEnableExpectFeed(true);
        scanCfg.setEnableKeywordSearch(true);
        scanCfg.setCityCode(List.of("101270100"));
        scanCfg.setKeywords(List.of("运维工程师", "Linux运维"));
        scanCfg.setMonitorMaxScan(5);
        scanBoss.setPage(page);
        scanBoss.setConfig(scanCfg);
        scanBoss.setActiveExpectations(List.of(byCode));
        scanBoss.setExecutionMode(Boss.ExecutionMode.MONITOR_SCAN);
        scanBoss.setProgressCallback((m, c, t) -> {});

        try (var sleep = mockStatic(PlaywrightUtil.class)) {
            scanBoss.executeWithSummary();
        }

        assertEquals(2, navigatedUrls.size(), "通道 1 与通道 2 同城同词应去重，仅导航 2 次而非 3 次: " + navigatedUrls);
        assertTrue(navigatedUrls.get(0).contains("city=101270100") && navigatedUrls.get(0).contains("query=%E8%BF%90%E7%BB%B4%E5%B7%A5%E7%A8%8B%E5%B8%88"),
                "通道 1 应使用期望职位名与城市走定向搜索 URL: " + navigatedUrls.get(0));
        assertTrue(navigatedUrls.get(1).contains("city=101270100") && navigatedUrls.get(1).contains("query=Linux%E8%BF%90%E7%BB%B4"),
                "通道 2 应跳过已覆盖的「运维工程师」，直接搜索「Linux运维」: " + navigatedUrls.get(1));
        assertEquals(CanonicalJob.SOURCE_KEYWORD_SEARCH, CanonicalJob.normalizeSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH));
    }

    @Test
    void deliveredJobsCanBeCheckedForReopeningOrConditionChangesInBothModes() {
        BossJobDataEntity delivered = new BossJobDataEntity();
        delivered.setDeliveryStatus("已投递");
        delivered.setSalary("20-30K");
        delivered.setJobDescription("existing JD");
        Boss.ListCardSnapshot changed = new Boss.ListCardSnapshot(
                "job", "hr", "title", "25-35K", null, null, null, null, null);
        for (Boss.ExecutionMode mode : Boss.ExecutionMode.values()) {
            delivered.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
            assertEquals(FETCH_DETAIL_REOPENED, action(mode, delivered, changed, 2, 1));
            delivered.setObservationStatus(BossService.OBS_ACTIVE);
            assertEquals(FETCH_DETAIL_CHANGED, action(mode, delivered, changed, 2, 1));
            assertEquals(LIST_ONLY_REFRESH, action(mode, delivered, null, 2, 1));
        }
    }

    @Test
    void loadedDetailUsesZeroClicksEvenWithExhaustedRunAndDailyBudgets() {
        Response response = mock(Response.class);
        Request request = mock(Request.class);
        when(response.url()).thenReturn("https://www.zhipin.com/wapi/zpgeek/job/detail.json");
        when(response.request()).thenReturn(request);
        when(request.method()).thenReturn("GET");
        when(response.status()).thenReturn(200);
        String detail = """
                {"code":0,"zpData":{"jobInfo":{"encryptId":"first","postDescription":"JD"}}}
                """;
        when(response.text()).thenReturn(detail);
        Map<String, String> cached = new HashMap<>();
        Boss.cacheEntryDetail(response, cached);
        assertEquals(detail, cached.get("first"));
        assertNull(cached.get("other"));
        for (Boss.ExecutionMode mode : Boss.ExecutionMode.values()) {
            assertEquals(FETCH_DETAIL_NEW, action(mode, null, null, 0, 0));
            assertEquals(DEFER_DETAIL, action(mode, null, null, 1, 2));
            assertEquals(FETCH_DETAIL_NEW, action(mode, null, null, 2, 2));
        }
    }

    @Test
    void detailBudgetReportsTheDailyShortfallAndResumesInTheOriginalMode() {
        var run = Boss.DetailBudgetCap.forDeferredAttempt(2, 148, 150);
        var daily = Boss.DetailBudgetCap.forDeferredAttempt(2, 149, 150);

        assertEquals(Boss.DetailBudgetCap.RUN, run);
        assertEquals(Boss.DetailBudgetCap.DAILY, daily);
        assertEquals(daily, run.merge(daily));
        assertEquals(daily, daily.merge(run));
        assertEquals("可再次用「增量快扫」续采", run.resumeHint(Boss.ExecutionMode.MONITOR_SCAN));
        assertEquals("可再次按原深度采集方式续采", run.resumeHint(Boss.ExecutionMode.FULL_DELIVERY));
        assertEquals("明日可用「增量快扫」续采", daily.resumeHint(Boss.ExecutionMode.MONITOR_SCAN));
        assertEquals("明日可按原深度采集方式续采", daily.resumeHint(Boss.ExecutionMode.FULL_DELIVERY));
    }

    private static Boss.CardScanAction action(Boss.ExecutionMode mode, BossJobDataEntity job,
                                              Boss.ListCardSnapshot snapshot, int budget, int clicks) {
        return Boss.decideCardScanAction(mode, job, snapshot, Set.of(), 0, budget, 0, budget,
                24, LocalDateTime.now(), false, clicks);
    }
}
