package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.BossOptionEntity;
import com.zeqi.application.entity.Job51OptionEntity;
import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.DimensionScore;
import com.zeqi.application.scoring.dto.ScoringModels.HardVetoRules;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.JobTrackMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.service.BossRecommendationService;
import com.zeqi.application.scoring.service.JobNatureClassifier;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.soe.collector.SoeCollector.CollectedSoeItem;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.service.SoeService;
import com.zeqi.application.soe.service.SoeTrackMatcher;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.worker.boss.Boss;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.boss.BossPlatformFeedProvider;
import com.zeqi.worker.job51.Job51;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.liepin.Liepin;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.utils.Constant;
import com.zeqi.worker.utils.PlatformWebReadUtils;
import com.zeqi.worker.zhilian.ZhiLian;
import com.zeqi.worker.zhilian.ZhilianConfig;
import org.apache.ibatis.mapping.Environment;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * T-58：全平台求职性质（全职/校招/实习/兼职）与月薪 vs 实习日薪 6 项雷点回归测试。
 */
class JobNatureAndDailyWageTest {

    @TempDir
    Path tempDir;

    @Test
    void dailyWageParsingIsolatesMonthlyMarketStatsAndFixesPlatformFeedBug() {
        // 1. 纯月薪解析器绝不接收日薪/时薪（防止污染市场大盘月薪分位）
        assertNull(BossService.parseSalary("150-200元/天"));
        assertNull(BossService.parseSalary("150元-200元/天"));
        assertNull(BossService.parseSalary("200元/日"));
        assertNull(BossService.parseSalary("50-80元/小时"));

        // 2. 独立日薪解析与评估双口径（兼容双“元/块”区间与前缀写法）
        BossService.DailyWageRange daily = BossService.parseDailyWage("150-200元/天");
        assertNotNull(daily);
        assertEquals(150, daily.minYuan());
        assertEquals(200, daily.maxYuan());
        assertEquals(150 * 21.75 / 1000.0, daily.equivalentMonthlyMinK(), 0.01);
        assertEquals(200 * 21.75 / 1000.0, daily.equivalentMonthlyMaxK(), 0.01);

        BossService.DailyWageRange dualUnitDaily = BossService.parseDailyWage("150元-200元/天");
        assertNotNull(dualUnitDaily);
        assertEquals(150, dualUnitDaily.minYuan());
        assertEquals(200, dualUnitDaily.maxYuan());
        BossService.DailyWageRange prefixDaily = BossService.parseDailyWage("日薪150元-200元");
        assertNotNull(prefixDaily);
        assertEquals(150, prefixDaily.minYuan());
        assertEquals(200, prefixDaily.maxYuan());
        BossService.DailyWageRange everyDayDaily = BossService.parseDailyWage("每天150-200元");
        assertNotNull(everyDayDaily);
        assertEquals(150, everyDayDaily.minYuan());
        assertEquals(200, everyDayDaily.maxYuan());
        BossService.DailyWageRange everyDaySingle = BossService.parseDailyWage("每日200块");
        assertNotNull(everyDaySingle);
        assertEquals(200, everyDaySingle.minYuan());

        assertNull(BossService.parseDailyWage("50元/小时"));
        assertNull(BossService.parseDailyWage("50-80元/小时日结"));
        assertNull(BossService.parseDailyWage("面议"));
        assertNull(BossService.parseDailyWage("$200/天"));
        assertNull(BossService.parseDailyWage("日语翻译 · 天津 · 15-25K"));
        assertNull(BossService.parseDailyWage("天猫运营 · 30天试用期 · 12-20K"));
        assertNull(BossService.parseDailyWage("配送运营 · 每天50-100单 · 10-15K"));
        assertNull(BossService.parseDailyWage("每日10-15K"));
        assertNull(BossService.parseDailyWage("日结50-100单 · 10-15K"));
        assertFalse(BossService.isHourlySalary("24小时客服主管 · 10-15K"));
        assertFalse(BossService.isHourlySalary("小时达配送运营 · 12-20K"));
        assertFalse(BossService.isHourlySalary("50元时尚饰品 · 10-15K"));
        assertTrue(BossService.isHourlySalary("50-80元/小时"));
        assertTrue(BossService.isHourlySalary("50-80元/小时起"));
        assertTrue(BossService.isHourlySalary("50-80元/小时以上"));
        assertTrue(BossService.isHourlySalary("30-50元/小时日结"));
        assertTrue(BossService.isHourlySalary("60/小时"));
        assertTrue(BossService.isHourlySalary("60/小时兼职"));
        assertTrue(BossService.isHourlySalary("50元/时起"));

        BossService.SalaryInfo evalInfo = BossService.parseSalaryForEvaluation("150-200元/天");
        assertNotNull(evalInfo);
        assertTrue(evalInfo.dailyQuoted);
        assertEquals(150, evalInfo.dailyMinYuan);
        assertEquals(200, evalInfo.dailyMaxYuan);
        assertEquals(3.81, evalInfo.medianK, 0.05);

        BossService.SalaryInfo monthlyEval = BossService.parseSalaryForEvaluation("15-25K");
        assertNotNull(monthlyEval);
        assertFalse(monthlyEval.dailyQuoted);
        assertEquals(20.0, monthlyEval.medianK, 0.01);

        // 3. 平台自选期望薪资解析防呆：绝不能把日薪/带后缀时薪误解为月薪，也不得因职位名/城市/日单量吞掉正常月薪
        int[] bossDaily = BossPlatformFeedProvider.parseSalaryKRange("150-200元/天");
        assertNotNull(bossDaily);
        assertArrayEquals(new int[]{3, 4}, bossDaily);
        assertArrayEquals(new int[]{3, 4}, BossPlatformFeedProvider.parseSalaryKRange("150元-200元/天"));
        assertNull(BossPlatformFeedProvider.parseSalaryKRange("50-80元/小时"));
        assertNull(BossPlatformFeedProvider.parseSalaryKRange("50-80元/小时起"));
        assertNull(BossPlatformFeedProvider.parseSalaryKRange("50-80元/小时以上"));
        assertNull(BossPlatformFeedProvider.parseSalaryKRange("30-50元/小时日结"));
        assertArrayEquals(new int[]{15, 25}, BossPlatformFeedProvider.parseSalaryKRange("15-25K"));
        assertArrayEquals(new int[]{15, 25}, BossPlatformFeedProvider.parseSalaryKRange("日语翻译 · 天津 · 15-25K"));
        assertArrayEquals(new int[]{12, 20}, BossPlatformFeedProvider.parseSalaryKRange("天猫运营 · 30天试用期 · 12-20K"));
        assertArrayEquals(new int[]{10, 15}, BossPlatformFeedProvider.parseSalaryKRange("24小时客服主管 · 10-15K"));
        assertArrayEquals(new int[]{10, 15}, BossPlatformFeedProvider.parseSalaryKRange("配送运营 · 每天50-100单 · 10-15K"));
        assertArrayEquals(new int[]{10, 15}, BossPlatformFeedProvider.parseSalaryKRange("每日10-15K"));
        assertNull(BossPlatformFeedProvider.parseSalaryKRange("配送运营 · 每天50-100单"));

        int[] utilDaily = PlatformWebReadUtils.parseSalaryKRange("150-200元/天");
        assertNotNull(utilDaily);
        assertArrayEquals(new int[]{3, 4}, utilDaily);
        assertArrayEquals(new int[]{3, 4}, PlatformWebReadUtils.parseSalaryKRange("150元-200元/天"));
        assertNull(PlatformWebReadUtils.parseSalaryKRange("60元/小时"));
        assertNull(PlatformWebReadUtils.parseSalaryKRange("50-80元/小时以上"));
        assertNull(PlatformWebReadUtils.parseSalaryKRange("30-50元/小时日结"));
        assertArrayEquals(new int[]{15, 25}, PlatformWebReadUtils.parseSalaryKRange("1.5-2.5万"));
        assertArrayEquals(new int[]{15, 25}, PlatformWebReadUtils.parseSalaryKRange("日语翻译 · 天津 · 15-25K"));
        assertArrayEquals(new int[]{12, 20}, PlatformWebReadUtils.parseSalaryKRange("天猫运营 · 30天试用期 · 12-20K"));
        assertArrayEquals(new int[]{10, 15}, PlatformWebReadUtils.parseSalaryKRange("24小时客服主管 · 10-15K"));
        assertArrayEquals(new int[]{10, 15}, PlatformWebReadUtils.parseSalaryKRange("配送运营 · 每天50-100单 · 10-15K"));
        assertArrayEquals(new int[]{10, 15}, PlatformWebReadUtils.parseSalaryKRange("每日10-15K"));
        assertNull(PlatformWebReadUtils.parseSalaryKRange("配送运营 · 每天50-100单"));
    }

    @Test
    void bossLegacySalaryRangeCheckHandlesNullAndZeroBoundsSafely() {
        // 仅设下限 3K（约 138元/天），maxSalary=null 时不得抛 NPE
        assertFalse(Boss.isSalaryOutOfRange(new Integer[]{150, 200}, 3, null, "day"));
        assertTrue(Boss.isSalaryOutOfRange(new Integer[]{80, 100}, 3, null, "day"));
        // 仅设上限 5K（约 230元/天），miniSalary=null 时不得误判
        assertFalse(Boss.isSalaryOutOfRange(new Integer[]{150, 200}, null, 5, "day"));
        assertTrue(Boss.isSalaryOutOfRange(new Integer[]{280, 350}, null, 5, "day"));
        // 双 0 视为不限
        assertFalse(Boss.isSalaryOutOfRange(new Integer[]{150, 200}, 0, 0, "day"));
    }

    @Test
    void preScreenScoringEvaluatesDailyWageAndProtectsAgainstFullTimeHardFloorVeto() {
        BossJobDataEntity internJob = new BossJobDataEntity();
        internJob.setId(1L);
        internJob.setEncryptId("intern-001");
        internJob.setCompanyName("星辰科技");
        internJob.setJobName("Java后端开发实习生");
        internJob.setSalary("150-200元/天");
        internJob.setLocation("深圳·南山区");
        internJob.setExperience("4天/周 3个月");
        internJob.setDegree("本科");
        internJob.setJobDescription("参与 Spring Boot 微服务开发，双休，可转正。");
        internJob.setFirstSeenAt(LocalDateTime.now().minusDays(1));
        internJob.setLastSeenAt(LocalDateTime.now());

        // 1. 混合/全职方向下（底薪红线 12K），日薪实习岗不得被全职底薪红线一票否决，且薪资维可正常评估
        PreferenceProfileDto mixedProfile = PreferenceProfileDto.builder()
                .targetRoles(List.of("Java后端"))
                .coreSkills(List.of("Java", "Spring Boot"))
                .expectedSalaryMinK(12)
                .expectedSalaryMaxK(20)
                .hardFloorSalaryK(12)
                .preferredJobNatures(List.of(JobNatureClassifier.NATURE_CAMPUS, JobNatureClassifier.NATURE_INTERN))
                .hardVetoRules(HardVetoRules.builder().vetoBelowFloorSalary(true).build())
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .build();

        List<String> mixedVetos = PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                internJob, mixedProfile, java.util.Set.of(), java.util.Set.of(), java.util.Set.of(), java.util.Set.of(), true);
        assertTrue(mixedVetos.isEmpty(), "混合方向的月薪底线不应一票否决日薪实习岗: " + mixedVetos);

        // 2. 纯实习方向下，若用户显式设置了更高底薪红线（如 5K），低日薪岗位才会触发红线提示
        PreferenceProfileDto pureInternProfile = PreferenceProfileDto.builder()
                .targetRoles(List.of("Java实习生"))
                .coreSkills(List.of("Java", "Spring Boot"))
                .expectedSalaryMinK(4)
                .expectedSalaryMaxK(6)
                .hardFloorSalaryK(5)
                .preferredJobNatures(List.of(JobNatureClassifier.NATURE_INTERN))
                .hardVetoRules(HardVetoRules.builder().vetoBelowFloorSalary(true).build())
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .build();

        List<String> pureVetos = PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                internJob, pureInternProfile, java.util.Set.of(), java.util.Set.of(), java.util.Set.of(), java.util.Set.of(), true);
        assertEquals(1, pureVetos.size(), "纯实习方向显式底薪红线应能识别日薪折算上限不足");
        assertTrue(pureVetos.get(0).contains("日薪上限"));

        // 3. 验证本地 10 维规则打分：日薪实习岗薪资维度为 SCORED 且理由含日薪折算说明
        BossService mockBoss = mock(BossService.class);
        when(mockBoss.getBlackCompanies()).thenReturn(java.util.Set.of());
        when(mockBoss.getBlackJobs()).thenReturn(java.util.Set.of());
        when(mockBoss.getBlackRecruiters()).thenReturn(java.util.Set.of());
        PreScreenScoringService scoringService = new PreScreenScoringService(mockBoss, mock(JobEvaluationMapper.class));
        JobEvaluationEntity eval = scoringService.evaluateSingleJob(
                ScoringModels.PLATFORM_BOSS, internJob, pureInternProfile,
                BossService.BlacklistSnapshot.EMPTY, null, List.of(), LocalDateTime.now());
        Map<String, DimensionScore> dims = PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson());
        DimensionScore salDim = dims.get(ScoringModels.DIM_SALARY_FIT);
        assertNotNull(salDim);
        assertEquals(ScoringModels.STATUS_SCORED, salDim.getStatus(), "日薪实习岗应正常参与薪资匹配打分而非 UNKNOWN");
        assertTrue(salDim.getReason().contains("日薪约折合月均"), "薪资理由应显式标注日薪折算口径: " + salDim.getReason());
    }

    @Test
    void crossPlatformJobNatureClassificationAndWorkbenchFiltersWorkConsistently() {
        BossJobDataEntity intern = new BossJobDataEntity();
        intern.setJobName("2027届暑期实习-前端开发");
        intern.setSalary("200-250元/天");
        intern.setExperience("在校/应届");
        assertEquals(JobNatureClassifier.NATURE_INTERN, JobNatureClassifier.classifyJob(intern));
        assertTrue(JobNatureClassifier.matchesWorkbenchFilter(intern, "INTERN"));
        assertFalse(JobNatureClassifier.matchesWorkbenchFilter(intern, "CAMPUS"));
        assertTrue(BossRecommendationService.matchesBaseFilters(
                intern, null, null, null, null, 4.0, 6.0, null, false),
                "工作台薪资范围筛选应兼容日薪折算月薪（200-250元/天 ≈ 4.9K）");

        BossJobDataEntity campus = new BossJobDataEntity();
        campus.setJobName("Java研发工程师（2026届校招）");
        campus.setSalary("16-22K");
        campus.setExperience("应届生");
        assertEquals(JobNatureClassifier.NATURE_CAMPUS, JobNatureClassifier.classifyJob(campus));
        assertTrue(JobNatureClassifier.matchesWorkbenchFilter(campus, "CAMPUS"));

        BossJobDataEntity social = new BossJobDataEntity();
        social.setJobName("资深后端工程师");
        social.setSalary("25-40K");
        social.setExperience("3-5年");
        assertEquals(JobNatureClassifier.NATURE_SOCIAL, JobNatureClassifier.classifyJob(social));
        assertTrue(JobNatureClassifier.matchesWorkbenchFilter(social, "SOCIAL"));

        BossJobDataEntity partTime = new BossJobDataEntity();
        partTime.setJobName("周末平面设计兼职");
        partTime.setSalary("200元/天");
        partTime.setExperience("经验不限");
        assertEquals(JobNatureClassifier.NATURE_PART_TIME, JobNatureClassifier.classifyJob(partTime));
        assertFalse(JobNatureClassifier.matchesWorkbenchFilter(partTime, "INTERN"));
        assertTrue(JobNatureClassifier.matchesWorkbenchFilter(partTime, "PART_TIME"));

        // 51job 校招全职岗经验与标签常为复合串「在校生/应届生」：无实习强证据时必须归为 CAMPUS，不能误判为 INTERN
        BossJobDataEntity job51Campus = new BossJobDataEntity();
        job51Campus.setJobName("Java开发工程师");
        job51Campus.setSalary("12-18K");
        job51Campus.setExperience("在校生/应届生");
        job51Campus.setJobLabels("[\"在校生/应届生\",\"本科\",\"全职\"]");
        assertEquals(JobNatureClassifier.NATURE_CAMPUS, JobNatureClassifier.classifyJob(job51Campus));

        // 同样的「在校生/应届生」复合串，若标签含「实习」或标题含「实习」或为日薪，则准确归为 INTERN
        BossJobDataEntity job51Intern = new BossJobDataEntity();
        job51Intern.setJobName("Java研发岗");
        job51Intern.setSalary("3-4.5千");
        job51Intern.setExperience("在校生/应届生");
        job51Intern.setJobLabels("[\"在校生/应届生\",\"本科\",\"实习\"]");
        assertEquals(JobNatureClassifier.NATURE_INTERN, JobNatureClassifier.classifyJob(job51Intern));

        // 独立「在校生」（不含应届/毕业）仍识别为 INTERN
        BossJobDataEntity standaloneStudent = new BossJobDataEntity();
        standaloneStudent.setJobName("后端研发");
        standaloneStudent.setSalary("面议");
        standaloneStudent.setExperience("在校生");
        assertEquals(JobNatureClassifier.NATURE_INTERN, JobNatureClassifier.classifyJob(standaloneStudent));
    }

    @Test
    void multiSelectJobNaturesWireBossZhilianLiepinJob51GxrcAndSoeAndProtectFreshGradFloor() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("nature_tracks.db").toAbsolutePath());
        ScoringSchemaInitializer init = new ScoringSchemaInitializer(ds);
        init.ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(JobTrackMapper.class);
        cfg.addMapper(JobEvaluationMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);

        UserPreferenceProfileMapper profileMapper = sqlSessionTemplate.getMapper(UserPreferenceProfileMapper.class);
        JobTrackMapper trackMapper = sqlSessionTemplate.getMapper(JobTrackMapper.class);
        JobEvaluationMapper evalMapper = sqlSessionTemplate.getMapper(JobEvaluationMapper.class);

        BossService mockBoss = mock(BossService.class);
        BossOptionEntity szCity = opt("city", "深圳", "101280600");
        BossOptionEntity salOpt = opt("salary", "10-20K", "405");
        BossOptionEntity expStudent = opt("experience", "在校生", "108");
        BossOptionEntity expFresh = opt("experience", "应届毕业生", "102");
        BossOptionEntity jobTypeFull = opt("jobType", "全职", "1901");
        BossOptionEntity jobTypeAny = opt("jobType", "不限", "0");
        when(mockBoss.normalizeCityToName("深圳")).thenReturn("深圳");
        when(mockBoss.findOptionByTypeAndName("city", "深圳")).thenReturn(szCity);
        when(mockBoss.getOptionsByType("salary")).thenReturn(List.of(salOpt));
        when(mockBoss.toCodes("salary", List.of("10-20K"))).thenReturn(List.of("405"));
        when(mockBoss.toCodes("experience", List.of("在校生"))).thenReturn(List.of("108"));
        when(mockBoss.toCodes("experience", List.of("在校生", "应届毕业生"))).thenReturn(List.of("108", "102"));
        when(mockBoss.findOptionByTypeAndName("jobType", "全职")).thenReturn(jobTypeFull);
        when(mockBoss.findOptionByTypeAndName("jobType", "不限")).thenReturn(jobTypeAny);
        when(mockBoss.toBracketListString(anyList())).thenAnswer(inv -> inv.getArgument(0).toString());
        when(mockBoss.saveOrUpdateFirstSelective(any(BossConfigEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, mockBoss);
        JobTrackService trackService = new JobTrackService(trackMapper, profileService);
        ReflectionTestUtils.setField(trackService, "evaluationMapper", evalMapper);

        ZhilianService mockZl = mock(ZhilianService.class);
        when(mockZl.getCodeByTypeAndName("city", "深圳")).thenReturn("765");
        LiepinService mockLp = mock(LiepinService.class);
        when(mockLp.getCodeByTypeAndName("city", "深圳")).thenReturn("050090");
        Job51Service mockJ51 = mock(Job51Service.class);
        Job51OptionEntity j51Sal = new Job51OptionEntity();
        j51Sal.setType("salary");
        j51Sal.setName("1-1.5万");
        j51Sal.setCode("07");
        when(mockJ51.getOptionsByType("salary")).thenReturn(List.of(j51Sal));
        trackService.setPlatformServicesForTesting(mockBoss, mockLp, mockZl, mockJ51);

        // 1. 默认全职主轨设定高底薪 18K
        profileService.saveProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("资深Java"))
                .homeCity("深圳")
                .expectedSalaryMinK(20)
                .expectedSalaryMaxK(30)
                .hardFloorSalaryK(18)
                .preferredJobNatures(List.of(JobNatureClassifier.NATURE_SOCIAL))
                .build());
        trackService.ensureDefaultTrackExists();

        // 2. 新建应届/实习方向（FRESH_GRAD 预设，即使首尾带空白）：必须默认勾选 校招+实习，且不被全职 18K 底薪覆盖
        JobTrackModels.JobTrackDto freshTrack = trackService.createTrack(JobTrackModels.CreateJobTrackRequest.builder()
                .name("后端实习与校招")
                .industryPreset(" FRESH_GRAD ")
                .inheritBaseline(true)
                .searchKeywords(List.of("Java实习"))
                .build());
        PreferenceProfileDto freshProf = trackService.getProfileForTrack(freshTrack.getId());
        assertEquals(List.of(JobNatureClassifier.NATURE_CAMPUS, JobNatureClassifier.NATURE_INTERN), freshProf.getPreferredJobNatures());
        assertEquals("不限", freshProf.getJobType());
        assertEquals(5, freshProf.getHardFloorSalaryK(), "应届/实习预设不得被全职主轨 18K 底薪覆盖");

        // 3. Boss / 智联 / 猎聘 / 51job 运行时配置：含实习时必须跳过平台月薪过滤、Boss 不传 jobType=1901 且补入在校生/应届生
        JobTrackEntity trackEntity = trackService.requireTrackEntity(freshTrack.getId());
        BossConfig baseBoss = new BossConfig();
        baseBoss.setSalary(List.of("405"));
        baseBoss.setJobType("1901");
        BossConfig rtBoss = trackService.buildRuntimeBossConfig(baseBoss, trackEntity, freshProf);
        assertTrue(rtBoss.getSalary().isEmpty(), "含实习方向不得向 Boss 传递月薪档位");
        assertTrue(rtBoss.getExpectedSalary().isEmpty(), "含实习方向不得沿用月薪区间过滤");
        assertEquals(Constant.UNLIMITED_CODE, rtBoss.getJobType(), "含实习方向 Boss jobType 必须放宽为不限");
        assertEquals(List.of("108", "102"), rtBoss.getExperience(), "校招+实习应并入在校生与应届毕业生经验码");

        ZhilianConfig baseZl = new ZhilianConfig();
        baseZl.setSalary("10000,20000");
        ZhilianConfig rtZl = trackService.buildRuntimeZhilianConfig(baseZl, trackEntity, freshProf);
        assertEquals("", rtZl.getSalary());
        assertEquals("5,4", rtZl.getJobStatus(), "校招+实习方向智联 et 参数应为逗号多选 5,4");

        LiepinConfig baseLp = new LiepinConfig();
        baseLp.setSalary("10$20");
        LiepinConfig rtLp = trackService.buildRuntimeLiepinConfig(baseLp, trackEntity, freshProf);
        assertEquals("", rtLp.getSalary());
        assertEquals("", rtLp.getWorkYearCode(), "猎聘 workYearCode 严格单选，多选校招+实习时不应硬传单码");

        Job51Config baseJ51 = new Job51Config();
        baseJ51.setSalary(List.of("07"));
        Job51Config rtJ51 = trackService.buildRuntimeJob51Config(baseJ51, trackEntity, freshProf);
        assertTrue(rtJ51.getSalary().isEmpty());
        assertEquals(List.of("01", "03"), rtJ51.getJobType(), "校招+实习方向 51job jobType 应为全职(含校招)+实习");
        assertEquals(List.of("01", "06"), rtJ51.getWorkYear(), "校招+实习方向 51job workYear 应为 01(在校生/应届生)+06(无需经验)，既不漏实习又挡资深社招");

        // 3b. 纯实习方向：智联 et=4、51job jobType=03（不收窄 workYear）、猎聘 workYearCode=2
        PreferenceProfileDto pureInternCityProf = PreferenceProfileDto.builder()
                .homeCity("深圳")
                .preferredJobNatures(List.of(JobNatureClassifier.NATURE_INTERN))
                .build();
        assertEquals("4", trackService.buildRuntimeZhilianConfig(baseZl, trackEntity, pureInternCityProf).getJobStatus());
        assertEquals("2", trackService.buildRuntimeLiepinConfig(baseLp, trackEntity, pureInternCityProf).getWorkYearCode());
        Job51Config rtJ51Intern = trackService.buildRuntimeJob51Config(baseJ51, trackEntity, pureInternCityProf);
        assertEquals(List.of("03"), rtJ51Intern.getJobType());
        assertTrue(rtJ51Intern.getWorkYear().isEmpty(), "纯实习不应叠加 workYear=01 以免漏掉标注无需经验的实习岗");

        // 3c. 纯校招方向：智联 et=5、51job jobType=01 + workYear=01、猎聘 workYearCode=1
        PreferenceProfileDto pureCampusCityProf = PreferenceProfileDto.builder()
                .homeCity("深圳")
                .preferredJobNatures(List.of(JobNatureClassifier.NATURE_CAMPUS))
                .build();
        assertEquals("5", trackService.buildRuntimeZhilianConfig(baseZl, trackEntity, pureCampusCityProf).getJobStatus());
        assertEquals("1", trackService.buildRuntimeLiepinConfig(baseLp, trackEntity, pureCampusCityProf).getWorkYearCode());
        Job51Config rtJ51Campus = trackService.buildRuntimeJob51Config(baseJ51, trackEntity, pureCampusCityProf);
        assertEquals(List.of("01"), rtJ51Campus.getJobType());
        assertEquals(List.of("01"), rtJ51Campus.getWorkYear());

        // 4. 混选全职+实习：仍跳过月薪、Boss jobType=不限，但不把经验强行收窄为仅在校生
        PreferenceProfileDto socialAndIntern = PreferenceProfileDto.builder()
                .homeCity("深圳")
                .expectedSalaryMinK(10)
                .expectedSalaryMaxK(20)
                .preferredJobNatures(List.of(JobNatureClassifier.NATURE_SOCIAL, JobNatureClassifier.NATURE_INTERN))
                .build();
        BossConfig rtMixed = trackService.buildRuntimeBossConfig(baseBoss, trackEntity, socialAndIntern);
        assertTrue(rtMixed.getSalary().isEmpty());
        assertEquals(Constant.UNLIMITED_CODE, rtMixed.getJobType());
        assertNull(rtMixed.getExperience(), "混选全职+实习时不应把 Boss 经验强行收窄为仅在校生");

        // 4b. 轨道求职性质为「不限（[]）」时，Boss 运行时必须继承 /boss 平台的独立 jobType 覆写（如 1903 兼职 / 1901 全职）
        BossConfig bossPartOverride = new BossConfig();
        bossPartOverride.setJobType("1903");
        PreferenceProfileDto unlimitedTrackProf = PreferenceProfileDto.builder()
                .homeCity("深圳")
                .preferredJobNatures(List.of())
                .jobType("不限")
                .build();
        assertEquals("1903", trackService.buildRuntimeBossConfig(bossPartOverride, trackEntity, unlimitedTrackProf).getJobType(),
                "轨道性质留空不限时，必须保留用户在 Boss 平台页的独立 jobType 覆写");

        // 5. 广西人才网映射：纯实习 -> 1009，纯校招 -> -1，多选 -> 0（宽拉交本地筛）
        PreferenceProfileDto pureIntern = PreferenceProfileDto.builder()
                .preferredJobNatures(List.of(JobNatureClassifier.NATURE_INTERN)).build();
        PreferenceProfileDto pureCampus = PreferenceProfileDto.builder()
                .preferredJobNatures(List.of(JobNatureClassifier.NATURE_CAMPUS)).build();
        assertEquals(1009, JobNatureClassifier.resolveGxrcWorkProperty(pureIntern, 0));
        assertEquals(-1, JobNatureClassifier.resolveGxrcWorkProperty(pureCampus, 0));
        assertEquals(0, JobNatureClassifier.resolveGxrcWorkProperty(freshProf, 915));

        // 6. 央国企归轨：纯实习方向仅归轨 INTERN/GENERAL；纯兼职（PART_TIME）方向不得混入任何 SOE 招录岗位
        SoeTrackMatcher matcher = new SoeTrackMatcher();
        JobTrackEntity soeInternTrack = new JobTrackEntity();
        soeInternTrack.setId(9L);
        soeInternTrack.setEnabled(1);
        soeInternTrack.setSearchKeywordsJson("[\"开发\"]");
        CollectedSoeItem socialSoe = CollectedSoeItem.builder()
                .jobName("Java开发工程师").location("深圳").recruitmentType(SoeModels.RECRUIT_SOCIAL).build();
        CollectedSoeItem internSoe = CollectedSoeItem.builder()
                .jobName("Java开发实习生").location("深圳").recruitmentType(SoeModels.RECRUIT_INTERN).build();
        CollectedSoeItem generalSoe = CollectedSoeItem.builder()
                .jobName("软件开发综合公告").location("深圳").recruitmentType(SoeModels.RECRUIT_GENERAL).build();
        assertTrue(matcher.matchTrackIds(socialSoe, List.of(soeInternTrack), Map.of(9L, pureIntern), null).isEmpty());
        assertEquals(List.of(9L), matcher.matchTrackIds(internSoe, List.of(soeInternTrack), Map.of(9L, pureIntern), null));

        PreferenceProfileDto purePartTime = PreferenceProfileDto.builder()
                .preferredJobNatures(List.of(JobNatureClassifier.NATURE_PART_TIME)).build();
        assertFalse(JobNatureClassifier.isSoeJobCompatibleWithProfile(SoeModels.RECRUIT_SOCIAL, purePartTime));
        assertFalse(JobNatureClassifier.isSoeJobCompatibleWithProfile(SoeModels.RECRUIT_CAMPUS, purePartTime));
        assertFalse(JobNatureClassifier.isSoeJobCompatibleWithProfile(SoeModels.RECRUIT_INTERN, purePartTime));
        assertFalse(JobNatureClassifier.isSoeJobCompatibleWithProfile(SoeModels.RECRUIT_GENERAL, purePartTime));
        assertTrue(matcher.matchTrackIds(socialSoe, List.of(soeInternTrack), Map.of(9L, purePartTime), null).isEmpty());
        assertTrue(matcher.matchTrackIds(internSoe, List.of(soeInternTrack), Map.of(9L, purePartTime), null).isEmpty());
        assertTrue(matcher.matchTrackIds(generalSoe, List.of(soeInternTrack), Map.of(9L, purePartTime), null).isEmpty());

        // SOE 采集有效配置：全部启用方向都是纯实习时，自动收窄 recruitmentTypes 为 INTERN (+ GENERAL)
        assertTrue(JobNatureClassifier.toSoeRecruitmentTypes(pureIntern.getPreferredJobNatures()).equals(List.of(SoeModels.RECRUIT_INTERN)));
        assertTrue(SoeService.defaultConfigDto().getRecruitmentTypes().contains(SoeModels.RECRUIT_INTERN));
        assertEquals("pre-v3.5", PreScreenScoringService.PRE_SCREEN_VERSION);
    }

    @Test
    void p1LiveVerifiedPlatformUrlsAndInternFieldExtraction() throws Exception {
        // 1. 智联 URL：et 支持单选与逗号多选，空/0/-1 或全选 4 项时省略
        assertEquals("https://www.zhaopin.com/jobs/?jl=765&et=4&kw=Java",
                ZhiLian.buildSearchUrl("765", "", "Java", "4"));
        assertEquals("https://www.zhaopin.com/jobs/?et=5,4&kw=Java",
                ZhiLian.buildSearchUrl("0", "0", "Java", "5,4"));
        assertEquals("https://www.zhaopin.com/jobs/?kw=Java",
                ZhiLian.buildSearchUrl("0", "", "Java", "-1"));
        assertEquals("", JobNatureClassifier.toZhilianJobStatusCodes(JobNatureClassifier.CANONICAL_NATURES));

        // 智联 0-Key 标签归类：workType="校园" 与 "兼职/临时"
        BossJobDataEntity zlCampus = new BossJobDataEntity();
        zlCampus.setJobName("软件开发工程师");
        zlCampus.setSalary("8-12K");
        zlCampus.setExperience("经验不限");
        zlCampus.setJobLabels("[\"Java\",\"校园\"]");
        assertEquals(JobNatureClassifier.NATURE_CAMPUS, JobNatureClassifier.classifyJob(zlCampus));

        BossJobDataEntity zlPartTime = new BossJobDataEntity();
        zlPartTime.setJobName("客服专员");
        zlPartTime.setSalary("150元/天");
        zlPartTime.setExperience("经验不限");
        zlPartTime.setJobLabels("[\"兼职/临时\"]");
        assertEquals(JobNatureClassifier.NATURE_PART_TIME, JobNatureClassifier.classifyJob(zlPartTime));

        // 2. 51job URL：jobType 与 workYear 支持逗号多选；混选社招+实习不收窄 workYear；覆盖全 3 类时省略 jobType
        Job51Config j51Cfg = new Job51Config();
        j51Cfg.setJobArea(List.of("040000"));
        j51Cfg.setJobType(JobNatureClassifier.toJob51JobTypeCodes(List.of("CAMPUS", "INTERN")));
        j51Cfg.setWorkYear(JobNatureClassifier.toJob51WorkYearCodes(List.of("CAMPUS", "INTERN")));
        String j51Url = Job51.buildSearchUrl(j51Cfg, "Java");
        assertTrue(j51Url.contains("jobArea=040000"), j51Url);
        assertTrue(j51Url.contains("jobType=01,03"), j51Url);
        assertTrue(j51Url.contains("workYear=01,06"), j51Url);
        assertFalse(j51Url.contains("salary="), j51Url);

        assertEquals(List.of("01"), JobNatureClassifier.toJob51WorkYearCodes(List.of("CAMPUS")));
        assertEquals(List.of("01", "06"), JobNatureClassifier.toJob51WorkYearCodes(List.of("CAMPUS", "INTERN")));
        assertTrue(JobNatureClassifier.toJob51WorkYearCodes(List.of("INTERN")).isEmpty());

        assertEquals(List.of("01", "03"), JobNatureClassifier.toJob51JobTypeCodes(List.of("SOCIAL", "INTERN")));
        assertTrue(JobNatureClassifier.toJob51WorkYearCodes(List.of("SOCIAL", "INTERN")).isEmpty());
        assertTrue(JobNatureClassifier.toJob51JobTypeCodes(List.of("SOCIAL", "INTERN", "PART_TIME")).isEmpty());

        // 3. 猎聘 URL：workYearCode 严格单选（1=应届生，2=实习生），且实习响应缺失 requireWorkYears 时回退 campusJobKind
        LiepinConfig lpIntern = new LiepinConfig();
        lpIntern.setCityCode("050090");
        lpIntern.setWorkYearCode(JobNatureClassifier.toLiepinWorkYearCode(List.of("INTERN")));
        assertEquals("https://www.liepin.com/zhaopin/?city=050090&dq=050090&workYearCode=2&currentPage=0",
                Liepin.buildSearchUrl(lpIntern));
        assertEquals("1", JobNatureClassifier.toLiepinWorkYearCode(List.of("CAMPUS")));
        assertEquals("", JobNatureClassifier.toLiepinWorkYearCode(List.of("CAMPUS", "INTERN")));
        assertEquals("", JobNatureClassifier.toLiepinWorkYearCode(List.of("SOCIAL")));

        ObjectMapper om = new ObjectMapper();
        assertEquals("实习", Liepin.resolveLiepinExperience(
                om.readTree("{\"title\":\"Java\",\"requireWorkYears\":\"\",\"campusJobKind\":\"实习\"}")));
        assertEquals("1-3年", Liepin.resolveLiepinExperience(
                om.readTree("{\"title\":\"Java\",\"requireWorkYears\":\"1-3年\",\"campusJobKind\":\"\"}")));

        // 4. Boss 列表实习卡（jobType=4、jobExperience=""）自动拼装 daysPerWeekDesc + leastMonthDesc 并去重标签
        JSONObject bossListIntern = new JSONObject(
                "{\"jobName\":\"java\",\"jobType\":4,\"jobExperience\":\"\",\"daysPerWeekDesc\":\"5天/周\",\"leastMonthDesc\":\"3个月\",\"jobDegree\":\"本科\"}");
        String bossExp = Boss.resolveBossListExperience(bossListIntern);
        assertEquals("5天/周 3个月", bossExp);
        assertEquals(List.of("Java", "Spring"), Boss.cleanBossJobLabels(
                List.of("Java", "Spring", "5天/周", "3个月", "本科"), "南宁", bossExp, "本科"));

        BossJobDataEntity bossUnnamedIntern = new BossJobDataEntity();
        bossUnnamedIntern.setJobName("java");
        bossUnnamedIntern.setSalary("面议");
        bossUnnamedIntern.setExperience(bossExp);
        assertEquals(JobNatureClassifier.NATURE_INTERN, JobNatureClassifier.classifyJob(bossUnnamedIntern),
                "标题无“实习”且薪资面议的 Boss 实习岗，凭借 5天/周 3个月 应准确归类为 INTERN");

        JSONObject bossBareIntern = new JSONObject("{\"jobName\":\"研发\",\"jobType\":4,\"jobExperience\":\"\"}");
        assertEquals("实习", Boss.resolveBossListExperience(bossBareIntern));
        assertEquals("实习", Boss.resolveBossDetailExperience(new JSONObject("{\"jobType\":4,\"experienceName\":\"\"}")));
    }

    @Test
    void legacyDbMigrationPreservesBroadScopeAndSyncFromBossDoesNotClobberMultiSelectNatures() throws Exception {
        // 1. 模拟 v1.2.8 老库（无 preferred_job_natures_json 列，全量存量记录默认 job_type='全职'，含一条 FRESH_GRAD 与一条兼职）
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("legacy_v128_upgrade.db").toAbsolutePath());
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.executeUpdate("""
                    CREATE TABLE user_preference_profile (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        is_active INTEGER NOT NULL DEFAULT 1,
                        preset_mode TEXT NOT NULL DEFAULT 'BALANCED',
                        profile_input_hash TEXT,
                        scoring_revision INTEGER NOT NULL DEFAULT 1,
                        target_roles_json TEXT,
                        target_level TEXT DEFAULT '[]',
                        core_skills_json TEXT,
                        bonus_skills_json TEXT,
                        resume_text TEXT,
                        expected_salary_min_k INTEGER,
                        expected_salary_max_k INTEGER,
                        hard_floor_salary_k INTEGER,
                        home_city TEXT,
                        preferred_districts_json TEXT,
                        remote_preference TEXT DEFAULT 'ANY',
                        subjective_ratio REAL NOT NULL DEFAULT 0.55,
                        weights_json TEXT,
                        dimension_stars_json TEXT,
                        hard_veto_rules_json TEXT,
                        unseen_warn_days INTEGER NOT NULL DEFAULT 7,
                        unseen_demote_days INTEGER NOT NULL DEFAULT 14,
                        sync_with_boss_config INTEGER NOT NULL DEFAULT 1,
                        preferred_industries_json TEXT,
                        preferred_scales_json TEXT,
                        preferred_stages_json TEXT,
                        preferred_degrees_json TEXT,
                        preferred_experiences_json TEXT,
                        job_type TEXT DEFAULT '全职',
                        filter_dead_hr INTEGER NOT NULL DEFAULT 1,
                        user_degree TEXT,
                        exclude_keywords_json TEXT,
                        active_resume_id INTEGER,
                        greeting_introduce TEXT,
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
            stmt.executeUpdate("INSERT INTO user_preference_profile (id, is_active, preset_mode, job_type) VALUES (1, 1, 'BALANCED', '全职')");
            stmt.executeUpdate("INSERT INTO user_preference_profile (id, is_active, preset_mode, job_type) VALUES (2, 0, 'FRESH_GRAD', '全职')");
            stmt.executeUpdate("INSERT INTO user_preference_profile (id, is_active, preset_mode, job_type) VALUES (3, 0, 'BALANCED', '兼职')");
        }

        // 执行升级建表与幂等迁移
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        var profileMapper = new SqlSessionTemplate(sessionFactory).getMapper(UserPreferenceProfileMapper.class);

        BossService mockBoss = mock(BossService.class);
        when(mockBoss.normalizeCityToName(any())).thenAnswer(inv -> inv.getArgument(0));
        when(mockBoss.toBracketListString(anyList())).thenAnswer(inv -> inv.getArgument(0).toString());
        when(mockBoss.saveOrUpdateFirstSelective(any(BossConfigEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, mockBoss);

        // 老用户默认 BALANCED + job_type='全职' 必须迁移为 []（不限），绝不静默锁死为纯社招 ["SOCIAL"]
        PreferenceProfileDto legacyMain = profileService.getProfileById(1L);
        assertTrue(legacyMain.getPreferredJobNatures().isEmpty(),
                "老库默认 job_type='全职' 升级后应为不限 []，避免静默收窄央国企/广西/智联/51job");
        assertEquals(0, JobNatureClassifier.resolveGxrcWorkProperty(legacyMain, 0));
        assertTrue(JobNatureClassifier.isSoeJobCompatibleWithProfile(SoeModels.RECRUIT_CAMPUS, legacyMain));
        assertTrue(JobNatureClassifier.isSoeJobCompatibleWithProfile(SoeModels.RECRUIT_INTERN, legacyMain));

        // 存量 FRESH_GRAD 应届轨必须回填为 ["CAMPUS","INTERN"] 且放宽 jobType="不限"
        PreferenceProfileDto legacyFresh = profileService.getProfileById(2L);
        assertEquals(List.of(JobNatureClassifier.NATURE_CAMPUS, JobNatureClassifier.NATURE_INTERN),
                legacyFresh.getPreferredJobNatures());
        assertEquals("不限", legacyFresh.getJobType());

        // 显式兼职保留为 ["PART_TIME"]
        PreferenceProfileDto legacyPart = profileService.getProfileById(3L);
        assertEquals(List.of(JobNatureClassifier.NATURE_PART_TIME), legacyPart.getPreferredJobNatures());

        // 未经迁移的纯内存老实体（preferredJobNaturesJson == null）经 toDto 同样保持不静默锁死
        var unmigratedEntity = new com.zeqi.application.scoring.entity.UserPreferenceProfileEntity();
        unmigratedEntity.setId(99L);
        unmigratedEntity.setPresetMode("BALANCED");
        unmigratedEntity.setJobType("全职");
        assertTrue(profileService.toDto(unmigratedEntity).getPreferredJobNatures().isEmpty());

        // 2. syncFromBossConfig 不因 Boss 弱字典降损清空 INTERN / CAMPUS
        profileService.saveProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("Java实习"))
                .preferredJobNatures(List.of(JobNatureClassifier.NATURE_CAMPUS, JobNatureClassifier.NATURE_INTERN))
                .build());
        BossConfigEntity bossUnlimited = new BossConfigEntity();
        bossUnlimited.setKeywords("[\"Java实习\"]");
        bossUnlimited.setJobType("不限");
        bossUnlimited.setExperience("[在校生, 应届毕业生]");
        when(mockBoss.getFirstConfig()).thenReturn(bossUnlimited);
        PreferenceProfileDto afterSyncIntern = profileService.syncFromBossConfig(true).profile();
        assertEquals(List.of(JobNatureClassifier.NATURE_CAMPUS, JobNatureClassifier.NATURE_INTERN),
                afterSyncIntern.getPreferredJobNatures(),
                "Boss jobType='不限' 与 校招+实习 映射一致时，syncFromBossConfig 不得清空多选求职性质");

        // 纯校招在 Boss 侧对应 jobType='全职'：同步后不得被降损覆盖成 SOCIAL
        profileService.saveProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("Java校招"))
                .preferredJobNatures(List.of(JobNatureClassifier.NATURE_CAMPUS))
                .build());
        BossConfigEntity bossFull = new BossConfigEntity();
        bossFull.setKeywords("[\"Java校招\"]");
        bossFull.setJobType("全职");
        bossFull.setExperience("[应届毕业生]");
        when(mockBoss.getFirstConfig()).thenReturn(bossFull);
        PreferenceProfileDto afterSyncCampus = profileService.syncFromBossConfig(true).profile();
        assertEquals(List.of(JobNatureClassifier.NATURE_CAMPUS), afterSyncCampus.getPreferredJobNatures(),
                "Boss jobType='全职' 与纯校招映射一致时，syncFromBossConfig 不得覆盖为 SOCIAL");

        // 用户在 Boss 侧显式改为「兼职」时，syncFromBossConfig 正常更新为 PART_TIME
        BossConfigEntity bossPart = new BossConfigEntity();
        bossPart.setKeywords("[\"Java兼职\"]");
        bossPart.setJobType("兼职");
        when(mockBoss.getFirstConfig()).thenReturn(bossPart);
        PreferenceProfileDto afterSyncPart = profileService.syncFromBossConfig(true).profile();
        assertEquals(List.of(JobNatureClassifier.NATURE_PART_TIME), afterSyncPart.getPreferredJobNatures());
    }

    private static BossOptionEntity opt(String type, String name, String code) {
        BossOptionEntity e = new BossOptionEntity();
        e.setType(type);
        e.setName(name);
        e.setCode(code);
        return e;
    }
}
