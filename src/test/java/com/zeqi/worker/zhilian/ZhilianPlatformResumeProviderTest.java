package com.zeqi.worker.zhilian;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.diagnostics.DiagnosticMode;
import com.zeqi.application.scoring.dto.PlatformResumeModels;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.utils.PlatformWebReadUtils.CapturedJson;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ZhilianPlatformResumeProviderTest {

    @Test
    void parsesRealZhilianWireSchemaAcrossAllSectionsWithoutNumericCodes() {
        String realSchemaJson = """
                {
                  "code": 200,
                  "data": {
                    "resumeNumber": "JM-SYNTH-001",
                    "extend": {
                      "workYearShow": "6年"
                    },
                    "Profile": [
                      {
                        "eduHighestLevelTranslation": "本科",
                        "currentCityTranslation": "南宁",
                        "currentStatusTranslationCN": "在职-考虑机会"
                      }
                    ],
                    "SelfEvaluate": [
                      {
                        "selfEvaContent": "六年跨境与国内电商全链路运营实战经验，擅长店铺诊断、数据分析与广告投流优化。"
                      }
                    ],
                    "UnifiedPurpose": [
                      {
                        "pnewPreferredJobTypeTranslation": "数据分析师",
                        "preferredLocationTranslation": "南宁",
                        "preferredSalaryTranslation": "6000-10000元/月",
                        "preferredSalaryMin": 6000,
                        "preferredSalaryMax": 10000
                      }
                    ],
                    "ProfessionalSkill": [
                      {"proskillName": "SQL数据分析", "proskillLevel": "熟练"},
                      {"proskillName": "PowerBI", "proskillLevel": "掌握"}
                    ],
                    "WorkExperience": [
                      {
                        "companyName": "示例商贸公司",
                        "jobTitle": "电商运营主管",
                        "startDate": 1706716800000,
                        "endDate": 0,
                        "workDesc": "负责品牌旗舰店全链路经营与广告投放，年度 GMV 同比提升 120%。",
                        "skillTagList": [
                          {"name": "数据分析"},
                          {"name": "直通车投放"}
                        ]
                      }
                    ],
                    "ProjectExperience": [
                      {
                        "proExpProjectName": "全域流量增长改造项目",
                        "proExpRole": "项目负责人",
                        "proExpStartDate": 1680307200000,
                        "proExpEndDate": 1701360000000,
                        "proExpProjectDesc": "重构搜索流量与商品详情转化漏斗，整体点击转化率提升 28%。"
                      }
                    ],
                    "EducationExperience": [
                      {
                        "eduSchoolName": "示例大学",
                        "eduMajorT": "071201",
                        "eduMajorSmallType": "1029",
                        "eduMajorV": "应用统计学",
                        "eduBackground": "4",
                        "eduBackgroundTranslation": "本科",
                        "eduStartDate": 1441065600000,
                        "eduEndDate": 1561852800000
                      }
                    ]
                  }
                }
                """;

        var parsed = ZhilianPlatformResumeProvider.parseResumeJsonSnapshot(realSchemaJson);
        assertNotNull(parsed);
        String md = parsed.markdown();
        assertTrue(md.contains("## 基础信息"));
        assertTrue(md.contains("学历：本科"));
        assertTrue(md.contains("工作年限：6年"));
        assertTrue(md.contains("所在城市：南宁"));
        assertTrue(md.contains("## 个人优势"));
        assertTrue(md.contains("六年跨境与国内电商全链路运营实战经验"));
        assertTrue(md.contains("## 求职意向"));
        assertTrue(md.contains("数据分析师"));
        assertTrue(md.contains("## 专业技能"));
        assertTrue(md.contains("SQL数据分析"));
        assertTrue(md.contains("直通车投放"));
        assertTrue(md.contains("## 工作经历"));
        assertTrue(md.contains("示例商贸公司 · 电商运营主管（2024.02 - 至今）"));
        assertTrue(md.contains("## 项目经历"));
        assertTrue(md.contains("全域流量增长改造项目 · 项目负责人"));
        assertTrue(md.contains("重构搜索流量与商品详情转化漏斗"));
        assertTrue(md.contains("## 教育经历"));
        assertTrue(md.contains("示例大学 · 应用统计学 · 本科"));
        assertFalse(md.contains("071201"), "数字专业编码 eduMajorT 绝不可写入简历正文");
        assertFalse(md.contains("1029"), "数字编码 eduMajorSmallType 绝不可写入简历正文");
    }

    @Test
    void mergesSplitResponsesByResumeIdentityIsolatesMultipleResumesAndRejectsNoiseUrls() {
        assertTrue(ZhilianPlatformResumeProvider.isZhilianResumeNoiseUrl("https://fe-api.zhaopin.com/c/i/resume/common"));
        assertTrue(ZhilianPlatformResumeProvider.isZhilianResumeNoiseUrl("https://fe-api.zhaopin.com/c/i/resume/analysis/abstract"));
        assertTrue(ZhilianPlatformResumeProvider.isZhilianResumeNoiseUrl("https://fe-api.zhaopin.com/c/i/resume/diagnosis"));
        assertFalse(ZhilianPlatformResumeProvider.isZhilianResumeNoiseUrl("https://fe-api.zhaopin.com/c/i/resume"));
        assertFalse(ZhilianPlatformResumeProvider.isZhilianResumeNoiseUrl("https://cgate.zhaopin.com/resumeapi/parseMultiple/getFileList"));

        CapturedJson noiseCommon = new CapturedJson(
                "https://fe-api.zhaopin.com/c/i/resume/common",
                """
                {"code":200,"data":{"WorkExperience":[{"companyName":"字典噪声公司","jobTitle":"不该落库","workDesc":"这是字典噪声不应合并进简历正文"}]}}
                """);
        CapturedJson workPart = new CapturedJson(
                "https://fe-api.zhaopin.com/c/i/resume/work",
                """
                {"code":200,"data":{"resumeNumber":"RES-A","WorkExperience":[
                  {"companyName":"星云科技","jobTitle":"后端工程师","startDate":"2022-03","endDate":"至今",
                   "workDesc":"负责核心支付与对账微服务架构升级，日均处理百万级订单。"}
                ]}}
                """);
        CapturedJson projPart = new CapturedJson(
                "https://fe-api.zhaopin.com/c/i/resume/project",
                """
                {"code":200,"data":{"resumeNumber":"RES-A","ProjectExperience":[
                  {"proExpProjectName":"清结算引擎重构","proExpStartDate":"2023-01","proExpEndDate":"2024-06",
                   "proExpProjectDesc":"实现分布式幂等账务引擎，对账耗时从 2 小时降至 5 分钟。"}
                ]}}
                """);
        CapturedJson eduPart = new CapturedJson(
                "https://fe-api.zhaopin.com/c/i/resume/edu",
                """
                {"code":200,"data":{"resumeNumber":"RES-A","EducationExperience":[
                  {"eduSchoolName":"华东示例大学","eduMajorV":"软件工程","eduBackgroundTranslation":"本科","eduStartDate":"2016-09","eduEndDate":"2020-06"}
                ]}}
                """);
        CapturedJson otherResume = new CapturedJson(
                "https://fe-api.zhaopin.com/c/i/resume/other",
                """
                {"code":200,"data":{"resumeNumber":"RES-B","WorkExperience":[
                  {"companyName":"另一份独立简历公司","jobTitle":"行政专员","workDesc":"另一份简历工作经历，绝不应与 RES-A 混拼。"}
                ]}}
                """);
        CapturedJson attachmentsResp = new CapturedJson(
                "https://cgate.zhaopin.com/resumeapi/parseMultiple/getFileList",
                """
                {"code":200,"data":{"fileList":[{"fileName":"后端工程师-2026.pdf"}]}}
                """);

        var merged = ZhilianPlatformResumeProvider.pickBestResume(
                List.of(noiseCommon, otherResume, workPart, projPart, eduPart, attachmentsResp));
        assertNotNull(merged);
        assertTrue(merged.markdown().contains("星云科技"));
        assertTrue(merged.markdown().contains("清结算引擎重构"));
        assertTrue(merged.markdown().contains("华东示例大学 · 软件工程 · 本科"));
        assertEquals(List.of("后端工程师-2026.pdf"), merged.attachments());
        assertFalse(merged.markdown().contains("字典噪声公司"), "噪声接口绝不可被合并");
        assertFalse(merged.markdown().contains("另一份独立简历公司"), "不同 resumeNumber 的简历绝不可混拼");
    }

    @Test
    void detailedDiagnosticsRecordsSanitizedZhilianResumeSummaryAndRespectsMode() throws Exception {
        PlaywrightManager manager = mock(PlaywrightManager.class);
        Page page = mock(Page.class);
        AtomicReference<Consumer<Request>> listener = new AtomicReference<>();

        when(manager.isLoggedIn("zhilian")).thenReturn(true);
        when(page.url()).thenReturn("https://i.zhaopin.com/resume?token=secretTok999");
        when(page.locator(anyString())).thenReturn(mock(Locator.class));
        doAnswer(inv -> {
            listener.set(inv.getArgument(0));
            return null;
        }).when(page).onRequestFinished(any());
        doThrow(new RuntimeException("fast-exit")).when(page).waitForTimeout(anyDouble());
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            if (listener.get() != null) {
                listener.get().accept(mockFinishedRequest(
                        "https://fe-api.zhaopin.com/c/i/resume?auth=secretAuth777",
                        """
                        {"code":200,"data":{"resumeNumber":"JM-DIAG-1","userName":"张三","mobile":"13800138000",
                          "SelfEvaluate":[{"selfEvaContent":"七年供应链与数据分析经验，擅长库存周转与预测模型优化。"}],
                          "WorkExperience":[{"companyName":"敏感公司名","jobTitle":"供应链经理","startDate":"2021-01","endDate":"至今",
                            "workDesc":"负责全国仓网补货策略与成本优化，库存周转天数降低 25%。"}]
                        }}
                        """));
            }
            return null;
        });
        when(manager.<PlatformResumeModels.PlatformResumeFetchResult>callWithReadOnlyTab(eq("zhilian"), any()))
                .thenAnswer(inv -> inv.<Function<Page, PlatformResumeModels.PlatformResumeFetchResult>>getArgument(1).apply(page));

        var diagnostics = new BrowserDiagnosticsService();
        var provider = new ZhilianPlatformResumeProvider(manager);
        ReflectionTestUtils.setField(provider, "diagnosticsService", diagnostics);

        // 1. BASIC 模式不记录 COLLECT_DIAG，且 sourceIdentity 必须为哈希指纹、绝不存明文 resumeNumber
        var basicRes = provider.fetchOnlineResume("zhilian");
        assertEquals(PlatformResumeModels.STATUS_SUCCESS, basicRes.status());
        assertNotNull(basicRes.sourceIdentity());
        assertTrue(basicRes.sourceIdentity().matches("^zhilian:[0-9a-f]{64}$"), "应保存 SHA-256 本地指纹而非原始编号");
        assertFalse(basicRes.sourceIdentity().contains("JM-DIAG-1"), "绝不可明文落库原始 resumeNumber");
        assertTrue(diagnostics.getRecentEvents(10).isEmpty());

        // 2. DETAILED 模式记录严格无 PII 摘要
        diagnostics.setMode(DiagnosticMode.DETAILED);
        var detailedRes = provider.fetchOnlineResume("zhilian");
        assertEquals(PlatformResumeModels.STATUS_SUCCESS, detailedRes.status());
        var events = diagnostics.getRecentEvents(10);
        assertEquals(1, events.size());
        var ev = events.getFirst();
        assertEquals("ZHILIAN_RESUME_SYNC_RESULT", ev.code());
        assertEquals(BrowserDiagnosticsService.CAT_COLLECT_DIAG, ev.category());
        assertEquals("SUCCESS", ev.meta().get("outcome"));
        assertTrue(String.valueOf(ev.meta().get("sections")).contains("adv=1"));
        assertTrue(String.valueOf(ev.meta().get("sections")).contains("work=1"));
        String serialized = ev.toString();
        assertFalse(serialized.contains("secretTok999"));
        assertFalse(serialized.contains("secretAuth777"));
        assertFalse(serialized.contains("张三"));
        assertFalse(serialized.contains("13800138000"));
        assertFalse(serialized.contains("敏感公司名"));

        // 3. OFF 模式静默且清空
        diagnostics.setMode(DiagnosticMode.OFF);
        provider.fetchOnlineResume("zhilian");
        assertTrue(diagnostics.getRecentEvents(10).isEmpty());
    }

    @Test
    void guardsShortCandidateOrderingAnonymousBodyIsolationFailedEnvelopesEmptyAttachmentsAndFreshGrad() {
        // 1. 短候选（2 节但不足 30 有效字）绝不可淘汰 1 节长有效简历
        CapturedJson shortTwoSections = new CapturedJson(
                "https://fe-api.zhaopin.com/c/i/resume/short",
                """
                {"code":200,"data":{"resumeNumber":"SHORT-RES",
                  "Profile":[{"currentCityTranslation":"上海"}],
                  "ProfessionalSkill":[{"proskillName":"Excel"}]}}
                """);
        CapturedJson validOneSection = new CapturedJson(
                "https://fe-api.zhaopin.com/c/i/resume/main",
                """
                {"code":200,"data":{"resumeNumber":"VALID-RES",
                  "WorkExperience":[{"companyName":"长风科技","jobTitle":"产品经理","startDate":"2021-01","endDate":"至今",
                    "workDesc":"主导 B 端核心交易中台从 0 到 1 建设，沉淀标准化需求评审与验收流程，支撑日均十万笔订单稳定运行。"}]}}
                """);
        var picked = ZhilianPlatformResumeProvider.pickBestResume(List.of(shortTwoSections, validOneSection));
        assertNotNull(picked, "短候选绝不可淘汰满足 30 字门槛的有效简历");
        assertTrue(picked.markdown().contains("长风科技"));

        // 2. 多份简历并存时，匿名正文绝不可混拼到另一份简历，仅纯附件（getFileList）共享
        CapturedJson anonBody = new CapturedJson(
                "https://fe-api.zhaopin.com/c/i/resume/extra",
                """
                {"code":200,"data":{"SelfEvaluate":[{"selfEvaContent":"这是无身份标识的匿名个人优势段落，多简历并存时绝不应被混拼进其他简历。"}]}}
                """);
        CapturedJson anonAttach = new CapturedJson(
                "https://cgate.zhaopin.com/resumeapi/parseMultiple/getFileList",
                """
                {"code":200,"data":{"fileList":[{"fileName":"标准附件简历.pdf"}]}}
                """);
        var isolated = ZhilianPlatformResumeProvider.pickBestResume(List.of(shortTwoSections, validOneSection, anonBody, anonAttach));
        assertNotNull(isolated);
        assertFalse(isolated.markdown().contains("匿名个人优势段落"), "多简历身份并存时不应混拼匿名正文");
        assertEquals(List.of("标准附件简历.pdf"), isolated.attachments(), "纯附件列表应正常共享合并");

        // 3. 显式失败内层响应（对象内层 code=500 或字符串 JSON code=500）必须严格拒绝
        assertNull(ZhilianPlatformResumeProvider.parseResumeJsonSnapshot("""
                {"code":200,"data":{"code":500,"WorkExperience":[{"companyName":"失败壳公司","jobTitle":"不该落库",
                  "workDesc":"内层 code=500 的失败壳绝不可被回退放行入库，测试长度足够超过三十个有效字符。"}]}}
                """));
        assertNull(ZhilianPlatformResumeProvider.parseResumeJsonSnapshot("""
                {"code":200,"data":"{\\"code\\":500,\\"WorkExperience\\":[{\\"companyName\\":\\"字符串失败壳\\",\\"jobTitle\\":\\"测试\\",\\"workDesc\\":\\"字符串内层失败壳绝不可放行入库，超过三十个有效字符。\\"}]}"}
                """));

        // 4. 应届生 userWorkYears=0 不得遮蔽 yearWorkingTranslation，且拦截 -1 / 101；起止全 0 不输出孤立（至今）
        var freshGrad = ZhilianPlatformResumeProvider.parseResumeJsonSnapshot("""
                {"code":200,"data":{"resumeNumber":"0","Business":{"resumeNumber":"FG-001"},
                  "Profile":[{"eduHighestLevelTranslation":"本科","userWorkYears":"0","yearWorkingTranslation":"应届生"}],
                  "WorkExperience":[{"companyName":"实习示例公司","jobTitle":"运营实习生","startDate":"0","endDate":"0",
                    "workDesc":"协助完成活动策划与数据复盘，累计整理十余份竞品分析与用户调研报告。"}]
                }}
                """);
        assertNotNull(freshGrad);
        assertTrue(freshGrad.markdown().contains("工作年限：应届生"), "userWorkYears=0 时应保留 yearWorkingTranslation 应届生");
        assertFalse(freshGrad.markdown().contains("（至今）"), "起止同为 0 不应输出孤立（至今）");
        assertEquals("", com.zeqi.worker.utils.PlatformWebReadUtils.formatResumePeriod("1970-01-01 00:00:00", "999999"));

        // 5. 纯附件且在线简历正文为空时，STATUS_EMPTY 仍应保留 getFileList 附件提示
        PlaywrightManager manager = mock(PlaywrightManager.class);
        Page page = mock(Page.class);
        AtomicReference<Consumer<Request>> listener = new AtomicReference<>();
        when(manager.isLoggedIn("zhilian")).thenReturn(true);
        when(page.url()).thenReturn("https://i.zhaopin.com/resume");
        when(page.locator(anyString())).thenReturn(mock(Locator.class));
        doAnswer(inv -> { listener.set(inv.getArgument(0)); return null; }).when(page).onRequestFinished(any());
        doThrow(new RuntimeException("fast-exit")).when(page).waitForTimeout(anyDouble());
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(inv -> {
            if (listener.get() != null) {
                listener.get().accept(mockFinishedRequest(
                        "https://cgate.zhaopin.com/resumeapi/parseMultiple/getFileList",
                        """
                        {"code":200,"data":{"fileList":[{"fileName":"仅附件简历.pdf"}]}}
                        """));
            }
            return null;
        });
        when(manager.<PlatformResumeModels.PlatformResumeFetchResult>callWithReadOnlyTab(eq("zhilian"), any()))
                .thenAnswer(inv -> inv.<Function<Page, PlatformResumeModels.PlatformResumeFetchResult>>getArgument(1).apply(page));

        var emptyWithAttach = new ZhilianPlatformResumeProvider(manager).fetchOnlineResume("zhilian");
        assertEquals(PlatformResumeModels.STATUS_EMPTY, emptyWithAttach.status());
        assertEquals(List.of("仅附件简历.pdf"), emptyWithAttach.detectedAttachments());
        assertTrue(emptyWithAttach.message().contains("1 份平台附件"));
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
