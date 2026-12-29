package com.zeqi.application.scoring.service;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.HardVetoRules;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobFeedbackEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobFeedbackMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class JobFeedbackServiceTest {

    @Test
    void recordFeedbackPopulatesJobMetadataDeduplicatesAndBackfillsSingleTrack() {
        List<JobFeedbackEntity> store = new ArrayList<>();
        AtomicLong seq = new AtomicLong(1);
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        when(mapper.selectList(any())).thenAnswer(inv -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?> query = inv.getArgument(0);
            assertTrue(query.getSqlSegment().contains("track_id"));
            Long trackId = query.getParamNameValuePairs().values().stream()
                    .filter(Long.class::isInstance).map(Long.class::cast).findFirst().orElse(null);
            return store.stream().filter(row -> Objects.equals(trackId, row.getTrackId())).toList();
        });
        when(mapper.insert(any(JobFeedbackEntity.class))).thenAnswer(inv -> {
            JobFeedbackEntity e = inv.getArgument(0);
            e.setId(seq.getAndIncrement());
            store.add(e);
            return 1;
        });
        when(mapper.updateById(any(JobFeedbackEntity.class))).thenReturn(1);

        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        CanonicalJob job = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(42L)
                .jobKey("boss:enc-42")
                .companyName("星海科技")
                .jobName("运营专员")
                .industry("互联网外包")
                .companyScale("100-499人")
                .salary("8-12K")
                .build();
        when(adapter.getJobById(42L)).thenReturn(job);

        CanonicalJob singleTrackJob = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(99L)
                .jobKey("boss:enc-99")
                .companyName("晨光数据")
                .jobName("运维工程师")
                .trackIdsJson("[12]")
                .build();
        when(adapter.getJobById(99L)).thenReturn(singleTrackJob);

        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.find(ScoringModels.PLATFORM_BOSS)).thenReturn(Optional.of(adapter));

        JobFeedbackService service = new JobFeedbackService(mapper, registry, null, null);

        JobFeedbackEntity first = service.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                .platform("boss")
                .jobId(42L)
                .actionType(JobFeedbackService.ACTION_IGNORE)
                .reasonCode(JobFeedbackService.REASON_OTHER)
                .build());

        assertNotNull(first);
        assertEquals("boss:enc-42", first.getJobKey());
        assertEquals("互联网外包", first.getIndustry());
        assertEquals("100-499人", first.getCompanyScale());
        assertEquals(10.0, first.getSalaryMedianK());
        assertEquals(1, store.size());

        // 用户在 10 分钟内点选了具体原因胶囊，应原地更新而非重复插入
        JobFeedbackEntity updated = service.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                .platform("boss")
                .jobId(42L)
                .actionType(JobFeedbackService.ACTION_IGNORE)
                .reasonCode(JobFeedbackService.REASON_SALARY_LOW)
                .reasonNote("低于 13K 底线")
                .build());

        assertEquals(first.getId(), updated.getId());
        assertEquals(JobFeedbackService.REASON_SALARY_LOW, updated.getReasonCode());
        assertEquals("低于 13K 底线", updated.getReasonNote());
        assertEquals(1, store.size());
        verify(mapper, times(1)).updateById(any(JobFeedbackEntity.class));

        var otherTrack = service.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                .platform("boss").jobId(42L).trackId(7L)
                .reasonCode(JobFeedbackService.REASON_LOCATION_BAD).build());
        assertNotEquals(first.getId(), otherTrack.getId());
        assertEquals(JobFeedbackService.REASON_SALARY_LOW, first.getReasonCode());
        assertNull(first.getTrackId());
        assertEquals(7L, otherTrack.getTrackId());

        // 在「全部方向」视图（trackId=null）忽略仅归属单一方向的岗位时，自动补全该 trackId
        var autoTracked = service.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                .platform("boss").jobId(99L)
                .reasonCode(JobFeedbackService.REASON_ROLE_MISMATCH).build());
        assertEquals(12L, autoTracked.getTrackId());

        // 严禁调用任何会修改岗位 updated_at 的写方法
        verify(adapter, never()).markDelivered(any());
        verify(adapter, never()).updateObservationStatus(any(), any());
    }

    @Test
    void insightsKeepsIndustryPortraitButNeverRecommendsIndustryAsExcludeKeyword() {
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        LocalDateTime now = LocalDateTime.now();
        List<JobFeedbackEntity> rows = List.of(
                row(1L, "boss", JobFeedbackService.ACTION_IGNORE, JobFeedbackService.REASON_SALARY_LOW, "计算机软件", "100-499人", 10.0, now),
                row(2L, "boss", JobFeedbackService.ACTION_IGNORE, JobFeedbackService.REASON_SALARY_LOW, "计算机软件", "100-499人", 11.0, now),
                row(3L, "boss", JobFeedbackService.ACTION_IGNORE, JobFeedbackService.REASON_SALARY_LOW, "软件/IT服务", "20-99人", 12.0, now),
                row(4L, "boss", JobFeedbackService.ACTION_BLACKLIST_COMPANY, JobFeedbackService.REASON_COMPANY_RISK, "软件外包", "100-499人", 15.0, now),
                row(5L, "boss", JobFeedbackService.ACTION_BLACKLIST_COMPANY, JobFeedbackService.REASON_COMPANY_RISK, "软件外包", "100-499人", 16.0, now)
        );
        when(mapper.selectList(any())).thenReturn(rows);

        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .hardFloorSalaryK(9)
                .excludeKeywords(List.of("电销"))
                .hardVetoRules(HardVetoRules.builder().vetoOutsource(false).build())
                .build();
        when(profileService.getOrCreateActiveProfile()).thenReturn(profile);

        JobFeedbackService service = new JobFeedbackService(mapper, null, profileService, null);
        JobFeedbackService.FeedbackInsightsDto insights = service.getInsights(30, null);

        assertEquals(5, insights.getTotalCount());
        assertEquals(3, insights.getIgnoreCount());
        assertEquals(2, insights.getBlacklistCount());
        assertEquals(2, insights.getReasonDistribution().size());
        assertFalse(insights.getTopIndustries().isEmpty(), "行业画像仍应保留用于只读展示");

        List<String> types = insights.getSuggestions().stream()
                .map(JobFeedbackService.TuningSuggestionDto::getActionType)
                .toList();
        assertEquals(2, insights.getSuggestions().size());
        assertTrue(types.contains(JobFeedbackService.SUGGEST_RAISE_HARD_FLOOR));
        assertTrue(types.contains(JobFeedbackService.SUGGEST_ENABLE_OUTSOURCE_VETO));
        assertFalse(types.contains(JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD),
                "绝不可再将行业名（如计算机软件/软件外包）作为一键排除关键词推荐");

        var floorSug = insights.getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_RAISE_HARD_FLOOR.equals(s.getActionType()))
                .findFirst().orElseThrow();
        assertEquals("13", floorSug.getSuggestedValue());
    }

    @Test
    void roleMismatchSuggestsContrastiveContentKeywordsAndProtectsCrossPlatformStarredJobs() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> zhilianJobs = new ArrayList<>();

        // 10 个智联「岗位方向或技能不符」有效拒岗：
        // - 6 个含「高压电工」（应被推荐）
        // - 6 个含「弱电」（但在 Boss 被收藏，跨平台正向保护必须拦住）
        // - 6 个含「无需出差」（否定语义，真实排雷匹配器必须过滤掉「出差」）
        // - 全部都含用户目标词「运维」与行业「计算机软件」（必须受白名单保护）
        for (int i = 1; i <= 10; i++) {
            String key = "zhilian:neg-" + i;
            JobFeedbackEntity fb = row((long) i, "zhilian", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "计算机软件", "100-499人", 9.0, now);
            fb.setJobKey(key);
            fb.setTrackId(1L);
            feedbacks.add(fb);

            String jd = i <= 6
                    ? "负责机房巡检与运维，需持有高压电工证，熟悉弱电布线施工，固定地点无需出差。"
                    : "负责网络运维与Linux系统维护，熟悉监控告警。";
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id((long) i)
                    .jobKey(key)
                    .companyName("智联示例公司" + i)
                    .jobName("运维工程师")
                    .industry("计算机软件")
                    .jobDescription(jd)
                    .jobLabels(i <= 6 ? "[\"高压电工\",\"弱电\"]" : "[\"Linux\"]")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .trackIdsJson("[1]")
                    .lastSeenAt(now.minusDays(2))
                    .build());
        }

        // 1 个曾经拒绝但已恢复推荐的岗位，不应计入有效负样本
        JobFeedbackEntity restoredFb = row(11L, "zhilian", JobFeedbackService.ACTION_IGNORE,
                JobFeedbackService.REASON_ROLE_MISMATCH, "计算机软件", "100-499人", 9.0, now);
        restoredFb.setJobKey("zhilian:restored");
        restoredFb.setTrackId(1L);
        feedbacks.add(restoredFb);
        zhilianJobs.add(CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .id(11L)
                .jobKey("zhilian:restored")
                .companyName("恢复公司")
                .jobName("运维工程师")
                .jobDescription("含强电运维")
                .userIgnored(0)
                .observationStatus("ACTIVE")
                .trackIdsJson("[1]")
                .lastSeenAt(now.minusDays(1))
                .build());

        // 12 个同方向近期在招背景岗位（>= 10 门槛），仅 1 个提到高压电工（bgRate = 1/12 = 8.3% <= 20%，negRate = 60% >= 2x）
        for (int i = 1; i <= 12; i++) {
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id(100L + i)
                    .jobKey("zhilian:bg-" + i)
                    .companyName("在招公司" + i)
                    .jobName(i == 1 ? "IDC机房值守工程师" : "Linux系统运维工程师")
                    .industry("计算机软件")
                    .jobDescription(i == 1 ? "机房巡检与高压电工维护" : "负责Linux与数据库日常运维与监控告警")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .deliveryStatus("未投递")
                    .trackIdsJson("[1]")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }

        // Boss 平台存在 1 个用户收藏的「弱电」岗位 -> 跨平台正向保护必须阻止推荐「弱电」！
        CanonicalJob starredBossJob = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(201L)
                .jobKey("boss:fav-1")
                .companyName("心仪科技")
                .jobName("弱电系统运维工程师")
                .industry("计算机软件")
                .jobDescription("负责弱电及网络系统运维，双休福利好。")
                .userIgnored(0)
                .observationStatus("ACTIVE")
                .trackIdsJson("[1]")
                .lastSeenAt(now.minusDays(1))
                .build();

        PlatformJobAdapter zhilianAdapter = mock(PlatformJobAdapter.class);
        when(zhilianAdapter.platform()).thenReturn(ScoringModels.PLATFORM_ZHILIAN);
        when(zhilianAdapter.listAllJobs()).thenReturn(zhilianJobs);

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.listAllJobs()).thenReturn(List.of(starredBossJob));

        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.listAllAdapters()).thenReturn(List.of(zhilianAdapter, bossAdapter));
        when(registry.find(ScoringModels.PLATFORM_ZHILIAN)).thenReturn(Optional.of(zhilianAdapter));
        when(registry.find(ScoringModels.PLATFORM_BOSS)).thenReturn(Optional.of(bossAdapter));

        StarredJobService starredJobService = mock(StarredJobService.class);
        when(starredJobService.loadStarredTimeMap(ScoringModels.PLATFORM_BOSS))
                .thenReturn(Map.of("boss:fav-1", now.minusDays(1)));
        when(starredJobService.loadStarredTimeMap(ScoringModels.PLATFORM_ZHILIAN))
                .thenReturn(Map.of());

        when(mapper.selectList(any())).thenReturn(feedbacks);

        JobTrackEntity track1 = new JobTrackEntity();
        track1.setId(1L);
        track1.setPlatformsJson("[\"boss\",\"zhilian\"]");

        JobTrackService trackService = mock(JobTrackService.class);
        when(trackService.listTrackEntities()).thenReturn(List.of(track1));
        when(trackService.getProfileForTrack(1L)).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .coreSkills(List.of("Linux"))
                .excludeKeywords(List.of())
                .hardVetoRules(new HardVetoRules())
                .build());

        JobFeedbackService service = new JobFeedbackService(mapper, registry, null, trackService);
        service.setProtectionServicesForTesting(starredJobService, null);

        JobFeedbackService.FeedbackInsightsDto insights = service.getInsights(30, 1L);
        List<JobFeedbackService.TuningSuggestionDto> kwSugs = insights.getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType()))
                .toList();

        assertFalse(kwSugs.isEmpty(), "应基于拒岗内容给出可解释特征排雷词建议");
        List<String> suggestedTerms = kwSugs.stream().map(JobFeedbackService.TuningSuggestionDto::getSuggestedValue).toList();
        assertTrue(suggestedTerms.contains("高压电工"), "高压电工满足三样本对比且零误伤正向样本，应被推荐: " + suggestedTerms);
        assertFalse(suggestedTerms.contains("弱电"), "弱电命中了 Boss 平台已收藏岗位，跨平台保护必须禁止推荐");
        assertFalse(suggestedTerms.contains("出差"), "无需出差属于否定语义，严禁推荐「出差」");
        assertFalse(suggestedTerms.contains("计算机软件"), "行业名不得被推荐为排雷词");
        assertFalse(suggestedTerms.contains("运维"), "用户目标岗位子词不得被推荐为排雷词");

        JobFeedbackService.TuningSuggestionDto hv = kwSugs.stream()
                .filter(s -> "高压电工".equals(s.getSuggestedValue()))
                .findFirst().orElseThrow();
        assertTrue(hv.getDetail().contains("1 个会受影响"), "文案应内联展示受影响在招岗位数: " + hv.getDetail());
        assertTrue(hv.getDetail().contains("IDC机房值守工程师"), "文案应展示示例受影响岗位名: " + hv.getDetail());
        assertTrue(hv.getDetail().contains("已收藏及已投递岗位均未命中"), "文案应确认正向保护零误伤: " + hv.getDetail());
    }

    @Test
    void roleMismatchSkipsExcludeKeywordSuggestionsWhenBackgroundPoolBelowTen() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> jobs = new ArrayList<>();

        for (int i = 1; i <= 9; i++) {
            String key = "boss:neg-" + i;
            JobFeedbackEntity fb = row((long) i, "boss", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "计算机软件", "100-499人", 10.0, now);
            fb.setJobKey(key);
            feedbacks.add(fb);
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("弱电实施")
                    .jobDescription("需要高压电工证")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        // 仅 5 个在招背景样本（< 10），不满足对照样本门槛
        for (int i = 1; i <= 5; i++) {
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(100L + i)
                    .jobKey("boss:bg-" + i)
                    .jobName("Java工程师")
                    .jobDescription("后端开发")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.listAllJobs()).thenReturn(jobs);
        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.listAllAdapters()).thenReturn(List.of(bossAdapter));
        when(mapper.selectList(any())).thenReturn(feedbacks);

        JobFeedbackService service = new JobFeedbackService(mapper, registry, null, null);
        JobFeedbackService.FeedbackInsightsDto insights = service.getInsights(30, null);
        assertTrue(insights.getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "背景有效岗位不足 10 个时，不得生成一键排雷建议");
    }

    @Test
    void multiTrackWorkspaceIsolatesQueriesAndEmitsGentleThresholdInfoTip() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> rows = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            JobFeedbackEntity fb = row((long) i, "boss", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_THRESHOLD_MISMATCH, "计算机软件", "100-499人", 12.0, now);
            fb.setTrackId(2L);
            rows.add(fb);
        }
        when(mapper.selectList(any())).thenAnswer(inv -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?> query = inv.getArgument(0);
            String sql = query.getSqlSegment();
            assertTrue(sql.contains("track_id"), "多方向下必须按 track_id 过滤");
            assertFalse(sql.toUpperCase(Locale.ROOT).contains("IS NULL"),
                    "多方向工作区查询指定方向时严禁把 track_id IS NULL 的全局反馈混入");
            return rows;
        });

        JobTrackEntity t1 = new JobTrackEntity();
        t1.setId(1L);
        JobTrackEntity t2 = new JobTrackEntity();
        t2.setId(2L);
        JobTrackService trackService = mock(JobTrackService.class);
        when(trackService.listTrackEntities()).thenReturn(List.of(t1, t2));
        when(trackService.getProfileForTrack(2L)).thenReturn(PreferenceProfileDto.builder()
                .hardVetoRules(new HardVetoRules()).build());

        JobFeedbackService service = new JobFeedbackService(mapper, null, null, trackService);
        JobFeedbackService.FeedbackInsightsDto insights = service.getInsights(30, 2L);

        assertEquals(1, insights.getSuggestions().size());
        var sug = insights.getSuggestions().get(0);
        assertEquals(JobFeedbackService.SUGGEST_INFO, sug.getActionType(),
                "学历/经验门槛不符仅给出温和核对提醒，不得直接一键开启严格学历硬红线");
        assertEquals("review-threshold-mismatch", sug.getId());
    }

    @Test
    void roleMismatchFailClosedWhenAnyProtectionDataReadThrows() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> zhilianJobs = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            String key = "zhilian:fc-neg-" + i;
            JobFeedbackEntity fb = row((long) i, "zhilian", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "计算机软件", "100-499人", 9.0, now);
            fb.setJobKey(key);
            feedbacks.add(fb);
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("运维工程师")
                    .jobDescription("需持有高压电工证")
                    .jobLabels("[\"高压电工\"]")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        for (int i = 1; i <= 12; i++) {
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id(100L + i)
                    .jobKey("zhilian:fc-bg-" + i)
                    .jobName("Linux运维工程师")
                    .jobDescription("负责服务器维护")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        when(mapper.selectList(any())).thenReturn(feedbacks);

        PlatformJobAdapter zhilianAdapter = mock(PlatformJobAdapter.class);
        when(zhilianAdapter.platform()).thenReturn(ScoringModels.PLATFORM_ZHILIAN);
        when(zhilianAdapter.listAllJobs()).thenReturn(zhilianJobs);

        // 1. 另一相关平台岗位读取抛异常 -> 必须停止生成排雷词，严禁宣称零误伤
        PlatformJobAdapter brokenBossAdapter = mock(PlatformJobAdapter.class);
        when(brokenBossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(brokenBossAdapter.listAllJobs()).thenThrow(new RuntimeException("sqlite busy"));
        PlatformJobAdapterRegistry registry1 = mock(PlatformJobAdapterRegistry.class);
        when(registry1.listAllAdapters()).thenReturn(List.of(zhilianAdapter, brokenBossAdapter));
        JobFeedbackService svc1 = new JobFeedbackService(mapper, registry1, null, null);
        assertTrue(svc1.getInsights(30, null).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "任一平台岗位表读取异常时必须停出排雷词建议");

        // 2. 收藏保护服务读取抛异常 -> 必须停止生成排雷词
        PlatformJobAdapterRegistry registry2 = mock(PlatformJobAdapterRegistry.class);
        when(registry2.listAllAdapters()).thenReturn(List.of(zhilianAdapter));
        JobFeedbackService svc2 = new JobFeedbackService(mapper, registry2, null, null);
        StarredJobService brokenStars = mock(StarredJobService.class);
        when(brokenStars.loadStarredTimeMap(anyString())).thenThrow(new RuntimeException("star db err"));
        org.springframework.test.util.ReflectionTestUtils.setField(svc2, "starredJobService", brokenStars);
        assertTrue(svc2.getInsights(30, null).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "收藏保护数据读取异常时必须停出排雷词建议");

        // 3. 投后跟进保护表读取抛异常 -> 必须停止生成排雷词
        JobFeedbackService svc3 = new JobFeedbackService(mapper, registry2, null, null);
        com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper brokenTracker =
                mock(com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper.class);
        when(brokenTracker.selectList(any())).thenThrow(new RuntimeException("tracker err"));
        org.springframework.test.util.ReflectionTestUtils.setField(svc3, "applicationTrackerMapper", brokenTracker);
        assertTrue(svc3.getInsights(30, null).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "投后保护数据读取异常时必须停出排雷词建议");
    }

    @Test
    void roleMismatchSplitsCompoundJobLabelsAndRespectsFullLifecycleInBackgroundPool() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> bossJobs = new ArrayList<>();

        // 10 条负样本带粘连复合标签 ["Linux、高压电工", "弱电、机房值守"]：
        // - Linux 在用户核心技能白名单；弱电命中收藏岗；
        // - 必须先拆分再逐词核验，绝不可直接把复合标签整体或受保护子词推荐出来。
        for (int i = 1; i <= 10; i++) {
            String key = "boss:sp-neg-" + i;
            JobFeedbackEntity fb = row((long) i, "boss", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "计算机软件", "100-499人", 10.0, now);
            fb.setJobKey(key);
            feedbacks.add(fb);
            bossJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("运维工程师")
                    .jobDescription("负责机房维护")
                    .jobLabels(i <= 6 ? "[\"Linux、高压电工\",\"弱电、机房值守\"]" : "[\"Linux\"]")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        // 收藏岗包含「弱电」，应挡住拆分后的「弱电」
        bossJobs.add(CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(50L)
                .jobKey("boss:sp-fav")
                .jobName("弱电系统工程师")
                .jobDescription("负责弱电项目")
                .isPlatformFavorite(1)
                .userIgnored(0)
                .observationStatus("ACTIVE")
                .lastSeenAt(now.minusDays(1))
                .build());

        // 先放 8 条真正在招背景岗 + 4 条非在招生命周期岗（CLOSED_CONFIRMED / STALE_ARCHIVED / UNSEEN_RECENTLY / user_archived=2）
        // 若生命周期过滤正确，仅剩 8 < 10，不得生成建议！
        for (int i = 1; i <= 8; i++) {
            bossJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(100L + i)
                    .jobKey("boss:sp-bg-" + i)
                    .jobName("Linux系统运维")
                    .jobDescription("负责Linux维护与自动化部署")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        bossJobs.add(CanonicalJob.builder().platform(ScoringModels.PLATFORM_BOSS).id(201L).jobKey("boss:lc-1")
                .jobName("停招岗").jobDescription("后端").userIgnored(0).observationStatus("CLOSED_CONFIRMED")
                .lastSeenAt(now.minusDays(1)).build());
        bossJobs.add(CanonicalJob.builder().platform(ScoringModels.PLATFORM_BOSS).id(202L).jobKey("boss:lc-2")
                .jobName("沉降归档岗").jobDescription("后端").userIgnored(0).observationStatus("STALE_ARCHIVED")
                .lastSeenAt(now.minusDays(1)).build());
        bossJobs.add(CanonicalJob.builder().platform(ScoringModels.PLATFORM_BOSS).id(203L).jobKey("boss:lc-3")
                .jobName("近期未见岗").jobDescription("后端").userIgnored(0).observationStatus("UNSEEN_RECENTLY")
                .lastSeenAt(now.minusDays(1)).build());
        bossJobs.add(CanonicalJob.builder().platform(ScoringModels.PLATFORM_BOSS).id(204L).jobKey("boss:lc-4")
                .jobName("软收起岗").jobDescription("后端").userIgnored(0).userArchived(2).observationStatus("ACTIVE")
                .lastSeenAt(now.minusDays(1)).build());

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.listAllJobs()).thenAnswer(inv -> bossJobs);
        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.listAllAdapters()).thenReturn(List.of(bossAdapter));
        when(mapper.selectList(any())).thenReturn(feedbacks);

        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        when(profileService.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .coreSkills(List.of("Linux"))
                .unseenWarnDays(7)
                .hardVetoRules(new HardVetoRules())
                .build());

        JobFeedbackService service = new JobFeedbackService(mapper, registry, profileService, null);
        assertTrue(service.getInsights(30, null).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "CLOSED_CONFIRMED/STALE_ARCHIVED/UNSEEN_RECENTLY/user_archived=2 均不得计入在招背景样本");

        // 补足至 10 条真正在招背景岗后，应推荐拆分后的安全词（如「高压电工」/「机房值守」），且绝不推荐复合原串、「Linux」或「弱电」
        for (int i = 9; i <= 11; i++) {
            bossJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(100L + i)
                    .jobKey("boss:sp-bg-" + i)
                    .jobName("Linux系统运维")
                    .jobDescription("负责Linux维护与自动化部署")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        List<String> suggested = service.getInsights(30, null).getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType()))
                .map(JobFeedbackService.TuningSuggestionDto::getSuggestedValue)
                .toList();
        assertFalse(suggested.isEmpty(), "补足有效在招背景样本后应推荐拆分后的安全排雷词");
        assertTrue(suggested.contains("高压电工") || suggested.contains("机房值守"), "实际推荐: " + suggested);
        assertFalse(suggested.stream().anyMatch(s -> s.contains("、")), "绝不可推荐未拆分的粘连复合标签: " + suggested);
        assertFalse(suggested.contains("Linux"), "拆分后命白名单核心技能的子词不得推荐");
        assertFalse(suggested.contains("弱电"), "拆分后命中收藏正向样本的子词不得推荐");
    }

    @Test
    void roleMismatchBlocksOnProfileFailureOrMissingAdapterAndMultiTrackWithoutTrackIdEmitsNoSuggestions() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> zhilianJobs = new ArrayList<>();

        // 8 条拒岗均含「夜班」，同时 12 条在招背景不含「夜班」
        for (int i = 1; i <= 8; i++) {
            String key = "zhilian:p1-neg-" + i;
            JobFeedbackEntity fb = row((long) i, "zhilian", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "物流", "100-499人", 8.0, now);
            fb.setJobKey(key);
            fb.setTrackId(i <= 4 ? 1L : 2L);
            feedbacks.add(fb);
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("夜班调度员")
                    .jobDescription("需要夜班轮班")
                    .jobLabels("[\"夜班\"]")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .trackIdsJson(i <= 4 ? "[1]" : "[2]")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        for (int i = 1; i <= 12; i++) {
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id(100L + i)
                    .jobKey("zhilian:p1-bg-" + i)
                    .jobName("白班运营专员")
                    .jobDescription("日常白班运营")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .trackIdsJson("[1,2]")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        when(mapper.selectList(any())).thenReturn(feedbacks);

        PlatformJobAdapter zhilianAdapter = mock(PlatformJobAdapter.class);
        when(zhilianAdapter.platform()).thenReturn(ScoringModels.PLATFORM_ZHILIAN);
        when(zhilianAdapter.listAllJobs()).thenReturn(zhilianJobs);

        // 1. 偏好档案读取异常 -> 必须停止生成排雷词，绝不能把用户目标词「夜班」错误推荐成排雷词
        PlatformJobAdapterRegistry regSingle = mock(PlatformJobAdapterRegistry.class);
        when(regSingle.listAllAdapters()).thenReturn(List.of(zhilianAdapter));
        when(regSingle.find(ScoringModels.PLATFORM_ZHILIAN)).thenReturn(Optional.of(zhilianAdapter));
        PreferenceProfileService brokenProfileSvc = mock(PreferenceProfileService.class);
        when(brokenProfileSvc.getOrCreateActiveProfile()).thenThrow(new RuntimeException("profile db err"));
        JobFeedbackService svcProfileErr = new JobFeedbackService(mapper, regSingle, brokenProfileSvc, null);
        assertTrue(svcProfileErr.getInsights(30, null).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "偏好档案读取异常时必须停出排雷词建议");

        // 2. 当前方向配置了 boss+zhilian，但 boss 适配器缺失 -> 必须停止生成排雷词建议
        JobTrackEntity trackWithTwoPlatforms = new JobTrackEntity();
        trackWithTwoPlatforms.setId(1L);
        trackWithTwoPlatforms.setPlatformsJson("[\"boss\",\"zhilian\"]");
        JobTrackService trackSvcMissingAdapter = mock(JobTrackService.class);
        when(trackSvcMissingAdapter.listTrackEntities()).thenReturn(List.of(trackWithTwoPlatforms));
        when(trackSvcMissingAdapter.getProfileForTrack(1L)).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运营专员"))
                .hardVetoRules(new HardVetoRules())
                .build());
        PlatformJobAdapterRegistry regMissingBoss = mock(PlatformJobAdapterRegistry.class);
        when(regMissingBoss.listAllAdapters()).thenReturn(List.of(zhilianAdapter));
        when(regMissingBoss.find(ScoringModels.PLATFORM_ZHILIAN)).thenReturn(Optional.of(zhilianAdapter));
        when(regMissingBoss.find(ScoringModels.PLATFORM_BOSS)).thenReturn(Optional.empty());
        JobFeedbackService svcMissingAdapter = new JobFeedbackService(mapper, regMissingBoss, null, trackSvcMissingAdapter);
        assertTrue(svcMissingAdapter.getInsights(30, 1L).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "当前方向必要平台适配器缺失时必须停出排雷词建议");

        // 3. 多方向环境下未传 trackId（A 方向 4 条 + B 方向 4 条混合凑够 8 条）-> 只保留统计画像，不生成可执行调优建议
        JobTrackEntity trackA = new JobTrackEntity();
        trackA.setId(1L);
        trackA.setPlatformsJson("[\"zhilian\"]");
        JobTrackEntity trackB = new JobTrackEntity();
        trackB.setId(2L);
        trackB.setPlatformsJson("[\"zhilian\"]");
        JobTrackService multiTrackSvc = mock(JobTrackService.class);
        when(multiTrackSvc.listTrackEntities()).thenReturn(List.of(trackA, trackB));
        PreferenceProfileService okProfileSvc = mock(PreferenceProfileService.class);
        when(okProfileSvc.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运营专员"))
                .hardVetoRules(new HardVetoRules())
                .build());
        JobFeedbackService svcMultiGlobal = new JobFeedbackService(mapper, regSingle, okProfileSvc, multiTrackSvc);
        JobFeedbackService.FeedbackInsightsDto globalInsights = svcMultiGlobal.getInsights(30, null);
        assertEquals(8, globalInsights.getTotalCount(), "全局汇总视图仍应展示完整只读统计计数");
        assertFalse(globalInsights.getReasonDistribution().isEmpty(), "全局汇总视图仍应展示原因分布画像");
        assertTrue(globalInsights.getSuggestions().isEmpty(),
                "多方向工作区未指定 trackId 时严禁把多方向拒岗混合生成可执行调优建议");
    }

    @Test
    void roleMismatchSuggestionsExcludeTermsAlreadyCoveredByGlobalBlacklist() {
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        LocalDateTime now = LocalDateTime.now();

        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> jobs = new ArrayList<>();
        // 前 10 条负样本同时包含 NPU、DPU硬盘 与共现泛词「时钟」——已被全局正文黑名单 NPU/DPU 覆盖，不应再顶出共现泛词「时钟」
        for (int i = 1; i <= 10; i++) {
            feedbacks.add(row((long) i, "boss", "IGNORE", "ROLE_MISMATCH", "IT", "500-999人", 18.0, now.minusDays(1)));
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey("boss:k" + i)
                    .jobName("服务器运维工程师")
                    .jobLabels("[\"NPU\",\"DPU硬盘\",\"时钟\"]")
                    .jobDescription("需要熟悉 NPU 推理集群与 DPU硬盘 维护，涉及时钟同步")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        // 另 10 条未被黑名单覆盖的负样本包含「驻场」——仍应正常被挖掘并建议加入扣分提醒词
        for (int i = 11; i <= 20; i++) {
            feedbacks.add(row((long) i, "boss", "IGNORE", "ROLE_MISMATCH", "IT", "500-999人", 18.0, now.minusDays(1)));
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey("boss:k" + i)
                    .jobName("实施运维工程师")
                    .jobLabels("[\"驻场\"]")
                    .jobDescription("长期客户现场驻场实施与维护")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        for (int i = 21; i <= 35; i++) {
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey("boss:k" + i)
                    .jobName("Linux 运维工程师")
                    .jobLabels("[\"Linux\",\"自动化运维\"]")
                    .jobDescription("负责公司内部服务器日常运维与监控")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        when(mapper.selectList(any())).thenReturn(feedbacks);

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.listAllJobs()).thenReturn(jobs);

        PlatformJobAdapterRegistry reg = mock(PlatformJobAdapterRegistry.class);
        when(reg.listAllAdapters()).thenReturn(List.of(bossAdapter));
        when(reg.find(ScoringModels.PLATFORM_BOSS)).thenReturn(Optional.of(bossAdapter));

        PreferenceProfileService profileSvc = mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .coreSkills(List.of("Linux"))
                .excludeKeywords(List.of())
                .hardVetoRules(new HardVetoRules())
                .build());

        com.zeqi.application.service.BossService bossService = mock(com.zeqi.application.service.BossService.class);
        when(bossService.getBlacklistVersion()).thenReturn(2L);
        when(bossService.loadLiveBlacklistSnapshot()).thenReturn(new com.zeqi.application.service.BossService.BlacklistSnapshot(
                Set.of("无关公司黑名单"), Set.of(), Set.of("NPU", "DPU"), Set.of(), 2L
        ));

        JobFeedbackService svc = new JobFeedbackService(mapper, reg, profileSvc, null);
        svc.setBossServiceForTesting(bossService);

        JobFeedbackService.FeedbackInsightsDto insights = svc.getInsights(30, null);
        List<JobFeedbackService.TuningSuggestionDto> excludeSugs = insights.getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType()))
                .toList();
        List<String> suggestedValues = excludeSugs.stream()
                .map(JobFeedbackService.TuningSuggestionDto::getSuggestedValue)
                .toList();

        assertFalse(suggestedValues.contains("NPU"), "NPU 已在全局黑名单中，不应重复推荐");
        assertFalse(suggestedValues.contains("DPU硬盘"), "DPU 已在全局黑名单中且覆盖 DPU硬盘，不应重复推荐");
        assertFalse(suggestedValues.contains("时钟"), "仅在已被 NPU/DPU 覆盖的负样本中出现的共现词不应再顶上推荐");
        assertTrue(suggestedValues.contains("驻场"), "未被现有规则覆盖的负样本中的高频特征仍应正常推荐");
        JobFeedbackService.TuningSuggestionDto onsite = excludeSugs.stream()
                .filter(s -> "驻场".equals(s.getSuggestedValue()))
                .findFirst().orElseThrow();
        assertEquals("加入扣分提醒词", onsite.getActionLabel());
        assertEquals("考虑将「驻场」加入扣分提醒词", onsite.getTitle());
    }

    @Test
    void roleMismatchEnforcesUncoveredBackgroundBaselineAndScopesContentBlacklistToJobFields() {
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        LocalDateTime now = LocalDateTime.now();

        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> jobs = new ArrayList<>();
        // 10 条负样本：公司名与行业包含全局正文黑名单「通信」，但职位/标签/JD 仅含「驻场」不含「通信」-> 不得被正文黑名单误剔除
        for (int i = 1; i <= 10; i++) {
            feedbacks.add(row((long) i, "boss", "IGNORE", "ROLE_MISMATCH", "通信/网络设备", "500-999人", 18.0, now.minusDays(1)));
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey("boss:k" + i)
                    .companyName("某通信科技有限公司")
                    .industry("通信/网络设备")
                    .jobName("实施工程师")
                    .jobLabels("[\"驻场\",\"值班\"]")
                    .jobDescription("长期客户现场驻场并轮流值班")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        // 35 条已被全局正文黑名单「NPU」覆盖的在招岗 + 15 条未覆盖在招岗（其中 9 条含「值班」=60%，0 条含「驻场」=0%）
        // 若分母误用未过滤的 50 条，值班会被错算成 9/50=18% <= 20% 从而击穿误伤上限；分母对齐为 15 条时 9/15=60% 必须被拦截！
        for (int i = 11; i <= 45; i++) {
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey("boss:k" + i)
                    .companyName("算力公司")
                    .jobName("NPU 运维工程师")
                    .jobDescription("负责 NPU 集群运维")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        for (int i = 46; i <= 60; i++) {
            boolean hasShift = i <= 54; // 9/15 = 60%
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey("boss:k" + i)
                    .companyName("正常互联网公司")
                    .jobName("Linux 运维工程师")
                    .jobLabels(hasShift ? "[\"Linux\",\"值班\"]" : "[\"Linux\"]")
                    .jobDescription(hasShift ? "负责日常运维与值班响应" : "负责日常自动化运维")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        when(mapper.selectList(any())).thenReturn(feedbacks);

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.listAllJobs()).thenReturn(jobs);
        PlatformJobAdapterRegistry reg = mock(PlatformJobAdapterRegistry.class);
        when(reg.listAllAdapters()).thenReturn(List.of(bossAdapter));
        when(reg.find(ScoringModels.PLATFORM_BOSS)).thenReturn(Optional.of(bossAdapter));

        PreferenceProfileService profileSvc = mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .coreSkills(List.of("Linux"))
                .excludeKeywords(List.of())
                .hardVetoRules(new HardVetoRules())
                .build());

        com.zeqi.application.service.BossService bossService = mock(com.zeqi.application.service.BossService.class);
        when(bossService.getBlacklistVersion()).thenReturn(3L);
        when(bossService.loadLiveBlacklistSnapshot()).thenReturn(new com.zeqi.application.service.BossService.BlacklistSnapshot(
                Set.of(), Set.of(), Set.of("NPU", "通信"), Set.of(), 3L
        ));

        JobFeedbackService svc = new JobFeedbackService(mapper, reg, profileSvc, null);
        svc.setBossServiceForTesting(bossService);

        List<String> suggested = svc.getInsights(30, null).getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType()))
                .map(JobFeedbackService.TuningSuggestionDto::getSuggestedValue)
                .toList();
        assertTrue(suggested.contains("驻场"),
                "全局正文黑名单「通信」仅出现在公司名/行业时不得误剔除未拦截负样本: " + suggested);
        assertFalse(suggested.contains("值班"),
                "bgRate 分母必须使用过滤后的 15 条未覆盖在招样本（9/15=60% > 20%），严禁击穿误伤红线: " + suggested);

        // 当过滤后剩余未覆盖在招样本不足 10 条（这里把 15 条也覆盖掉，仅剩 0 条）时必须停止生成建议
        when(bossService.loadLiveBlacklistSnapshot()).thenReturn(new com.zeqi.application.service.BossService.BlacklistSnapshot(
                Set.of(), Set.of(), Set.of("NPU", "通信", "运维"), Set.of(), 4L
        ));
        List<String> belowFloor = svc.getInsights(30, null).getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType()))
                .map(JobFeedbackService.TuningSuggestionDto::getSuggestedValue)
                .toList();
        assertTrue(belowFloor.isEmpty(), "未覆盖在招背景样本不足 MIN_BACKGROUND_JOBS 时不得生成建议: " + belowFloor);
    }

    @Test
    void unspecifiedFeedbackBatchUpgradesWithoutDowngradeAndRevokesOnUndo() {
        List<JobFeedbackEntity> store = new ArrayList<>();
        AtomicLong seq = new AtomicLong(1);
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        when(mapper.selectList(any())).thenAnswer(inv -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?> query = inv.getArgument(0);
            query.getSqlSegment();
            Map<String, Object> params = query.getParamNameValuePairs();
            String jobKey = params.values().stream()
                    .filter(String.class::isInstance).map(String.class::cast)
                    .filter(s -> s.contains(":")).findFirst().orElse(null);
            Long trackId = params.values().stream()
                    .filter(Long.class::isInstance).map(Long.class::cast).findFirst().orElse(null);
            return store.stream()
                    .filter(row -> (jobKey == null || jobKey.equals(row.getJobKey()))
                            && Objects.equals(trackId, row.getTrackId()))
                    .toList();
        });
        when(mapper.insert(any(JobFeedbackEntity.class))).thenAnswer(inv -> {
            JobFeedbackEntity e = inv.getArgument(0);
            e.setId(seq.getAndIncrement());
            store.add(e);
            return 1;
        });
        when(mapper.updateById(any(JobFeedbackEntity.class))).thenReturn(1);
        when(mapper.delete(any())).thenAnswer(inv -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?> query = inv.getArgument(0);
            query.getSqlSegment();
            Collection<Object> vals = query.getParamNameValuePairs().values();
            int before = store.size();
            store.removeIf(row -> JobFeedbackService.ACTION_IGNORE.equals(row.getActionType())
                    && (vals.contains(row.getSourceRowId()) || vals.contains(row.getJobKey())));
            return before - store.size();
        });

        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        when(adapter.getJobById(10L)).thenReturn(CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN).id(10L).jobKey("zhilian:j10").jobName("运维A").build());
        when(adapter.getJobById(11L)).thenReturn(CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN).id(11L).jobKey("zhilian:j11").jobName("运维B").build());
        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.find(ScoringModels.PLATFORM_ZHILIAN)).thenReturn(Optional.of(adapter));

        JobFeedbackService service = new JobFeedbackService(mapper, registry, null, null);

        // 1. 批量自动记入 UNSPECIFIED
        int recorded = service.recordFeedbackBatch(JobFeedbackService.BatchFeedbackRecordRequest.builder()
                .platform("zhilian")
                .jobIds(List.of(10L, 11L, 10L))
                .trackId(3L)
                .actionType(JobFeedbackService.ACTION_IGNORE)
                .reasonCode(JobFeedbackService.REASON_UNSPECIFIED)
                .build());
        assertEquals(2, recorded);
        assertEquals(2, store.size());
        assertTrue(store.stream().allMatch(r -> JobFeedbackService.REASON_UNSPECIFIED.equals(r.getReasonCode())));
        assertTrue(store.stream().allMatch(r -> Long.valueOf(3L).equals(r.getTrackId())));

        // 2. 10 分钟内补选明确原因 -> 原地升级，不新增重复行
        int upgraded = service.recordFeedbackBatch(JobFeedbackService.BatchFeedbackRecordRequest.builder()
                .platform("zhilian")
                .jobIds(List.of(10L, 11L))
                .trackId(3L)
                .actionType(JobFeedbackService.ACTION_IGNORE)
                .reasonCode(JobFeedbackService.REASON_ROLE_MISMATCH)
                .build());
        assertEquals(2, upgraded);
        assertEquals(2, store.size());
        assertTrue(store.stream().allMatch(r -> JobFeedbackService.REASON_ROLE_MISMATCH.equals(r.getReasonCode())));

        // 3. 再次收到自动 UNSPECIFIED 不得把已选好的明确原因降级回 UNSPECIFIED
        service.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                .platform("zhilian").jobId(10L).trackId(3L)
                .actionType(JobFeedbackService.ACTION_IGNORE)
                .reasonCode(JobFeedbackService.REASON_UNSPECIFIED)
                .build());
        assertEquals(JobFeedbackService.REASON_ROLE_MISMATCH, store.get(0).getReasonCode());

        // 4. 撤销忽略 -> 清理近期忽略反馈
        int revoked = service.revokeRecentIgnoreFeedback("zhilian", List.of(10L, 11L), LocalDateTime.now().minusMinutes(15));
        assertEquals(2, revoked);
        assertTrue(store.isEmpty());
    }

    @Test
    void unspecifiedIgnoresExcludeFromReasonSharesButFeedKeywordSuggestionsWithHonestCopy() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> jobs = new ArrayList<>();

        // 2 条明确「薪资偏低」
        for (int i = 1; i <= 2; i++) {
            feedbacks.add(row((long) i, "zhilian", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_SALARY_LOW, "计算机软件", "100-499人", 8.0, now));
        }
        // 8 条未标原因（UNSPECIFIED）的批量忽略，含「高压电工」与「弱电」
        for (int i = 3; i <= 10; i++) {
            String key = "zhilian:k" + i;
            JobFeedbackEntity fb = row((long) i, "zhilian", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_UNSPECIFIED, "计算机软件", "100-499人", 12.0, now);
            fb.setJobKey(key);
            feedbacks.add(fb);
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("运维工程师")
                    .jobLabels(i <= 8 ? "[\"高压电工\",\"弱电\"]" : "[\"Linux\"]")
                    .jobDescription(i <= 8 ? "需要高压电工证并负责弱电施工" : "常规服务器维护")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        // 1 条已收藏含「弱电」的正向保护样本
        jobs.add(CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .id(50L).jobKey("zhilian:fav-1")
                .jobName("弱电系统运维").jobDescription("负责弱电及网络维护")
                .isPlatformFavorite(1).userIgnored(0).observationStatus("ACTIVE")
                .lastSeenAt(now.minusDays(1)).build());
        // 12 条在招对照样本
        for (int i = 101; i <= 112; i++) {
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id((long) i).jobKey("zhilian:bg-" + i)
                    .jobName("Linux系统运维").jobDescription("负责Linux服务器与自动化运维")
                    .userIgnored(0).observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1)).build());
        }
        when(mapper.selectList(any())).thenReturn(feedbacks);

        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        when(adapter.platform()).thenReturn(ScoringModels.PLATFORM_ZHILIAN);
        when(adapter.listAllJobs()).thenReturn(jobs);
        PlatformJobAdapterRegistry reg = mock(PlatformJobAdapterRegistry.class);
        when(reg.listAllAdapters()).thenReturn(List.of(adapter));
        when(reg.find(ScoringModels.PLATFORM_ZHILIAN)).thenReturn(Optional.of(adapter));

        PreferenceProfileService profileSvc = mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .coreSkills(List.of("Linux"))
                .excludeKeywords(List.of())
                .hardVetoRules(new HardVetoRules())
                .build());

        JobFeedbackService svc = new JobFeedbackService(mapper, reg, profileSvc, null);
        JobFeedbackService.FeedbackInsightsDto insights = svc.getInsights(30, null);

        assertEquals(10, insights.getTotalCount());
        assertEquals(10, insights.getIgnoreCount());
        assertEquals(8, insights.getUnclassifiedCount());
        // 明确原因占比分母只计明确原因（2/2 = 100%），UNSPECIFIED 不得进入原因分布
        assertEquals(1, insights.getReasonDistribution().size());
        assertEquals(JobFeedbackService.REASON_SALARY_LOW, insights.getReasonDistribution().getFirst().getCode());
        assertEquals(1.0, insights.getReasonDistribution().getFirst().getShare());

        List<JobFeedbackService.TuningSuggestionDto> kwSugs = insights.getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType()))
                .toList();
        List<String> terms = kwSugs.stream().map(JobFeedbackService.TuningSuggestionDto::getSuggestedValue).toList();
        assertTrue(terms.contains("高压电工"), "未标原因忽略样本应能驱动排雷词建议: " + terms);
        assertFalse(terms.contains("高压"), "内置挖掘池不得再推荐跨行业高歧义短词「高压」: " + terms);
        assertFalse(terms.contains("弱电"), "未标原因样本仍须严守正向收藏零误伤保护");
        JobFeedbackService.TuningSuggestionDto hv = kwSugs.stream()
                .filter(s -> "高压电工".equals(s.getSuggestedValue()))
                .findFirst().orElseThrow();
        assertTrue(hv.getDetail().startsWith("近 30 天忽略的 8 个岗位中"),
                "包含未标原因样本时文案不得冒充「因岗位方向或技能不符」: " + hv.getDetail());
    }

    @Test
    void nativeJobLabelsNeverAutoSuggestAmbiguousShortTermsLikeHighOrLowVoltage() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> jobs = new ArrayList<>();

        for (int i = 1; i <= 8; i++) {
            String key = "job51:neg-amb-" + i;
            JobFeedbackEntity fb = row((long) i, ScoringModels.PLATFORM_JOB51, JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "物业管理", "500-999人", 7.0, now.minusHours(i));
            fb.setJobKey(key);
            feedbacks.add(fb);
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_JOB51)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("值班员-" + i)
                    // 仅放孤立「高压」「低压」与无关精确词「暖通」，不放「高压电工」，防止被子串去重规则遮蔽测试结果
                    .jobLabels("[\"高压\",\"低压\",\"暖通\"]")
                    .jobDescription("负责机房暖通与常规设施巡检值班")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now)
                    .build());
        }
        for (int i = 1; i <= 12; i++) {
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_JOB51)
                    .id(100L + i)
                    .jobKey("job51:bg-amb-" + i)
                    .jobName("监控运维工程师-" + i)
                    .jobLabels("[\"Linux\",\"监控\"]")
                    .jobDescription("负责服务器与应用监控告警响应")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now)
                    .build());
        }

        when(mapper.selectList(any())).thenReturn(feedbacks);
        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        when(adapter.platform()).thenReturn(ScoringModels.PLATFORM_JOB51);
        when(adapter.listAllJobs()).thenReturn(jobs);
        PlatformJobAdapterRegistry reg = mock(PlatformJobAdapterRegistry.class);
        when(reg.listAllAdapters()).thenReturn(List.of(adapter));
        when(reg.find(ScoringModels.PLATFORM_JOB51)).thenReturn(Optional.of(adapter));

        PreferenceProfileService profileSvc = mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .coreSkills(List.of("Linux"))
                .excludeKeywords(List.of())
                .hardVetoRules(new HardVetoRules())
                .build());

        JobFeedbackService svc = new JobFeedbackService(mapper, reg, profileSvc, null);
        JobFeedbackService.FeedbackInsightsDto insights = svc.getInsights(30, null);
        List<String> terms = insights.getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType()))
                .map(JobFeedbackService.TuningSuggestionDto::getSuggestedValue)
                .toList();

        assertTrue(terms.contains("暖通"), "同批无歧义原生标签「暖通」应正常推荐: " + terms);
        assertFalse(terms.contains("高压"), "即使无长词遮蔽且原生标签直接含「高压」，系统也不得自动推荐: " + terms);
        assertFalse(terms.contains("低压"), "即使无长词遮蔽且原生标签直接含「低压」，系统也不得自动推荐: " + terms);
    }

    @Test
    void deletedTrackFeedbackAndOrphanJobsAreExcludedEvenWhenDownToSingleTrack() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> allFeedbacks = new ArrayList<>();
        List<CanonicalJob> jobs = new ArrayList<>();

        // 已删除方向 #2 遗留的 10 条「方向不符(夜班)」+ 4 条「薪资偏低(9K)」反馈及对应孤儿岗
        for (int i = 1; i <= 10; i++) {
            String key = "boss:del-neg-" + i;
            JobFeedbackEntity fb = row((long) i, "boss", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "物流", "100-499人", 9.0, now.minusDays(1));
            fb.setJobKey(key);
            fb.setTrackId(2L);
            allFeedbacks.add(fb);
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("夜班调度-" + i)
                    .jobLabels("[\"夜班\"]")
                    .jobDescription("需通宵夜班轮班")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .trackIdsJson("[2]")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        for (int i = 1; i <= 4; i++) {
            JobFeedbackEntity fb = row(20L + i, "boss", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_SALARY_LOW, "物流", "100-499人", 9.0, now.minusDays(1));
            fb.setJobKey("boss:del-low-" + i);
            fb.setTrackId(2L);
            allFeedbacks.add(fb);
        }
        for (int i = 1; i <= 12; i++) {
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(100L + i)
                    .jobKey("boss:del-bg-" + i)
                    .jobName("已删方向背景岗-" + i)
                    .jobDescription("普通白班")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .trackIdsJson("[2]")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }

        // 现存唯一有效方向 #1 仅有 1 条普通忽略反馈 + 12 个在招背景岗
        JobFeedbackEntity activeFb = row(99L, "boss", JobFeedbackService.ACTION_IGNORE,
                JobFeedbackService.REASON_OTHER, "互联网", "500-999人", 20.0, now.minusDays(1));
        activeFb.setJobKey("boss:active-1");
        activeFb.setTrackId(1L);
        allFeedbacks.add(activeFb);
        for (int i = 1; i <= 12; i++) {
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(200L + i)
                    .jobKey("boss:active-bg-" + i)
                    .jobName("后端开发-" + i)
                    .jobDescription("负责 Java 服务端开发")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .trackIdsJson("[1]")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }

        when(mapper.selectList(any())).thenAnswer(inv -> allFeedbacks);
        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        when(adapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(adapter.listAllJobs()).thenAnswer(inv -> jobs);
        PlatformJobAdapterRegistry reg = mock(PlatformJobAdapterRegistry.class);
        when(reg.listAllAdapters()).thenReturn(List.of(adapter));
        when(reg.find(ScoringModels.PLATFORM_BOSS)).thenReturn(Optional.of(adapter));

        JobTrackEntity track1 = new JobTrackEntity();
        track1.setId(1L);
        track1.setPlatformsJson("[\"boss\"]");
        JobTrackService trackService = mock(JobTrackService.class);
        when(trackService.listTrackEntities()).thenReturn(List.of(track1));
        when(trackService.getProfileForTrack(1L)).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("Java后端"))
                .coreSkills(List.of("Java"))
                .hardVetoRules(new HardVetoRules())
                .build());

        JobFeedbackService svc = new JobFeedbackService(mapper, reg, null, trackService);

        // 1. 全局视图（即使删回单方向）也必须剔除已删方向 #2 的反馈与孤儿岗，严禁给 #1 出错误建议
        JobFeedbackService.FeedbackInsightsDto global = svc.getInsights(30, null);
        assertEquals(1, global.getTotalCount(), "已删方向 #2 的旧反馈不得计入有效全局统计");
        assertTrue(global.getSuggestions().isEmpty(), "已删方向 #2 的反馈与孤儿岗严禁污染现存方向 #1 的调优建议");

        // 2. 指定有效方向 #1 同样仅见本方向 1 条反馈
        JobFeedbackService.FeedbackInsightsDto forTrack1 = svc.getInsights(30, 1L);
        assertEquals(1, forTrack1.getTotalCount());
        assertTrue(forTrack1.getSuggestions().isEmpty());

        // 3. 显式查询已删方向 #2 直接返回空洞察
        JobFeedbackService.FeedbackInsightsDto forDeletedTrack = svc.getInsights(30, 2L);
        assertEquals(0, forDeletedTrack.getTotalCount());
        assertTrue(forDeletedTrack.getSuggestions().isEmpty());

        // 4. 补足有效方向 #1 自己的 9 条「驻场」拒岗后，全局与 #1 视图均应只推荐「驻场」、绝不推荐 #2 的「夜班」
        for (int i = 1; i <= 9; i++) {
            String key = "boss:active-neg-" + i;
            JobFeedbackEntity fb = row(300L + i, "boss", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "互联网", "500-999人", 18.0, now.minusDays(1));
            fb.setJobKey(key);
            fb.setTrackId(1L);
            allFeedbacks.add(fb);
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(300L + i)
                    .jobKey(key)
                    .jobName("Java工程师-" + i)
                    .jobLabels("[\"驻场\"]")
                    .jobDescription("需长期客户现场驻场")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .trackIdsJson("[1]")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        List<String> suggestedGlobal = svc.getInsights(30, null).getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType()))
                .map(JobFeedbackService.TuningSuggestionDto::getSuggestedValue)
                .toList();
        assertTrue(suggestedGlobal.contains("驻场"), "有效方向 #1 自身样本应正常推荐「驻场」: " + suggestedGlobal);
        assertFalse(suggestedGlobal.contains("夜班"), "已删方向 #2 的特征词「夜班」绝不可串入推荐: " + suggestedGlobal);
    }

    @Test
    void unassignedLegacyFeedbackAndUnownedJobsNeverPolluteTrackLearning() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> legacyNullFeedbacks = new ArrayList<>();
        List<CanonicalJob> jobs = new ArrayList<>();

        // 早期无方向归属（track_id = NULL）的 10 条「方向不符(弱电)」+ 4 条「薪资偏低(8K)」反馈，及无 track_ids_json 的老岗位
        for (int i = 1; i <= 10; i++) {
            String key = "boss:legacy-null-" + i;
            JobFeedbackEntity fb = row((long) i, "boss", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "工程", "100-499人", 8.0, now.minusDays(1));
            fb.setJobKey(key);
            fb.setTrackId(null);
            legacyNullFeedbacks.add(fb);
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("弱电工程师-" + i)
                    .jobLabels("[\"弱电\"]")
                    .jobDescription("负责弱电施工布线")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .trackIdsJson(null)
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        for (int i = 1; i <= 4; i++) {
            JobFeedbackEntity fb = row(30L + i, "boss", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_SALARY_LOW, "工程", "100-499人", 8.0, now.minusDays(1));
            fb.setJobKey("boss:legacy-low-" + i);
            fb.setTrackId(null);
            legacyNullFeedbacks.add(fb);
        }
        for (int i = 1; i <= 12; i++) {
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(100L + i)
                    .jobKey("boss:legacy-bg-" + i)
                    .jobName("无归属旧岗-" + i)
                    .jobDescription("普通岗位")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .trackIdsJson(null)
                    .lastSeenAt(now.minusDays(1))
                    .build());
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(200L + i)
                    .jobKey("boss:t2-bg-" + i)
                    .jobName("AI产品经理-" + i)
                    .jobDescription("负责大模型产品规划")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .trackIdsJson("[2]")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }

        when(mapper.selectList(any())).thenAnswer(inv -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?> query = inv.getArgument(0);
            String sql = query.getSqlSegment() == null ? "" : query.getSqlSegment();
            if (sql.contains("track_id")) {
                assertFalse(sql.toUpperCase(Locale.ROOT).contains("IS NULL"),
                        "方向体系启用后即使只剩单方向，按方向查询也不得拼接 OR track_id IS NULL");
            }
            return legacyNullFeedbacks;
        });

        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        when(adapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(adapter.listAllJobs()).thenReturn(jobs);
        // 同时验证：跨轨岗位 [2, 99] 在 99 已删后自动归属 #2；多已删方向 [99, 100] 保留已删方向 ID 而非退化为 NULL
        CanonicalJob crossWithDeleted = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(500L)
                .jobKey("boss:cross-del")
                .jobName("AI产品专员")
                .trackIdsJson("[2,99]")
                .build();
        CanonicalJob allDeletedCross = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(501L)
                .jobKey("boss:all-del-cross")
                .jobName("多已删方向历史岗")
                .trackIdsJson("[99,100]")
                .build();
        when(adapter.getJobById(500L)).thenReturn(crossWithDeleted);
        when(adapter.getJobById(501L)).thenReturn(allDeletedCross);

        PlatformJobAdapterRegistry reg = mock(PlatformJobAdapterRegistry.class);
        when(reg.listAllAdapters()).thenReturn(List.of(adapter));
        when(reg.find(ScoringModels.PLATFORM_BOSS)).thenReturn(Optional.of(adapter));

        JobTrackEntity track2 = new JobTrackEntity();
        track2.setId(2L);
        track2.setPlatformsJson("[\"boss\"]");
        JobTrackService trackService = mock(JobTrackService.class);
        when(trackService.listTrackEntities()).thenReturn(List.of(track2));
        when(trackService.getProfileForTrack(2L)).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("AI产品经理"))
                .hardVetoRules(new HardVetoRules())
                .build());

        JobFeedbackService svc = new JobFeedbackService(mapper, reg, null, trackService);

        // 1. 指定方向 #2 严格不包含无方向归属旧反馈
        JobFeedbackService.FeedbackInsightsDto track2Insights = svc.getInsights(30, 2L);
        assertEquals(0, track2Insights.getTotalCount(), "无方向归属旧反馈不得计入指定方向 #2 统计");
        assertTrue(track2Insights.getSuggestions().isEmpty(), "无方向归属旧反馈不得生成方向 #2 调优建议");

        // 2. 全局视图只读展示不崩，但学习建议严格排除 track_id IS NULL 旧记录，绝不把旧记录混进新方向 #2 学习
        JobFeedbackService.FeedbackInsightsDto globalInsights = svc.getInsights(30, null);
        assertEquals(14, globalInsights.getTotalCount(), "全局只读视图仍可看到未归属汇总");
        assertTrue(globalInsights.getSuggestions().isEmpty(),
                "单方向全局视图下 track_id IS NULL 的无归属旧反馈绝不得参与调优学习");

        // 3. 仅剩唯一有效归属的跨轨岗位在全部方向视图操作时自动回填有效 trackId
        JobFeedbackMapper writeMapper = mock(JobFeedbackMapper.class);
        when(writeMapper.selectList(any())).thenReturn(List.of());
        when(writeMapper.insert(any(JobFeedbackEntity.class))).thenReturn(1);
        JobFeedbackService writeSvc = new JobFeedbackService(writeMapper, reg, null, trackService);
        JobFeedbackEntity saved = writeSvc.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                .platform("boss")
                .jobId(500L)
                .reasonCode(JobFeedbackService.REASON_ROLE_MISMATCH)
                .build());
        assertNotNull(saved);
        assertEquals(2L, saved.getTrackId(), "跨轨岗位其余方向已删时应自动归属至唯一剩余有效方向 #2");

        // 4. 多个历史方向均已删除的跨轨岗位 [99, 100] 写反馈时保留已删方向 ID，避免退化为 NULL 混入全局统计
        JobFeedbackEntity savedAllDeleted = writeSvc.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                .platform("boss")
                .jobId(501L)
                .reasonCode(JobFeedbackService.REASON_ROLE_MISMATCH)
                .build());
        assertNotNull(savedAllDeleted);
        assertEquals(99L, savedAllDeleted.getTrackId(), "多已删方向孤儿岗应保留历史方向 ID 而非落成 NULL");
        JobFeedbackMapper singleRowMapper = mock(JobFeedbackMapper.class);
        when(singleRowMapper.selectList(any())).thenReturn(List.of(savedAllDeleted));
        JobFeedbackService checkSvc = new JobFeedbackService(singleRowMapper, reg, null, trackService);
        assertEquals(0, checkSvc.getInsights(30, null).getTotalCount(),
                "多已删方向孤儿岗反馈不得计入有效全局统计");
    }

    private static JobFeedbackEntity row(
            Long id, String platform, String action, String reason, String industry, String scale, Double salaryK, LocalDateTime at
    ) {
        JobFeedbackEntity e = new JobFeedbackEntity();
        e.setId(id);
        e.setPlatform(platform);
        e.setJobKey(platform + ":k" + id);
        e.setActionType(action);
        e.setReasonCode(reason);
        e.setIndustry(industry);
        e.setCompanyScale(scale);
        e.setSalaryMedianK(salaryK);
        e.setCreatedAt(at);
        return e;
    }
}
