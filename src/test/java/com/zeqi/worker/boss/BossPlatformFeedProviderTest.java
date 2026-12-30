package com.zeqi.worker.boss;

import com.microsoft.playwright.Page;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.diagnostics.DiagnosticMode;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.ExpectationDetectionResult;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.FavoriteListFetchResult;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static com.zeqi.application.scoring.dto.PlatformExpectationModels.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BossPlatformFeedProviderTest {

    private final BossPlatformFeedProvider provider = new BossPlatformFeedProvider(null);

    @Test
    void onlyExplicitSuccessfulEmptyExpectationArrayCanRemoveExistingExpectations() {
        for (String invalid : new String[]{
                "{}",
                "{\"code\": 8, \"zpData\": {\"expectList\": []}}",
                "{\"code\": \"error\", \"zpData\": {\"expectList\": []}}",
                "{\"code\": 0, \"zpData\": {\"expectList\": [{}]}}",
                "{\"code\": 0, \"zpData\": {\"jobList\": []}}"
        }) {
            assertEquals(STATUS_ERROR, detect(invalid).status(), invalid);
        }
        var empty = detect("{\"code\": 0, \"zpData\": {\"expectList\": []}}");
        assertEquals(STATUS_EMPTY, empty.status());
        assertTrue(empty.expectations().isEmpty());

        var zeroLocation = detect("""
                {"code":0,"zpData":{"expectList":[{"encryptExpectId":"exp-zero","positionName":"运维工程师","location":0,"locationName":"全国"}]}}
                """);
        assertEquals(STATUS_SUCCESS, zeroLocation.status());
        assertEquals(1, zeroLocation.expectations().size());
        assertNull(zeroLocation.expectations().getFirst().cityCode(), "location=0 不得落库为无效 cityCode=0");
        assertEquals("全国", zeroLocation.expectations().getFirst().cityName());

        // 数字 position 编码不得遮蔽后续有效 jobName，location=0 不得遮蔽后续有效 cityCode
        var numericFieldsFallback = detect("""
                {"code":0,"zpData":{"expectList":[{"id":42,"position":100101,"jobName":"Java开发","location":0,"cityCode":"101020100","cityName":"上海"}]}}
                """);
        assertEquals(STATUS_SUCCESS, numericFieldsFallback.status());
        var parsedItem = numericFieldsFallback.expectations().getFirst();
        assertEquals("Java开发", parsedItem.positionName());
        assertEquals("100101", parsedItem.positionCode());
        assertEquals("101020100", parsedItem.cityCode());
        assertEquals("上海", parsedItem.cityName());

        // 仅有纯数字 position 编码且缺少可读名称时，必须拒绝落库
        assertEquals(STATUS_ERROR, detect("""
                {"code":0,"zpData":{"expectList":[{"id":43,"position":100101,"location":"101020100","locationName":"上海"}]}}
                """).status());
    }

    @Test
    void favoritePaginationStopsAtThreePagesAndPreservesDistinctRecruiterKeys() {
        Page page = readyPage();
        when(page.evaluate(anyString(), contains("page=1&"))).thenReturn(favoritePage("same", "a", true));
        when(page.evaluate(anyString(), contains("page=2&"))).thenReturn(favoritePage("same", "b", true));
        when(page.evaluate(anyString(), contains("page=3&"))).thenReturn(favoritePage("other", "c", true));

        var result = fetch(page);
        assertEquals(STATUS_SUCCESS, result.status());
        assertTrue(result.truncated());
        assertFalse(result.confirmedApiOk());
        assertEquals(3, result.items().size());
        verify(page, never()).evaluate(anyString(), contains("page=4&"));
    }

    @Test
    void onlyCompleteFavoriteApiPaginationCanConfirmAbsence() {
        Page page = readyPage();
        when(page.evaluate(anyString(), contains("page=1&"))).thenReturn(favoritePage("first", "a", true));
        when(page.evaluate(anyString(), contains("page=2&"))).thenReturn("{}");
        var partial = fetch(page);
        assertTrue(partial.truncated());
        assertFalse(partial.confirmedApiOk());
        assertEquals(1, partial.items().size());

        when(page.evaluate(anyString(), contains("page=2&"))).thenReturn(favoritePage("second", "b", false));
        var complete = fetch(page);
        assertTrue(complete.confirmedApiOk());
        assertFalse(complete.truncated());
        assertEquals(2, complete.items().size());

        when(page.evaluate(anyString(), contains("page=1&"))).thenReturn(
                "{\"code\":0,\"zpData\":{\"cardList\":[]}}");
        assertFalse(fetch(page).confirmedApiOk());

        when(page.evaluate(anyString(), contains("page=1&"))).thenReturn(
                "{\"code\":0,\"zpData\":{\"cardList\":[],\"hasMore\":false}}");
        var empty = fetch(page);
        assertTrue(empty.confirmedApiOk());
        assertTrue(empty.items().isEmpty());
    }

    @Test
    void expectationDiagnosticsRespectDetailedModeAndStripPii() throws Exception {
        var diagnostics = new BrowserDiagnosticsService();
        var diagProvider = new BossPlatformFeedProvider(null);
        ReflectionTestUtils.setField(diagProvider, "diagnosticsService", diagnostics);

        Page unconfirmedPage = readyPage();
        when(unconfirmedPage.url()).thenReturn("https://www.zhipin.com/web/geek/jobs?ka=secret-user-query");
        when(unconfirmedPage.evaluate(anyString(), anyString())).thenReturn(
                "{\"code\":0,\"zpData\":{\"realName\":\"李四\",\"phone\":\"13900139000\",\"unknownList\":[{\"title\":\"内部机密\"}]}}");

        // BASIC 模式不记录 COLLECT_DIAG
        ExpectationDetectionResult basicRes = ReflectionTestUtils.invokeMethod(diagProvider, "detectBossExpectationsInTab", unconfirmedPage);
        assertEquals(STATUS_ERROR, basicRes.status());
        assertTrue(diagnostics.getRecentEvents(10).isEmpty());

        // DETAILED 模式记录脱敏结构与状态
        diagnostics.setMode(DiagnosticMode.DETAILED);
        ExpectationDetectionResult detailRes = ReflectionTestUtils.invokeMethod(diagProvider, "detectBossExpectationsInTab", unconfirmedPage);
        assertEquals(STATUS_ERROR, detailRes.status());
        var events = diagnostics.getRecentEvents(10);
        assertEquals(1, events.size());
        var ev = events.getFirst();
        assertEquals("BOSS_EXPECTATION_RESULT", ev.code());
        assertEquals(BrowserDiagnosticsService.CAT_COLLECT_DIAG, ev.category());
        assertEquals("UNCONFIRMED", ev.meta().get("outcome"));
        assertTrue(String.valueOf(ev.meta().get("schemas")).contains("unknownList[1]"));
        String serialized = ev.toString();
        assertFalse(serialized.contains("secret-user-query"));
        assertFalse(serialized.contains("李四"));
        assertFalse(serialized.contains("13900139000"));
        assertFalse(serialized.contains("内部机密"));

        // 成功路径记录 SUCCESS 且不泄露岗位名等值
        Page okPage = readyPage();
        when(okPage.evaluate(anyString(), anyString())).thenReturn(
                "{\"code\":0,\"zpData\":{\"expectList\":[{\"encryptExpectId\":\"exp-1\",\"positionName\":\"产品总监\",\"locationName\":\"上海\"}]}}");
        ExpectationDetectionResult okRes = ReflectionTestUtils.invokeMethod(diagProvider, "detectBossExpectationsInTab", okPage);
        assertEquals(STATUS_SUCCESS, okRes.status());
        var latestEvents = diagnostics.getRecentEvents(10);
        assertEquals(2, latestEvents.size());
        var latest = latestEvents.getFirst();
        assertEquals("BOSS_EXPECTATION_RESULT", latest.code());
        assertEquals("SUCCESS", latest.meta().get("outcome"));
        assertEquals(1L, ((Number) latest.meta().get("itemCount")).longValue());
        assertFalse(latest.toString().contains("产品总监"));
    }

    private ExpectationDetectionResult detect(String body) {
        Page page = readyPage();
        when(page.evaluate(anyString(), anyString())).thenReturn(body);
        return ReflectionTestUtils.invokeMethod(provider, "detectBossExpectationsInTab", page);
    }

    private FavoriteListFetchResult fetch(Page page) {
        return ReflectionTestUtils.invokeMethod(provider, "fetchBossFavoritesInTab", page);
    }

    private static Page readyPage() {
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.zhipin.com/web/geek/jobs");
        when(page.evaluate(anyString())).thenReturn(true);
        return page;
    }

    private static String favoritePage(String job, String recruiter, boolean more) {
        return """
                {"code":0,"zpData":{"hasMore":%s,"cardList":[{"encryptJobId":"%s","encryptBossId":"%s"}]}}
                """.formatted(more, job, recruiter);
    }
}
