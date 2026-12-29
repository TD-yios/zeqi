package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobApplicationTrackerEntity;
import com.zeqi.application.scoring.entity.JobFeedbackEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.mapper.JobFeedbackMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;

/**
 * M3（Issue #5）：忽略/拉黑原因回流与轻量可解释调优建议服务（0-Key、纯本地聚合，绝不做黑盒自动改权重）。
 */
@Slf4j
@Service
public class JobFeedbackService {

    public static final String ACTION_IGNORE = "IGNORE";
    public static final String ACTION_BLACKLIST_COMPANY = "BLACKLIST_COMPANY";

    public static final String REASON_SALARY_LOW = "SALARY_LOW";
    public static final String REASON_ROLE_MISMATCH = "ROLE_MISMATCH";
    public static final String REASON_LOCATION_BAD = "LOCATION_BAD";
    public static final String REASON_COMPANY_RISK = "COMPANY_RISK";
    public static final String REASON_THRESHOLD_MISMATCH = "THRESHOLD_MISMATCH";
    public static final String REASON_OTHER = "OTHER";
    /** 用户主动忽略岗位但未点选细分原因时的自动占位码（不计入明确原因占比，但参与画像与共同排雷词分析） */
    public static final String REASON_UNSPECIFIED = "UNSPECIFIED";
    private static final long UNDO_REVOKE_WINDOW_MINUTES = 15L;

    public static final String SUGGEST_RAISE_HARD_FLOOR = "RAISE_HARD_FLOOR";
    public static final String SUGGEST_ADD_EXCLUDE_KEYWORD = "ADD_EXCLUDE_KEYWORD";
    public static final String SUGGEST_ENABLE_OUTSOURCE_VETO = "ENABLE_OUTSOURCE_VETO";
    public static final String SUGGEST_INFO = "INFO";

    private static final int MIN_ROLE_MISMATCH_NEGATIVES = 8;
    private static final int MIN_BACKGROUND_JOBS = 10;
    private static final int MIN_CANDIDATE_NEG_HITS = 3;
    private static final double MIN_CONTRAST_LIFT = 2.0;
    private static final double MAX_BACKGROUND_RATE = 0.20;
    private static final int MIN_THRESHOLD_MISMATCH_HITS = 5;

    private static final Map<String, String> REASON_LABELS = new LinkedHashMap<>();
    static {
        REASON_LABELS.put(REASON_SALARY_LOW, "薪资偏低 / 福利不及预期");
        REASON_LABELS.put(REASON_ROLE_MISMATCH, "岗位方向或技能不符");
        REASON_LABELS.put(REASON_LOCATION_BAD, "城市或通勤不合适");
        REASON_LABELS.put(REASON_COMPANY_RISK, "公司性质 / 外包 / 避坑");
        REASON_LABELS.put(REASON_THRESHOLD_MISMATCH, "学历或经验门槛不符");
        REASON_LABELS.put(REASON_OTHER, "其他原因");
    }

    /** 常见非技能型拒岗高频特征短词（0-Key 本地兜底候选，最终统一经真实排雷匹配器核验；避免放“高压/低压”等跨行业多义短词） */
    private static final List<String> COMMON_PITFALL_TERMS = List.of(
            "高压电工", "低压电工", "高压配电", "高压入网", "高低压", "高压设备", "弱电", "强电", "电工证", "登高", "高处作业", "特种作业",
            "视频监控", "安防监控", "门禁", "消防", "机房", "驻场", "出差", "外派", "倒班", "夜班",
            "三班倒", "两班倒", "轮班", "值班", "单休", "大小周", "电销", "电话销售", "网销", "地推",
            "客服", "售后", "物业", "搬运", "装卸", "司机", "驾驶证", "自带车", "培训贷", "招生",
            "课程顾问", "催收", "保险代理", "房产中介", "劳务派遣", "外包", "驻外", "出国", "销售"
    );

    /** 跨行业高歧义短词（统一禁止系统自动推荐为排雷词，仍允许用户按需手动添加） */
    private static final Set<String> AMBIGUOUS_AUTO_SUGGEST_TERMS = Set.of("高压", "低压");

    /** 岗位标签中常见的福利/通用属性停用词，避免被误提为排雷建议 */
    private static final Set<String> LABEL_STOP_WORDS = Set.of(
            "五险一金", "六险一金", "双休", "周末双休", "年底双薪", "年终奖", "绩效奖金", "全勤奖",
            "带薪年假", "补充医疗保险", "定期体检", "员工旅游", "节日福利", "股票期权", "餐补", "房补",
            "交通补助", "通讯补贴", "高温补贴", "加班补助", "包吃", "包住", "包吃包住", "免费班车",
            "弹性工作", "岗位晋升", "技能培训", "专业培训", "不限", "经验不限", "学历不限", "无需经验",
            "全职", "兼职", "实习", "校招", "社招", "应届生", "在校生", "大专", "本科", "硕士", "博士",
            "高中", "中专", "中技", "初中", "1年以内", "1-3年", "3-5年", "5-10年", "10年以上",
            "急聘", "急招", "直招", "平台推荐", "高回复率", "高薪", "待遇优厚", "氛围好", "大平台"
    );

    private final JobFeedbackMapper feedbackMapper;
    private final PlatformJobAdapterRegistry adapterRegistry;
    private final PreferenceProfileService preferenceProfileService;
    private final JobTrackService jobTrackService;

    @Autowired(required = false)
    private StarredJobService starredJobService;

    @Autowired(required = false)
    private JobApplicationTrackerMapper applicationTrackerMapper;

    @Autowired(required = false)
    private BossService bossService;

    @Autowired
    public JobFeedbackService(
            @Autowired(required = false) JobFeedbackMapper feedbackMapper,
            @Autowired(required = false) PlatformJobAdapterRegistry adapterRegistry,
            @Autowired(required = false) PreferenceProfileService preferenceProfileService,
            @Autowired(required = false) JobTrackService jobTrackService
    ) {
        this.feedbackMapper = feedbackMapper;
        this.adapterRegistry = adapterRegistry;
        this.preferenceProfileService = preferenceProfileService;
        this.jobTrackService = jobTrackService;
    }

    public void setProtectionServicesForTesting(
            StarredJobService starredJobService,
            JobApplicationTrackerMapper applicationTrackerMapper
    ) {
        this.starredJobService = starredJobService;
        this.applicationTrackerMapper = applicationTrackerMapper;
    }

    public void setBossServiceForTesting(BossService bossService) {
        this.bossService = bossService;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FeedbackRecordRequest {
        private Long feedbackId;
        private String platform;
        private Long jobId;
        private String jobKey;
        private Long trackId;
        private String actionType;
        private String reasonCode;
        private String reasonNote;
        private String companyName;
        private String jobName;
        /** 为 true 或指定 feedbackId 时仅原地更新现有反馈，严禁在撤销后回写新记录 */
        private boolean updateOnly;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BatchFeedbackRecordRequest {
        private String platform;
        private List<Long> feedbackIds;
        private List<Long> jobIds;
        private Long trackId;
        private String actionType;
        private String reasonCode;
        private String reasonNote;
        /** 为 true 或指定 feedbackIds 时仅原地更新现有反馈，严禁在撤销后回写新记录 */
        private boolean updateOnly;
    }

    public record BatchFeedbackResult(List<Long> feedbackIds, int savedCount, int failedCount) {
        public static BatchFeedbackResult empty() {
            return new BatchFeedbackResult(List.of(), 0, 0);
        }
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReasonStatDto {
        private String code;
        private String label;
        private int count;
        private double share;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NameCountDto {
        private String name;
        private int count;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TuningSuggestionDto {
        private String id;
        private String title;
        private String detail;
        private String actionType;
        private String suggestedValue;
        private String actionLabel;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FeedbackInsightsDto {
        private int days;
        private Long trackId;
        private int totalCount;
        private int ignoreCount;
        private int blacklistCount;
        private int unclassifiedCount;
        private List<ReasonStatDto> reasonDistribution;
        private List<NameCountDto> topIndustries;
        private List<NameCountDto> topScales;
        private List<NameCountDto> salaryBands;
        private List<TuningSuggestionDto> suggestions;
    }

    public static String normalizeReasonCode(String raw) {
        if (raw == null || raw.isBlank()) return REASON_OTHER;
        String up = raw.trim().toUpperCase(Locale.ROOT);
        if (REASON_UNSPECIFIED.equals(up)) return REASON_UNSPECIFIED;
        return REASON_LABELS.containsKey(up) ? up : REASON_OTHER;
    }

    public static boolean isExplicitReason(String raw) {
        return !REASON_UNSPECIFIED.equals(normalizeReasonCode(raw));
    }

    public static String reasonLabel(String code) {
        String normalized = normalizeReasonCode(code);
        if (REASON_UNSPECIFIED.equals(normalized)) return "未标原因";
        return REASON_LABELS.getOrDefault(normalized, "其他原因");
    }

    public static String normalizeActionType(String raw) {
        if (raw != null && ACTION_BLACKLIST_COMPANY.equalsIgnoreCase(raw.trim())) {
            return ACTION_BLACKLIST_COMPANY;
        }
        return ACTION_IGNORE;
    }

    public JobFeedbackEntity recordFeedback(FeedbackRecordRequest req) {
        if (feedbackMapper == null || req == null) return null;
        String platform = safeNormalizePlatform(req.getPlatform());
        String actionType = normalizeActionType(req.getActionType());
        String reasonCode = normalizeReasonCode(req.getReasonCode());
        String reasonNote = clampNullable(req.getReasonNote(), 300);

        // 指定 feedbackId 时严格走仅更新路径：若该记录已被撤销删除，绝不重新插入幽灵反馈
        if (req.getFeedbackId() != null && req.getFeedbackId() > 0) {
            ScoringWriteLock.LOCK.lock();
            try {
                JobFeedbackEntity existing = feedbackMapper.selectById(req.getFeedbackId());
                if (existing == null) return null;
                if (isNonBlank(req.getPlatform()) && !platform.equalsIgnoreCase(existing.getPlatform())) return null;
                if (isNonBlank(req.getActionType()) && !actionType.equalsIgnoreCase(existing.getActionType())) return null;
                if (!REASON_UNSPECIFIED.equals(reasonCode) || !isExplicitReason(existing.getReasonCode())) {
                    existing.setReasonCode(reasonCode);
                }
                if (reasonNote != null) existing.setReasonNote(reasonNote);
                feedbackMapper.updateById(existing);
                return existing;
            } finally {
                ScoringWriteLock.LOCK.unlock();
            }
        }

        CanonicalJob job = resolveCanonicalJob(platform, req.getJobId(), req.getJobKey());
        String jobKey = job != null && isNonBlank(job.getJobKey())
                ? job.getJobKey().trim()
                : (isNonBlank(req.getJobKey()) ? req.getJobKey().trim()
                : (req.getJobId() != null ? platform + ":id:" + req.getJobId()
                : (isNonBlank(req.getCompanyName()) ? "company:" + req.getCompanyName().trim() : "unknown")));

        String companyName = job != null && isNonBlank(job.getCompanyName())
                ? job.getCompanyName().trim() : clampNullable(req.getCompanyName(), 120);
        String jobName = job != null && isNonBlank(job.getJobName())
                ? job.getJobName().trim() : clampNullable(req.getJobName(), 120);
        String industry = job != null ? clampNullable(job.getIndustry(), 80) : null;
        String scale = job != null ? clampNullable(job.getCompanyScale(), 60) : null;
        Double salaryMedianK = resolveSalaryMedianK(job != null ? job.getSalary() : null);

        Long trackId = req.getTrackId() != null && req.getTrackId() > 0 ? req.getTrackId() : null;
        // 在「全部方向」视图操作且岗位仅归属唯一有效求职方向时，自动补全 trackId，减少无方向归属反馈；
        // 若岗位显式记录的多个历史方向均已删除，保留其历史方向 ID，避免退化为 NULL 混入全局无归属统计。
        if (trackId == null && job != null && isNonBlank(job.getTrackIdsJson())) {
            List<Long> ownerTracks = JobTrackService.parseTrackIds(job.getTrackIdsJson());
            if (ownerTracks.size() == 1) {
                trackId = ownerTracks.get(0);
            } else if (ownerTracks.size() > 1 && jobTrackService != null) {
                TrackWorkspaceState ws = inspectTrackWorkspace();
                if (ws.trackScoped()) {
                    List<Long> activeOwners = ownerTracks.stream()
                            .filter(ws.validTrackIds()::contains)
                            .toList();
                    if (activeOwners.size() == 1) {
                        trackId = activeOwners.get(0);
                    } else if (activeOwners.isEmpty()) {
                        trackId = ownerTracks.get(0);
                    }
                }
            }
        }

        LocalDateTime now = LocalDateTime.now();
        ScoringWriteLock.LOCK.lock();
        try {
            // 10 分钟内对同一岗位同一动作补选/改选原因时直接就地更新，避免重复计数
            List<JobFeedbackEntity> recent = feedbackMapper.selectList(
                    new QueryWrapper<JobFeedbackEntity>()
                            .eq("platform", platform)
                            .eq("job_key", jobKey)
                            .eq("action_type", actionType)
                            .eq(trackId != null, "track_id", trackId)
                            .isNull(trackId == null, "track_id")
                            .ge("created_at", now.minusMinutes(10))
                            .orderByDesc("id"));
            if (recent != null && !recent.isEmpty()) {
                JobFeedbackEntity existing = recent.getFirst();
                // 避免后续自动补记的 UNSPECIFIED 覆盖用户已选好的明确原因；明确原因可就地升级 UNSPECIFIED 或改选旧原因
                if (!REASON_UNSPECIFIED.equals(reasonCode) || !isExplicitReason(existing.getReasonCode())) {
                    existing.setReasonCode(reasonCode);
                }
                if (reasonNote != null) existing.setReasonNote(reasonNote);
                if (companyName != null && !isNonBlank(existing.getCompanyName())) existing.setCompanyName(companyName);
                if (jobName != null && !isNonBlank(existing.getJobName())) existing.setJobName(jobName);
                if (industry != null && !isNonBlank(existing.getIndustry())) existing.setIndustry(industry);
                if (scale != null && !isNonBlank(existing.getCompanyScale())) existing.setCompanyScale(scale);
                if (salaryMedianK != null && existing.getSalaryMedianK() == null) existing.setSalaryMedianK(salaryMedianK);
                feedbackMapper.updateById(existing);
                return existing;
            }
            if (req.isUpdateOnly()) {
                return null;
            }

            JobFeedbackEntity entity = new JobFeedbackEntity();
            entity.setPlatform(platform);
            entity.setJobKey(jobKey);
            entity.setSourceRowId(req.getJobId());
            entity.setTrackId(trackId);
            entity.setActionType(actionType);
            entity.setReasonCode(reasonCode);
            entity.setReasonNote(reasonNote);
            entity.setCompanyName(companyName);
            entity.setJobName(jobName);
            entity.setIndustry(industry);
            entity.setCompanyScale(scale);
            entity.setSalaryMedianK(salaryMedianK);
            entity.setCreatedAt(now);
            feedbackMapper.insert(entity);
            return entity;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    /**
     * 批量记录或就地升级一组岗位的忽略/筛选原因反馈（复用单条去重与单方向自动补全规则，单条失败不中断后续，绝不修改岗位 updated_at）。
     */
    public BatchFeedbackResult recordFeedbackBatchDetailed(BatchFeedbackRecordRequest req) {
        if (feedbackMapper == null || req == null) {
            return BatchFeedbackResult.empty();
        }
        String platform = safeNormalizePlatform(req.getPlatform());
        List<Long> savedIds = new ArrayList<>();
        int failedCount = 0;

        // 1. 若传了本批 feedbackIds，严格走按反馈 ID 仅更新路径（已被撤销删除的反馈不会被回写）
        if (req.getFeedbackIds() != null && !req.getFeedbackIds().isEmpty()) {
            Set<Long> uniqueFbIds = new LinkedHashSet<>();
            for (Long fbId : req.getFeedbackIds()) {
                if (fbId != null && fbId > 0) uniqueFbIds.add(fbId);
            }
            for (Long fbId : uniqueFbIds) {
                try {
                    JobFeedbackEntity saved = recordFeedback(FeedbackRecordRequest.builder()
                            .feedbackId(fbId)
                            .platform(platform)
                            .actionType(req.getActionType())
                            .reasonCode(req.getReasonCode())
                            .reasonNote(req.getReasonNote())
                            .updateOnly(true)
                            .build());
                    if (saved != null && saved.getId() != null) {
                        savedIds.add(saved.getId());
                    }
                } catch (Exception e) {
                    failedCount++;
                    log.warn("批量补选筛选原因失败(feedbackId={}): {}", fbId, e.getMessage());
                }
            }
            return new BatchFeedbackResult(savedIds, savedIds.size(), failedCount);
        }

        if (req.getJobIds() == null || req.getJobIds().isEmpty()) {
            return BatchFeedbackResult.empty();
        }
        Set<Long> uniqueIds = new LinkedHashSet<>();
        for (Long id : req.getJobIds()) {
            if (id != null && id > 0) {
                uniqueIds.add(id);
            }
        }
        if (uniqueIds.isEmpty()) {
            return BatchFeedbackResult.empty();
        }
        for (Long jobId : uniqueIds) {
            try {
                // 当平台适配器可用时，跳过库中不存在的无效岗位 ID，避免伪造 platform:id:xxx 反馈
                if (adapterRegistry != null && resolveCanonicalJob(platform, jobId, null) == null) {
                    continue;
                }
                JobFeedbackEntity saved = recordFeedback(FeedbackRecordRequest.builder()
                        .platform(platform)
                        .jobId(jobId)
                        .trackId(req.getTrackId())
                        .actionType(req.getActionType())
                        .reasonCode(req.getReasonCode())
                        .reasonNote(req.getReasonNote())
                        .updateOnly(req.isUpdateOnly())
                        .build());
                if (saved != null) {
                    if (saved.getId() != null) {
                        savedIds.add(saved.getId());
                    }
                }
            } catch (Exception e) {
                failedCount++;
                log.warn("批量写入岗位筛选反馈失败(platform={}, jobId={}): {}", platform, jobId, e.getMessage());
            }
        }
        return new BatchFeedbackResult(savedIds, savedIds.size(), failedCount);
    }

    public int recordFeedbackBatch(BatchFeedbackRecordRequest req) {
        return recordFeedbackBatchDetailed(req).savedCount();
    }

    public int deleteFeedbackByIds(String rawPlatform, Collection<Long> feedbackIds) {
        return deleteFeedbackByIds(rawPlatform, feedbackIds, null);
    }

    /**
     * 按本次忽略操作返回的反馈主键 ID 列表精确撤销，不受时间窗口限制，绝不误删其他求职方向或同业务键其他行记录。
     * 当传入 allowedSourceRowIds 时，仅删除实际完成恢复的岗位行对应反馈，避免部分撤销时误删未恢复行的反馈。
     */
    public int deleteFeedbackByIds(
            String rawPlatform,
            Collection<Long> feedbackIds,
            Collection<Long> allowedSourceRowIds
    ) {
        if (feedbackMapper == null || feedbackIds == null || feedbackIds.isEmpty()) {
            return 0;
        }
        Set<Long> uniqueIds = new LinkedHashSet<>();
        for (Long id : feedbackIds) {
            if (id != null && id > 0) uniqueIds.add(id);
        }
        if (uniqueIds.isEmpty()) {
            return 0;
        }
        Set<Long> scopedRowIds = null;
        if (allowedSourceRowIds != null) {
            scopedRowIds = new LinkedHashSet<>();
            for (Long rowId : allowedSourceRowIds) {
                if (rowId != null && rowId > 0) scopedRowIds.add(rowId);
            }
            if (scopedRowIds.isEmpty()) {
                return 0;
            }
        }
        String platform = safeNormalizePlatform(rawPlatform);
        ScoringWriteLock.LOCK.lock();
        try {
            QueryWrapper<JobFeedbackEntity> qw = new QueryWrapper<JobFeedbackEntity>()
                    .eq("platform", platform)
                    .eq("action_type", ACTION_IGNORE)
                    .in("id", uniqueIds)
                    .in(scopedRowIds != null, "source_row_id", scopedRowIds);
            return feedbackMapper.delete(qw);
        } catch (Exception e) {
            log.warn("按反馈 ID 精确撤销忽略反馈失败: {}", e.getMessage());
            return 0;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public int revokeRecentIgnoreFeedback(String rawPlatform, Collection<Long> jobIds, LocalDateTime since) {
        return revokeRecentIgnoreFeedback(rawPlatform, jobIds, null, since);
    }

    /**
     * 当用户在短时间内手动恢复岗位至在招状态且未携带精确 feedbackId 时，按来源行与求职方向清理近窗口内的忽略反馈，
     * 严禁通过宽泛的 OR job_key 误删其他行或其他求职方向的反馈记录。
     */
    public int revokeRecentIgnoreFeedback(String rawPlatform, Collection<Long> jobIds, Long trackId, LocalDateTime since) {
        if (feedbackMapper == null || jobIds == null || jobIds.isEmpty()) {
            return 0;
        }
        Set<Long> uniqueIds = new LinkedHashSet<>();
        for (Long id : jobIds) {
            if (id != null && id > 0) {
                uniqueIds.add(id);
            }
        }
        if (uniqueIds.isEmpty()) {
            return 0;
        }
        String platform = safeNormalizePlatform(rawPlatform);
        Long scopedTrackId = trackId != null && trackId > 0 ? trackId : null;
        LocalDateTime cutoff = since != null ? since : LocalDateTime.now().minusMinutes(UNDO_REVOKE_WINDOW_MINUTES);
        Set<String> legacyJobKeys = new LinkedHashSet<>();
        for (Long id : uniqueIds) {
            CanonicalJob job = resolveCanonicalJob(platform, id, null);
            if (job != null && isNonBlank(job.getJobKey())) {
                legacyJobKeys.add(job.getJobKey().trim());
            } else {
                legacyJobKeys.add(platform + ":id:" + id);
            }
        }
        ScoringWriteLock.LOCK.lock();
        try {
            QueryWrapper<JobFeedbackEntity> qw = new QueryWrapper<JobFeedbackEntity>()
                    .eq("platform", platform)
                    .eq("action_type", ACTION_IGNORE)
                    .ge("created_at", cutoff)
                    .eq(scopedTrackId != null, "track_id", scopedTrackId)
                    .and(w -> {
                        w.in("source_row_id", uniqueIds);
                        if (!legacyJobKeys.isEmpty()) {
                            // 仅兜底历史 source_row_id 为空的记录，绝不跨行误删 source_row_id 属于其他行的反馈
                            w.or(legacy -> legacy.isNull("source_row_id").in("job_key", legacyJobKeys));
                        }
                    });
            return feedbackMapper.delete(qw);
        } catch (Exception e) {
            log.warn("撤销近期忽略反馈失败: {}", e.getMessage());
            return 0;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public FeedbackInsightsDto getInsights(int rawDays, Long trackId) {
        int days = Math.max(7, Math.min(180, rawDays <= 0 ? 30 : rawDays));
        if (feedbackMapper == null) {
            return emptyInsights(days, trackId);
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime since = now.minusDays(days);
        TrackWorkspaceState trackState = inspectTrackWorkspace();
        boolean multiTrackWorkspace = trackState.multiTrack();

        // 若显式请求的 trackId 已不属于当前有效方向表（已删除方向），直接返回空洞察
        if (trackId != null && trackId > 0
                && trackState.trackScoped()
                && !trackState.validTrackIds().contains(trackId)) {
            return emptyInsights(days, trackId);
        }

        QueryWrapper<JobFeedbackEntity> qw = new QueryWrapper<JobFeedbackEntity>()
                .ge("created_at", since)
                .orderByDesc("created_at");
        if (trackId != null && trackId > 0) {
            if (trackState.trackScoped() || trackState.failed()) {
                // 方向体系启用后严格按 track_id 隔离，不再把 track_id IS NULL 的历史无归属反馈混入指定方向。
                qw.eq("track_id", trackId);
            } else {
                qw.and(w -> w.eq("track_id", trackId).or().isNull("track_id"));
            }
        }
        List<JobFeedbackEntity> rawRows = feedbackMapper.selectList(qw);
        if (rawRows == null || rawRows.isEmpty()) {
            return emptyInsights(days, trackId);
        }

        // 先隔离已删除方向的旧反馈（及指定方向场景下的非本方向/无归属旧记录），再去重，避免已删方向记录覆盖有效方向。
        List<JobFeedbackEntity> scopedRows = filterFeedbackRowsByWorkspace(rawRows, trackId, trackState);
        if (scopedRows.isEmpty()) {
            return emptyInsights(days, trackId);
        }

        // 按 (platform, job_key) 去重，保留最近一次反馈，避免同一岗位重复操作放大计数。
        List<JobFeedbackEntity> rows = deduplicateFeedbackRows(scopedRows);
        if (rows.isEmpty()) {
            return emptyInsights(days, trackId);
        }

        FeedbackAggregate displayAgg = aggregateFeedback(rows);

        List<TuningSuggestionDto> suggestions;
        // 多方向工作区未指定具体 trackId（如全局汇总视图）或方向列表读取失败时，只展示只读统计画像，不生成跨方向混合的可执行调优建议。
        if (trackState.failed() || (multiTrackWorkspace && (trackId == null || trackId <= 0))) {
            suggestions = Collections.emptyList();
        } else {
            Long learningTrackId = (trackId != null && trackId > 0) ? trackId : trackState.singleTrackId();
            List<JobFeedbackEntity> learningRows;
            if (trackState.trackScoped() && learningTrackId != null) {
                if (trackId != null && trackId > 0) {
                    learningRows = rows;
                } else {
                    // 单方向工作区在全局视图下生成调优建议时，严格只学习归属该有效方向的反馈，排除 track_id IS NULL 的旧记录。
                    List<JobFeedbackEntity> ownedRaw = scopedRows.stream()
                            .filter(r -> r != null && learningTrackId.equals(r.getTrackId()))
                            .toList();
                    learningRows = deduplicateFeedbackRows(ownedRaw);
                }
            } else {
                learningRows = rows;
            }

            if (learningRows.isEmpty()) {
                suggestions = Collections.emptyList();
            } else {
                FeedbackAggregate learningAgg = learningRows == rows
                        ? displayAgg
                        : aggregateFeedback(learningRows);
                ProfileLoadResult profileResult = loadProfileWithStatus(learningTrackId);
                suggestions = buildDeterministicSuggestions(
                        days, now, since, learningTrackId, trackState, learningRows,
                        learningAgg.reasonStats(), learningAgg.reasonCounts(),
                        learningAgg.salaryLowSamples(), learningAgg.observedIndustries(),
                        profileResult.profile(), profileResult.failed());
            }
        }

        return FeedbackInsightsDto.builder()
                .days(days)
                .trackId(trackId)
                .totalCount(displayAgg.total())
                .ignoreCount(displayAgg.ignoreCount())
                .blacklistCount(displayAgg.blacklistCount())
                .unclassifiedCount(displayAgg.unclassifiedCount())
                .reasonDistribution(displayAgg.reasonStats())
                .topIndustries(displayAgg.topIndustries())
                .topScales(displayAgg.topScales())
                .salaryBands(displayAgg.salaryBands())
                .suggestions(suggestions)
                .build();
    }

    private record FeedbackAggregate(
            int total,
            int ignoreCount,
            int blacklistCount,
            int unclassifiedCount,
            Map<String, Integer> reasonCounts,
            List<ReasonStatDto> reasonStats,
            List<Double> salaryLowSamples,
            Set<String> observedIndustries,
            List<NameCountDto> topIndustries,
            List<NameCountDto> topScales,
            List<NameCountDto> salaryBands
    ) {}

    private static FeedbackAggregate aggregateFeedback(List<JobFeedbackEntity> rows) {
        int total = rows.size();
        int ignoreCount = 0;
        int blacklistCount = 0;
        int unclassifiedCount = 0;
        Map<String, Integer> reasonCounts = new LinkedHashMap<>();
        for (String code : REASON_LABELS.keySet()) {
            reasonCounts.put(code, 0);
        }
        Map<String, Integer> industryCounts = new HashMap<>();
        Map<String, Integer> scaleCounts = new HashMap<>();
        Map<String, Integer> salaryBandCounts = new LinkedHashMap<>();
        salaryBandCounts.put("≤10K", 0);
        salaryBandCounts.put("10-15K", 0);
        salaryBandCounts.put("15-20K", 0);
        salaryBandCounts.put("20-30K", 0);
        salaryBandCounts.put(">30K", 0);

        List<Double> salaryLowSamples = new ArrayList<>();
        for (JobFeedbackEntity row : rows) {
            if (ACTION_BLACKLIST_COMPANY.equalsIgnoreCase(row.getActionType())) blacklistCount++;
            else ignoreCount++;

            String rc = normalizeReasonCode(row.getReasonCode());
            if (REASON_UNSPECIFIED.equals(rc)) {
                unclassifiedCount++;
            } else {
                reasonCounts.merge(rc, 1, Integer::sum);
            }

            if (isNonBlank(row.getIndustry())) {
                industryCounts.merge(row.getIndustry().trim(), 1, Integer::sum);
            }
            if (isNonBlank(row.getCompanyScale())) {
                scaleCounts.merge(row.getCompanyScale().trim(), 1, Integer::sum);
            }
            if (row.getSalaryMedianK() != null && row.getSalaryMedianK() > 0) {
                double sal = row.getSalaryMedianK();
                String band = sal <= 10.0 ? "≤10K"
                        : sal <= 15.0 ? "10-15K"
                        : sal <= 20.0 ? "15-20K"
                        : sal <= 30.0 ? "20-30K"
                        : ">30K";
                salaryBandCounts.merge(band, 1, Integer::sum);
                if (REASON_SALARY_LOW.equals(rc)) {
                    salaryLowSamples.add(sal);
                }
            }
        }

        // 未标原因样本（UNSPECIFIED）不计入明确原因占比，防止冲淡真实原因分布
        int explicitReasonTotal = Math.max(0, total - unclassifiedCount);
        List<ReasonStatDto> reasonStats = explicitReasonTotal <= 0
                ? List.of()
                : reasonCounts.entrySet().stream()
                        .filter(e -> e.getValue() > 0)
                        .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                        .map(e -> ReasonStatDto.builder()
                                .code(e.getKey())
                                .label(reasonLabel(e.getKey()))
                                .count(e.getValue())
                                .share(Math.round((e.getValue() * 1000.0) / explicitReasonTotal) / 1000.0)
                                .build())
                        .toList();

        List<NameCountDto> topIndustries = topN(industryCounts, 5);
        List<NameCountDto> topScales = topN(scaleCounts, 5);
        List<NameCountDto> salaryBands = salaryBandCounts.entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .map(e -> new NameCountDto(e.getKey(), e.getValue()))
                .toList();

        return new FeedbackAggregate(
                total, ignoreCount, blacklistCount, unclassifiedCount,
                reasonCounts, reasonStats, salaryLowSamples,
                industryCounts.keySet(), topIndustries, topScales, salaryBands
        );
    }

    private static List<JobFeedbackEntity> filterFeedbackRowsByWorkspace(
            List<JobFeedbackEntity> rawRows,
            Long requestedTrackId,
            TrackWorkspaceState trackState
    ) {
        if (rawRows == null || rawRows.isEmpty()) return Collections.emptyList();
        if (!trackState.trackScoped()) {
            return rawRows;
        }
        List<JobFeedbackEntity> out = new ArrayList<>(rawRows.size());
        for (JobFeedbackEntity row : rawRows) {
            if (row == null) continue;
            Long rowTrackId = row.getTrackId();
            if (requestedTrackId != null && requestedTrackId > 0) {
                if (requestedTrackId.equals(rowTrackId)) {
                    out.add(row);
                }
            } else {
                // 全局统计剔除指向已删除方向的旧反馈；无方向归属记录仅保留于只读统计，学习阶段再严格排除。
                if (rowTrackId == null || trackState.validTrackIds().contains(rowTrackId)) {
                    out.add(row);
                }
            }
        }
        return out;
    }

    private List<TuningSuggestionDto> buildDeterministicSuggestions(
            int days,
            LocalDateTime now,
            LocalDateTime since,
            Long trackId,
            TrackWorkspaceState trackState,
            List<JobFeedbackEntity> dedupedRows,
            List<ReasonStatDto> reasonStats,
            Map<String, Integer> reasonCounts,
            List<Double> salaryLowSamples,
            Set<String> observedIndustries,
            PreferenceProfileDto profile,
            boolean profileLoadFailed
    ) {
        List<TuningSuggestionDto> out = new ArrayList<>();
        Integer currentFloor = profile != null ? profile.getHardFloorSalaryK() : null;
        boolean outsourceVetoOn = profile != null && profile.getHardVetoRules() != null
                && profile.getHardVetoRules().isVetoOutsource();

        // 建议 1：因薪资偏低多次忽略 -> 建议提高硬底薪
        int salaryLowCount = reasonCounts.getOrDefault(REASON_SALARY_LOW, 0);
        if (salaryLowCount >= 3 && !salaryLowSamples.isEmpty()) {
            List<Double> sortedLow = new ArrayList<>(salaryLowSamples);
            Collections.sort(sortedLow);
            int p75Idx = Math.min(sortedLow.size() - 1, (int) Math.floor(sortedLow.size() * 0.75));
            int rejectedCapK = Math.max(1, (int) Math.round(sortedLow.get(p75Idx)));
            int suggestedFloor = Math.min(200, rejectedCapK + 1);
            if (currentFloor == null || suggestedFloor > currentFloor) {
                out.add(TuningSuggestionDto.builder()
                        .id("raise-hard-floor-" + suggestedFloor)
                        .title("提高最低可接受底薪至 " + suggestedFloor + "K")
                        .detail(String.format("近 %d 天因「薪资偏低」忽略 %d 个岗位（多数 ≤ %dK），调高硬底薪可直接在初筛过滤低薪岗。",
                                days, salaryLowCount, rejectedCapK))
                        .actionType(SUGGEST_RAISE_HARD_FLOOR)
                        .suggestedValue(String.valueOf(suggestedFloor))
                        .actionLabel("一键调至 " + suggestedFloor + "K")
                        .build());
            }
        }

        // 建议 2：多次因公司避坑忽略/拉黑 -> 开启外包红线（不再按行业直接建议排雷词）
        int companyRiskCount = reasonCounts.getOrDefault(REASON_COMPANY_RISK, 0);
        if (companyRiskCount >= 2 && !outsourceVetoOn && out.size() < 3) {
            out.add(TuningSuggestionDto.builder()
                    .id("enable-outsource-veto")
                    .title("开启「外包 / 驻场一票否决」红线")
                    .detail(String.format("近 %d 天因「公司性质 / 外包 / 避坑」拒绝了 %d 个岗位，开启外包红线后系统会自动将外包/驻场降档沉底。",
                            days, companyRiskCount))
                    .actionType(SUGGEST_ENABLE_OUTSOURCE_VETO)
                    .suggestedValue("true")
                    .actionLabel("一键开启外包红线")
                    .build());
        }

        // 建议 3：基于「岗位方向或技能不符」及未标原因的主动忽略样本，经三样本对比与真实排雷匹配器核验后推荐特征排雷词（最多 2 条）
        long keywordNegativeCount = dedupedRows.stream()
                .filter(JobFeedbackService::isEligibleForKeywordAnalysis)
                .count();
        if (!profileLoadFailed && profile != null && keywordNegativeCount >= MIN_ROLE_MISMATCH_NEGATIVES && out.size() < 3) {
            int maxKwSlots = Math.min(2, 3 - out.size());
            out.addAll(buildRoleMismatchKeywordSuggestions(
                    days, now, since, trackId, trackState, dedupedRows, observedIndustries, profile, maxKwSlots));
        }

        // 建议 4：学历或经验门槛高频不符 -> 仅温和提醒核对筛选（不直接一键开启严格学历一票否决）
        int thresholdCount = reasonCounts.getOrDefault(REASON_THRESHOLD_MISMATCH, 0);
        if (thresholdCount >= MIN_THRESHOLD_MISMATCH_HITS && isTopTwoReason(reasonStats, REASON_THRESHOLD_MISMATCH) && out.size() < 3) {
            out.add(TuningSuggestionDto.builder()
                    .id("review-threshold-mismatch")
                    .title("建议核对学历与经验筛选门槛")
                    .detail(String.format("近 %d 天因「学历或经验门槛不符」忽略了 %d 个岗位，可前往「薪资与筛选」检查岗位学历筛选、经验筛选及本人学历设置。",
                            days, thresholdCount))
                    .actionType(SUGGEST_INFO)
                    .suggestedValue("filters")
                    .actionLabel("前往核对筛选")
                    .build());
        }

        // 建议 5（兜底提示）：通勤/地点高频不符
        int locBadCount = reasonCounts.getOrDefault(REASON_LOCATION_BAD, 0);
        if (locBadCount >= 3 && out.size() < 3) {
            out.add(TuningSuggestionDto.builder()
                    .id("review-districts")
                    .title("建议收紧目标城市或意向商圈")
                    .detail(String.format("近 %d 天因「城市或通勤不合适」忽略了 %d 个岗位，可在上方补充精准意向商圈或调高「通勤与地点」权重。",
                            days, locBadCount))
                    .actionType(SUGGEST_INFO)
                    .suggestedValue("filters")
                    .actionLabel("前往上方调整")
                    .build());
        }

        return out.size() > 3 ? out.subList(0, 3) : out;
    }

    private record JobTextSample(CanonicalJob job, List<String> labels, String metaHaystackLower, String jdLower) {}

    private record CandidateEvaluation(
            String term,
            int negHits,
            int bgHits,
            double negRate,
            double bgRate,
            double lift,
            List<String> affectedTitles
    ) {}

    private List<TuningSuggestionDto> buildRoleMismatchKeywordSuggestions(
            int days,
            LocalDateTime now,
            LocalDateTime since,
            Long trackId,
            TrackWorkspaceState trackState,
            List<JobFeedbackEntity> dedupedRows,
            Set<String> observedIndustries,
            PreferenceProfileDto profile,
            int maxSuggestions
    ) {
        if (adapterRegistry == null || maxSuggestions <= 0) {
            return Collections.emptyList();
        }

        Set<String> candidateNegativeCompositeKeys = new LinkedHashSet<>();
        Set<String> unspecifiedNegativeCompositeKeys = new HashSet<>();
        Set<String> feedbackPlatforms = new LinkedHashSet<>();
        for (JobFeedbackEntity row : dedupedRows) {
            if (!isEligibleForKeywordAnalysis(row)) continue;
            if (!isNonBlank(row.getJobKey())) continue;
            String plat = safeNormalizePlatform(row.getPlatform());
            String ck = compositeKey(plat, row.getJobKey());
            feedbackPlatforms.add(plat);
            candidateNegativeCompositeKeys.add(ck);
            if (REASON_UNSPECIFIED.equals(normalizeReasonCode(row.getReasonCode()))) {
                unspecifiedNegativeCompositeKeys.add(ck);
            }
        }
        if (candidateNegativeCompositeKeys.size() < MIN_ROLE_MISMATCH_NEGATIVES) {
            return Collections.emptyList();
        }

        // 正向保护与受影响统计必须覆盖当前方向全部相关平台（防止在智联拒岗、在 Boss 收藏被跨平台误伤）；
        // 任一依赖数据读取异常时，本轮必须 Fail-Closed 停止生成排雷词建议，绝不将未知状态描述为零误伤。
        LinkedHashMap<String, PlatformJobAdapter> adaptersByPlatform = resolveRelatedAdapters(trackId, feedbackPlatforms, trackState);
        if (adaptersByPlatform == null || adaptersByPlatform.isEmpty()) {
            return Collections.emptyList();
        }

        Set<String> trackedPositiveKeys = loadTrackedPositiveCompositeKeys(trackId, trackState);
        if (trackedPositiveKeys == null) {
            return Collections.emptyList();
        }
        List<JobTextSample> negativePool = new ArrayList<>();
        List<JobTextSample> positivePool = new ArrayList<>();
        List<JobTextSample> backgroundPool = new ArrayList<>();

        for (Map.Entry<String, PlatformJobAdapter> entry : adaptersByPlatform.entrySet()) {
            String platform = entry.getKey();
            PlatformJobAdapter adapter = entry.getValue();
            List<CanonicalJob> jobs;
            try {
                jobs = adapter.listAllJobs();
            } catch (Exception e) {
                log.warn("读取平台 {} 岗位失败，为避免正向保护漏检已暂停本轮排雷词建议: {}", platform, e.getMessage());
                return Collections.emptyList();
            }
            if (jobs == null || jobs.isEmpty()) continue;

            Set<String> starredKeys = Collections.emptySet();
            if (starredJobService != null) {
                try {
                    Map<String, LocalDateTime> starMap = starredJobService.loadStarredTimeMap(platform);
                    if (starMap != null) starredKeys = starMap.keySet();
                } catch (Exception e) {
                    log.warn("读取平台 {} 收藏保护数据失败，为避免正向保护漏检已暂停本轮排雷词建议: {}", platform, e.getMessage());
                    return Collections.emptyList();
                }
            }

            for (CanonicalJob job : jobs) {
                if (job == null || !isNonBlank(job.getJobKey())) continue;
                // 已删除求职方向的历史孤儿岗一律隔离，不参与当前方向负样本、背景池或正向保护计算
                if (trackState.trackScoped()
                        && JobTrackService.isOrphanedDeletedTrackJob(job.getTrackIdsJson(), trackState.validTrackIds())) {
                    continue;
                }
                String key = job.getJobKey().trim();
                String ck = compositeKey(platform, key);
                boolean inTrack = belongsToTrack(job, trackId, trackState.trackScoped());

                boolean isPositiveProtected = starredKeys.contains(key)
                        || CanonicalJob.isPlatformFavorite(job.getIsPlatformFavorite(), job.getSourceType())
                        || isDeliveredJob(job)
                        || trackedPositiveKeys.contains(ck);

                // 正向保护样本跨全相关平台生效：只要当前方向可见或属于用户已收藏/已投递/已跟进，均受零误伤保护。
                if (isPositiveProtected && (inTrack || trackId == null || trackId <= 0 || !hasExplicitOtherTrack(job, trackId))) {
                    positivePool.add(toJobTextSample(job));
                    continue;
                }

                if (!inTrack) continue;

                if (candidateNegativeCompositeKeys.contains(ck)) {
                    // 已撤销忽略恢复至在招状态的岗位不再作为有效负样本。
                    if (isStillIgnoredOrClosed(job)) {
                        negativePool.add(toJobTextSample(job));
                    }
                    continue;
                }

                if (isActiveBackgroundJob(job, since, now, profile)) {
                    backgroundPool.add(toJobTextSample(job));
                }
            }
        }

        if (negativePool.size() < MIN_ROLE_MISMATCH_NEGATIVES || backgroundPool.size() < MIN_BACKGROUND_JOBS) {
            return Collections.emptyList();
        }

        BossService.BlacklistSnapshot globalBlacklist = loadGlobalBlacklistForSuggestions();
        Set<String> whitelistLower = buildUserProtectedTermsLower(profile, observedIndustries, globalBlacklist);
        List<String> userCoreAndRoleLower = buildUserRoleAndSkillLowerList(profile);
        List<String> activeExcludeRules = buildActiveExcludeRules(profile, globalBlacklist);
        List<String> titleExcludeRules = collectGlobalTitleExcludeRules(globalBlacklist);
        List<String> contentExcludeRules = collectGlobalContentExcludeRules(globalBlacklist);
        List<String> trackExcludeRules = collectTrackExcludeRules(profile);

        // 先剔除已被当前方向扣分提醒词或全局职位/正文黑名单覆盖的负样本（不含公司/招聘者黑名单），
        // 避免已被封禁的一簇岗位（如 NPU/DPU）继续把共现泛词顶上调优建议。
        List<JobTextSample> uncoveredNegatives = new ArrayList<>(negativePool.size());
        for (JobTextSample neg : negativePool) {
            if (!isCoveredByActiveJobRules(neg, titleExcludeRules, contentExcludeRules, trackExcludeRules)) {
                uncoveredNegatives.add(neg);
            }
        }
        if (uncoveredNegatives.size() < MIN_ROLE_MISMATCH_NEGATIVES) {
            return Collections.emptyList();
        }
        negativePool = uncoveredNegatives;

        // 同步筛选尚未被现有职位/正文规则覆盖的在招样本，分子分母同口径并守住最小对照样本门槛
        List<JobTextSample> uncoveredBackground = new ArrayList<>(backgroundPool.size());
        for (JobTextSample bg : backgroundPool) {
            if (!isCoveredByActiveJobRules(bg, titleExcludeRules, contentExcludeRules, trackExcludeRules)) {
                uncoveredBackground.add(bg);
            }
        }
        if (uncoveredBackground.size() < MIN_BACKGROUND_JOBS) {
            return Collections.emptyList();
        }
        backgroundPool = uncoveredBackground;

        // 从有效未覆盖负样本中提取候选词（岗位原生标签先按统一标签规则拆分再逐词验证，确保推荐核验与落库评分完全一致）。
        Map<String, String> candidatesByLower = new LinkedHashMap<>();
        List<CrossIndustrySkillCatalog.SkillDefinition> activeSkills = CrossIndustrySkillCatalog.activeSkills();
        for (JobTextSample neg : negativePool) {
            for (String splitLabel : PreferenceProfileService.splitAndCleanTagList(neg.labels())) {
                String clean = cleanCandidateTerm(splitLabel);
                if (clean != null && !isBlockedCandidate(clean, whitelistLower, userCoreAndRoleLower, activeExcludeRules)) {
                    candidatesByLower.putIfAbsent(clean.toLowerCase(Locale.ROOT), clean);
                }
            }
            for (String pitfall : COMMON_PITFALL_TERMS) {
                for (String splitPitfall : PreferenceProfileService.splitAndCleanTagList(List.of(pitfall))) {
                    if (matchesTrackExcludeSample(neg, splitPitfall)
                            && !isBlockedCandidate(splitPitfall, whitelistLower, userCoreAndRoleLower, activeExcludeRules)) {
                        candidatesByLower.putIfAbsent(splitPitfall.toLowerCase(Locale.ROOT), splitPitfall);
                    }
                }
            }
            for (CrossIndustrySkillCatalog.SkillDefinition skill : activeSkills) {
                String rawCanon = skill.canonical();
                if (rawCanon == null || rawCanon.isBlank()) continue;
                for (String canon : PreferenceProfileService.splitAndCleanTagList(List.of(rawCanon))) {
                    if (canon.length() < 2 || canon.length() > 14) continue;
                    if (matchesTrackExcludeSample(neg, canon)
                            && !isBlockedCandidate(canon, whitelistLower, userCoreAndRoleLower, activeExcludeRules)) {
                        candidatesByLower.putIfAbsent(canon.toLowerCase(Locale.ROOT), canon);
                    }
                }
            }
        }

        if (candidatesByLower.isEmpty()) {
            return Collections.emptyList();
        }

        int negTotal = negativePool.size();
        int bgTotal = backgroundPool.size();
        List<CandidateEvaluation> qualified = new ArrayList<>();

        for (String term : candidatesByLower.values()) {
            int negHits = 0;
            for (JobTextSample neg : negativePool) {
                if (matchesTrackExcludeSample(neg, term)) {
                    negHits++;
                }
            }
            if (negHits < MIN_CANDIDATE_NEG_HITS) continue;

            boolean hitsPositive = false;
            for (JobTextSample pos : positivePool) {
                if (matchesTrackExcludeSample(pos, term)) {
                    hitsPositive = true;
                    break;
                }
            }
            if (hitsPositive) continue;

            int bgHits = 0;
            List<String> sampleTitles = new ArrayList<>(2);
            for (JobTextSample bg : backgroundPool) {
                if (matchesTrackExcludeSample(bg, term)) {
                    bgHits++;
                    if (sampleTitles.size() < 2 && isNonBlank(bg.job().getJobName())) {
                        String title = bg.job().getJobName().trim();
                        if (!sampleTitles.contains(title)) {
                            sampleTitles.add(title);
                        }
                    }
                }
            }

            double negRate = (double) negHits / negTotal;
            double bgRate = (double) bgHits / bgTotal;
            if (bgRate > MAX_BACKGROUND_RATE) continue;
            if (negRate < bgRate * MIN_CONTRAST_LIFT) continue;

            double lift = (negRate + 0.01) / (bgRate + 0.01);
            qualified.add(new CandidateEvaluation(term, negHits, bgHits, negRate, bgRate, lift, sampleTitles));
        }

        if (qualified.isEmpty()) {
            return Collections.emptyList();
        }

        qualified.sort(Comparator
                .comparingInt(CandidateEvaluation::negHits).reversed()
                .thenComparing(Comparator.comparingDouble(CandidateEvaluation::lift).reversed())
                .thenComparing(Comparator.comparingInt((CandidateEvaluation c) -> c.term().length()).reversed()));

        List<TuningSuggestionDto> results = new ArrayList<>();
        List<String> chosenLower = new ArrayList<>();
        for (CandidateEvaluation eval : qualified) {
            if (results.size() >= maxSuggestions) break;
            String termLower = eval.term().toLowerCase(Locale.ROOT);
            boolean overlapsChosen = chosenLower.stream()
                    .anyMatch(prev -> prev.contains(termLower) || termLower.contains(prev));
            if (overlapsChosen) continue;
            chosenLower.add(termLower);

            String impactPart;
            if (eval.bgHits() == 0) {
                impactPart = "当前在招岗位中暂无受影响岗位，已收藏及已投递岗位均未命中。";
            } else if (!eval.affectedTitles().isEmpty()) {
                impactPart = String.format("当前在招岗位中有 %d 个会受影响（如：%s），已收藏及已投递岗位均未命中。",
                        eval.bgHits(), String.join("、", eval.affectedTitles()));
            } else {
                impactPart = String.format("当前在招岗位中有 %d 个会受影响，已收藏及已投递岗位均未命中。", eval.bgHits());
            }

            boolean includesUnspecifiedNegatives = negativePool.stream().anyMatch(sample ->
                    sample.job() != null && isNonBlank(sample.job().getJobKey())
                            && unspecifiedNegativeCompositeKeys.contains(
                            compositeKey(safeNormalizePlatform(sample.job().getPlatform()), sample.job().getJobKey())));
            String leadPart = includesUnspecifiedNegatives
                    ? String.format("近 %d 天忽略的 %d 个岗位中，有 %d 个提到「%s」；%s",
                            days, negTotal, eval.negHits(), eval.term(), impactPart)
                    : String.format("近 %d 天因「岗位方向或技能不符」忽略的 %d 个岗位中，有 %d 个提到「%s」；%s",
                            days, negTotal, eval.negHits(), eval.term(), impactPart);

            results.add(TuningSuggestionDto.builder()
                    .id("exclude-content-" + eval.term())
                    .title("考虑将「" + eval.term() + "」加入扣分提醒词")
                    .detail(leadPart)
                    .actionType(SUGGEST_ADD_EXCLUDE_KEYWORD)
                    .suggestedValue(eval.term())
                    .actionLabel("加入扣分提醒词")
                    .build());
        }
        return results;
    }

    private LinkedHashMap<String, PlatformJobAdapter> resolveRelatedAdapters(
            Long trackId,
            Set<String> feedbackPlatforms,
            TrackWorkspaceState trackState
    ) {
        LinkedHashMap<String, PlatformJobAdapter> map = new LinkedHashMap<>();
        List<PlatformJobAdapter> registered;
        try {
            registered = adapterRegistry.listAllAdapters();
        } catch (Exception e) {
            log.warn("读取已注册平台适配器列表失败，已暂停本轮排雷词建议: {}", e.getMessage());
            return null;
        }
        if (registered != null && !registered.isEmpty()) {
            for (PlatformJobAdapter adapter : registered) {
                if (adapter != null && isNonBlank(adapter.platform())) {
                    map.putIfAbsent(safeNormalizePlatform(adapter.platform()), adapter);
                }
            }
        }
        // 兼容仅 stub find(platform) 的单测场景，并补齐当前轨道配置平台
        Set<String> extraPlatforms = new LinkedHashSet<>(feedbackPlatforms);
        if (trackId != null && trackId > 0 && jobTrackService != null) {
            JobTrackEntity cachedTrack = trackState != null ? trackState.tracksById().get(trackId) : null;
            if (cachedTrack != null) {
                extraPlatforms.addAll(JobTrackService.resolveStoredPlatforms(cachedTrack.getPlatformsJson()));
            } else {
                try {
                    JobTrackEntity track = jobTrackService.listTrackEntities().stream()
                            .filter(t -> trackId.equals(t.getId()))
                            .findFirst()
                            .orElse(null);
                    if (track != null) {
                        extraPlatforms.addAll(JobTrackService.resolveStoredPlatforms(track.getPlatformsJson()));
                    }
                } catch (Exception e) {
                    log.warn("读取求职方向 {} 关联平台配置失败，为避免正向保护漏检已暂停本轮排雷词建议: {}", trackId, e.getMessage());
                    return null;
                }
            }
        }
        for (String p : extraPlatforms) {
            String norm = safeNormalizePlatform(p);
            if (!map.containsKey(norm)) {
                Optional<PlatformJobAdapter> found = adapterRegistry.find(norm);
                if (found.isEmpty()) {
                    log.warn("相关平台 {} 适配器缺失，为避免正向保护漏检已暂停本轮排雷词建议", norm);
                    return null;
                }
                map.put(norm, found.get());
            }
        }
        return map;
    }

    private Set<String> loadTrackedPositiveCompositeKeys(Long trackId, TrackWorkspaceState trackState) {
        if (applicationTrackerMapper == null) return Collections.emptySet();
        try {
            QueryWrapper<JobApplicationTrackerEntity> qw = new QueryWrapper<JobApplicationTrackerEntity>()
                    .select("platform", "job_key", "track_id")
                    .isNull("removed_at");
            List<JobApplicationTrackerEntity> tracked = applicationTrackerMapper.selectList(qw);
            if (tracked == null || tracked.isEmpty()) return Collections.emptySet();
            Set<String> keys = new HashSet<>();
            for (JobApplicationTrackerEntity item : tracked) {
                if (item == null || !isNonBlank(item.getJobKey())) continue;
                Long itemTrackId = item.getTrackId();
                if (itemTrackId != null && trackState != null && trackState.trackScoped()
                        && !trackState.validTrackIds().contains(itemTrackId)) {
                    continue;
                }
                if (trackId != null && trackId > 0 && itemTrackId != null && !trackId.equals(itemTrackId)) {
                    continue;
                }
                keys.add(compositeKey(safeNormalizePlatform(item.getPlatform()), item.getJobKey()));
            }
            return keys;
        } catch (Exception e) {
            log.warn("读取投后跟进正向保护样本失败，为避免正向保护漏检已暂停本轮排雷词建议: {}", e.getMessage());
            return null;
        }
    }

    private record TrackWorkspaceState(
            boolean trackScoped,
            boolean multiTrack,
            Long singleTrackId,
            Set<Long> validTrackIds,
            Map<Long, JobTrackEntity> tracksById,
            boolean failed
    ) {}

    private TrackWorkspaceState inspectTrackWorkspace() {
        if (jobTrackService == null) {
            return new TrackWorkspaceState(false, false, null, Set.of(), Map.of(), false);
        }
        try {
            List<JobTrackEntity> tracks = jobTrackService.listTrackEntities();
            if (tracks == null || tracks.isEmpty()) {
                return new TrackWorkspaceState(false, false, null, Set.of(), Map.of(), false);
            }
            LinkedHashSet<Long> validIds = new LinkedHashSet<>();
            Map<Long, JobTrackEntity> byId = new LinkedHashMap<>();
            for (JobTrackEntity t : tracks) {
                if (t != null && t.getId() != null && t.getId() > 0) {
                    validIds.add(t.getId());
                    byId.put(t.getId(), t);
                }
            }
            if (validIds.isEmpty()) {
                return new TrackWorkspaceState(false, false, null, Set.of(), Map.of(), false);
            }
            boolean multi = validIds.size() > 1;
            Long singleId = validIds.size() == 1 ? validIds.iterator().next() : null;
            return new TrackWorkspaceState(true, multi, singleId, Set.copyOf(validIds), Map.copyOf(byId), false);
        } catch (Exception e) {
            log.warn("读取求职方向列表失败，为避免跨方向串扰已暂停本轮调优建议: {}", e.getMessage());
            return new TrackWorkspaceState(false, false, null, Set.of(), Map.of(), true);
        }
    }

    private static List<JobFeedbackEntity> deduplicateFeedbackRows(List<JobFeedbackEntity> rows) {
        Map<String, JobFeedbackEntity> latestByJob = new LinkedHashMap<>();
        int fallbackIdx = 0;
        for (JobFeedbackEntity row : rows) {
            if (row == null) continue;
            String key = isNonBlank(row.getJobKey())
                    ? compositeKey(safeNormalizePlatform(row.getPlatform()), row.getJobKey())
                    : ("anon:" + (row.getId() != null ? row.getId() : ("idx-" + fallbackIdx++)));
            latestByJob.putIfAbsent(key, row);
        }
        return new ArrayList<>(latestByJob.values());
    }

    private static JobTextSample toJobTextSample(CanonicalJob job) {
        List<String> labels = PreScreenScoringService.parseStringList(job.getJobLabels());
        String metaHaystack = PreScreenScoringService.buildExcludeHaystack(
                job.getCompanyName(), job.getJobName(), null, job.getIndustry(), labels);
        String jdLower = job.getJobDescription() == null ? "" : job.getJobDescription().trim().toLowerCase(Locale.ROOT);
        return new JobTextSample(job, labels, metaHaystack, jdLower);
    }

    private static boolean belongsToTrack(CanonicalJob job, Long trackId, boolean trackScoped) {
        if (trackId == null || trackId <= 0) {
            return !trackScoped;
        }
        List<Long> ids = JobTrackService.parseTrackIds(job.getTrackIdsJson());
        if (ids.isEmpty()) {
            // 方向体系启用后，无 track_ids_json 的历史无归属旧岗位不再混入按方向学习样本
            return !trackScoped;
        }
        return ids.contains(trackId);
    }

    private static boolean hasExplicitOtherTrack(CanonicalJob job, Long trackId) {
        if (trackId == null || trackId <= 0) return false;
        List<Long> ids = JobTrackService.parseTrackIds(job.getTrackIdsJson());
        return !ids.isEmpty() && !ids.contains(trackId);
    }

    private static boolean isDeliveredJob(CanonicalJob job) {
        String status = job.getDeliveryStatus();
        if (!isNonBlank(status)) return false;
        String trimmed = status.trim();
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if ("未投递".equals(trimmed) || "NOT_DELIVERED".equals(upper) || "NONE".equals(upper)
                || "FAILED".equals(upper) || trimmed.contains("失败")) {
            return false;
        }
        return trimmed.contains("已投") || trimmed.contains("已打招呼") || trimmed.contains("已沟通")
                || trimmed.contains("成功") || "DELIVERED".equals(upper) || "SENT".equals(upper);
    }

    private static boolean isStillIgnoredOrClosed(CanonicalJob job) {
        if (job == null) return false;
        BossJobDataEntity view = job.toScoringView();
        if (BossService.isUserIgnored(view) || BossService.isPlatformClosed(view) || job.getClosedAt() != null) {
            return true;
        }
        String obs = job.getObservationStatus() != null ? job.getObservationStatus().trim().toUpperCase(Locale.ROOT) : "";
        if (BossService.OBS_IGNORED.equals(obs)
                || BossService.OBS_CLOSED_CONFIRMED.equals(obs)
                || BossService.OBS_STALE_ARCHIVED.equals(obs)
                || "CLOSED".equals(obs)
                || "ARCHIVED".equals(obs)) {
            return true;
        }
        // 当测试或历史数据未显式写 userIgnored 字段（为 null 且无 ACTIVE 状态）时默认视为仍有效；
        // 一旦明确恢复为 userIgnored = 0 且状态为 ACTIVE，则不再计为有效负样本。
        if (Integer.valueOf(0).equals(job.getUserIgnored()) && (obs.isEmpty() || BossService.OBS_ACTIVE.equals(obs))) {
            return false;
        }
        return job.getUserIgnored() == null;
    }

    /**
     * 复用现有岗位生命周期规则判断在招背景样本，统一排除 CLOSED_CONFIRMED、STALE_ARCHIVED、
     * UNSEEN_RECENTLY、IGNORED 与 user_archived=1/2（手动停招归档及久未见软收起）。
     */
    private static boolean isActiveBackgroundJob(
            CanonicalJob job,
            LocalDateTime since,
            LocalDateTime now,
            PreferenceProfileDto profile
    ) {
        if (job == null) return false;
        if (job.getClosedAt() != null) return false;
        String obs = job.getObservationStatus() != null ? job.getObservationStatus().trim().toUpperCase(Locale.ROOT) : "";
        if (BossService.OBS_IGNORED.equals(obs)
                || BossService.OBS_CLOSED_CONFIRMED.equals(obs)
                || BossService.OBS_STALE_ARCHIVED.equals(obs)
                || BossService.OBS_UNSEEN_RECENTLY.equals(obs)
                || "CLOSED".equals(obs)
                || "ARCHIVED".equals(obs)) {
            return false;
        }
        BossJobDataEntity view = job.toScoringView();
        if (BossService.isManuallyArchived(view) || BossService.isUserIgnored(view) || BossService.isObjectivePlatformClosed(view)) {
            return false;
        }
        int unseenWarnDays = (profile != null && profile.getUnseenWarnDays() != null && profile.getUnseenWarnDays() > 0)
                ? profile.getUnseenWarnDays()
                : 7;
        String effectiveStatus = BossService.resolveEffectiveObservationStatus(view, unseenWarnDays, now);
        if (!BossService.OBS_ACTIVE.equals(effectiveStatus)) {
            return false;
        }
        LocalDateTime latest = CanonicalJob.latestObservation(job.getLastSeenAt(), job.getFirstSeenAt(), job.getCreatedAt());
        return latest == null || !latest.isBefore(since);
    }

    private BossService.BlacklistSnapshot loadGlobalBlacklistForSuggestions() {
        if (bossService == null) return BossService.BlacklistSnapshot.EMPTY;
        try {
            BossService.BlacklistSnapshot snap = BossService.fetchLiveBlacklistSnapshot(bossService);
            return snap != null ? snap : BossService.BlacklistSnapshot.EMPTY;
        } catch (Exception e) {
            log.warn("读取全局黑名单用于过滤调优建议失败（降级仅参考方向排雷词）: {}", e.getMessage());
            return BossService.BlacklistSnapshot.EMPTY;
        }
    }

    private static List<String> buildActiveExcludeRules(
            PreferenceProfileDto profile,
            BossService.BlacklistSnapshot globalBlacklist
    ) {
        Map<String, String> dedup = new LinkedHashMap<>();
        if (profile != null && profile.getExcludeKeywords() != null) {
            for (String kw : PreferenceProfileService.splitAndCleanTagList(profile.getExcludeKeywords())) {
                dedup.putIfAbsent(kw.toLowerCase(Locale.ROOT), kw);
            }
        }
        if (globalBlacklist != null) {
            for (String raw : globalBlacklist.jobs()) {
                for (String part : BossService.splitBlacklistInput("job", raw)) {
                    dedup.putIfAbsent(part.toLowerCase(Locale.ROOT), part);
                }
            }
            for (String raw : globalBlacklist.jobContents()) {
                for (String part : BossService.splitBlacklistInput("job_content", raw)) {
                    dedup.putIfAbsent(part.toLowerCase(Locale.ROOT), part);
                }
            }
        }
        return new ArrayList<>(dedup.values());
    }

    private static List<String> collectGlobalTitleExcludeRules(BossService.BlacklistSnapshot globalBlacklist) {
        if (globalBlacklist == null || globalBlacklist.jobs().isEmpty()) return List.of();
        Map<String, String> dedup = new LinkedHashMap<>();
        for (String raw : globalBlacklist.jobs()) {
            for (String part : BossService.splitBlacklistInput("job", raw)) {
                dedup.putIfAbsent(part.toLowerCase(Locale.ROOT), part);
            }
        }
        return new ArrayList<>(dedup.values());
    }

    private static List<String> collectGlobalContentExcludeRules(BossService.BlacklistSnapshot globalBlacklist) {
        if (globalBlacklist == null || globalBlacklist.jobContents().isEmpty()) return List.of();
        Map<String, String> dedup = new LinkedHashMap<>();
        for (String raw : globalBlacklist.jobContents()) {
            for (String part : BossService.splitBlacklistInput("job_content", raw)) {
                dedup.putIfAbsent(part.toLowerCase(Locale.ROOT), part);
            }
        }
        return new ArrayList<>(dedup.values());
    }

    private static List<String> collectTrackExcludeRules(PreferenceProfileDto profile) {
        if (profile == null || profile.getExcludeKeywords() == null) return List.of();
        Map<String, String> dedup = new LinkedHashMap<>();
        for (String kw : PreferenceProfileService.splitAndCleanTagList(profile.getExcludeKeywords())) {
            dedup.putIfAbsent(kw.toLowerCase(Locale.ROOT), kw);
        }
        return new ArrayList<>(dedup.values());
    }

    private static boolean matchesTrackExcludeSample(JobTextSample sample, String rule) {
        if (sample == null) return false;
        return PreScreenScoringService.matchesProfileExcludeKeyword(
                sample.metaHaystackLower(), sample.jdLower(), rule);
    }

    private static boolean isCoveredByActiveJobRules(
            JobTextSample sample,
            List<String> titleExcludeRules,
            List<String> contentExcludeRules,
            List<String> trackExcludeRules
    ) {
        if (sample == null) return false;
        // 1. 当前方向扣分提醒词与 PreScreenScoringService.matchesProfileExcludeKeyword 同口径（含跨团队协作语境豁免）
        if (trackExcludeRules != null && !trackExcludeRules.isEmpty()) {
            for (String rule : trackExcludeRules) {
                if (matchesTrackExcludeSample(sample, rule)) {
                    return true;
                }
            }
        }
        // 2. 全局「岗位正文黑名单」与 liveBlacklistHits 同口径，仅匹配职位名、标签与 JD 正文（不含公司名与行业）
        if (contentExcludeRules != null && !contentExcludeRules.isEmpty()) {
            String jobContentHaystack = PreScreenScoringService.buildExcludeHaystack(
                    null, sample.job().getJobName(), sample.job().getJobDescription(), null, sample.labels());
            if (!jobContentHaystack.isBlank()) {
                for (String rule : contentExcludeRules) {
                    if (PreScreenScoringService.matchesExcludeKeyword(jobContentHaystack, rule)) {
                        return true;
                    }
                }
            }
        }
        // 3. 全局「职位黑名单」仅匹配职位名与标签
        if (titleExcludeRules != null && !titleExcludeRules.isEmpty()) {
            String titleAndLabels = PreScreenScoringService.buildExcludeHaystack(
                    null, sample.job().getJobName(), null, null, sample.labels());
            if (!titleAndLabels.isBlank()) {
                for (String rule : titleExcludeRules) {
                    if (PreScreenScoringService.matchesExcludeKeyword(titleAndLabels, rule)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static Set<String> buildUserProtectedTermsLower(
            PreferenceProfileDto profile,
            Set<String> observedIndustries,
            BossService.BlacklistSnapshot globalBlacklist
    ) {
        Set<String> protectedLower = new HashSet<>();
        if (observedIndustries != null) {
            for (String ind : observedIndustries) {
                if (isNonBlank(ind)) protectedLower.add(ind.trim().toLowerCase(Locale.ROOT));
            }
        }
        if (globalBlacklist != null) {
            for (String raw : globalBlacklist.jobs()) {
                addAllLower(protectedLower, BossService.splitBlacklistInput("job", raw));
            }
            for (String raw : globalBlacklist.jobContents()) {
                addAllLower(protectedLower, BossService.splitBlacklistInput("job_content", raw));
            }
        }
        if (profile == null) return protectedLower;

        addAllLower(protectedLower, PreferenceProfileService.splitAndCleanTagList(profile.getTargetRoles()));
        addAllLower(protectedLower, PreferenceProfileService.splitAndCleanTagList(profile.getCoreSkills()));
        addAllLower(protectedLower, PreferenceProfileService.splitAndCleanTagList(profile.getBonusSkills()));
        addAllLower(protectedLower, PreferenceProfileService.splitAndCleanTagList(profile.getExcludeKeywords()));
        addAllLower(protectedLower, profile.getPreferredIndustries());
        addAllLower(protectedLower, PreferenceProfileService.splitAndCleanTagList(profile.getPreferredDistricts()));
        if (isNonBlank(profile.getHomeCity())) {
            protectedLower.add(profile.getHomeCity().trim().toLowerCase(Locale.ROOT));
        }

        // 将用户核心/加分技能在词库中的同义别名一并加入保护白名单
        Map<String, List<String>> aliasMap = CrossIndustrySkillCatalog.currentSnapshot().aliasesByCanonicalLower();
        for (String skill : PreferenceProfileService.splitAndCleanTagList(profile.getCoreSkills())) {
            addAllLower(protectedLower, aliasMap.get(skill.toLowerCase(Locale.ROOT)));
        }
        for (String skill : PreferenceProfileService.splitAndCleanTagList(profile.getBonusSkills())) {
            addAllLower(protectedLower, aliasMap.get(skill.toLowerCase(Locale.ROOT)));
        }
        return protectedLower;
    }

    private static List<String> buildUserRoleAndSkillLowerList(PreferenceProfileDto profile) {
        if (profile == null) return Collections.emptyList();
        List<String> terms = new ArrayList<>();
        for (String r : PreferenceProfileService.splitAndCleanTagList(profile.getTargetRoles())) {
            terms.add(r.toLowerCase(Locale.ROOT));
        }
        for (String s : PreferenceProfileService.splitAndCleanTagList(profile.getCoreSkills())) {
            terms.add(s.toLowerCase(Locale.ROOT));
        }
        return terms;
    }

    private static void addAllLower(Set<String> target, Collection<String> items) {
        if (items == null) return;
        for (String item : items) {
            if (isNonBlank(item)) {
                target.add(item.trim().toLowerCase(Locale.ROOT));
            }
        }
    }

    private static String cleanCandidateTerm(String raw) {
        if (!isNonBlank(raw)) return null;
        String t = raw.trim();
        if (t.length() < 2 || t.length() > 14) return null;
        if (LABEL_STOP_WORDS.contains(t)) return null;
        if (t.matches("^[0-9.\\-+~至kK万千元月薪年人以上下]+$")) return null;
        if (t.contains("人以上") || t.contains("轮") || t.endsWith("年经验")) return null;
        return t;
    }

    private static boolean isBlockedCandidate(
            String term,
            Set<String> whitelistLower,
            List<String> userCoreAndRoleLower,
            List<String> activeExcludeRules
    ) {
        String lower = term.trim().toLowerCase(Locale.ROOT);
        if (lower.length() < 2) return true;
        if (LABEL_STOP_WORDS.contains(term.trim())) return true;
        if (AMBIGUOUS_AUTO_SUGGEST_TERMS.contains(term.trim())) return true;
        if (whitelistLower.contains(lower)) return true;
        // 若候选词本身已被全局黑名单（岗位标题/正文）或当前方向排雷词按同一匹配器覆盖（如已有 DPU 时不再推荐 DPU硬盘），跳过重复建议。
        if (activeExcludeRules != null) {
            for (String existingRule : activeExcludeRules) {
                if (PreScreenScoringService.matchesExcludeKeyword(lower, existingRule)) {
                    return true;
                }
            }
        }
        // 若候选词本身就是用户目标岗位名或核心技能的一部分（如「运维」之于「运维工程师」），严禁推荐排雷。
        for (String userTerm : userCoreAndRoleLower) {
            if (userTerm.contains(lower)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTopTwoReason(List<ReasonStatDto> reasonStats, String reasonCode) {
        if (reasonStats == null || reasonStats.isEmpty()) return false;
        int limit = Math.min(2, reasonStats.size());
        for (int i = 0; i < limit; i++) {
            if (reasonCode.equals(reasonStats.get(i).getCode())) {
                return true;
            }
        }
        return false;
    }

    private static String compositeKey(String platform, String jobKey) {
        return platform + "|" + jobKey.trim();
    }

    private record ProfileLoadResult(PreferenceProfileDto profile, boolean failed) {}

    private ProfileLoadResult loadProfileWithStatus(Long trackId) {
        try {
            if (trackId != null && trackId > 0 && jobTrackService != null) {
                PreferenceProfileDto profile = jobTrackService.getProfileForTrack(trackId);
                return new ProfileLoadResult(profile, profile == null);
            }
            if (preferenceProfileService != null) {
                PreferenceProfileDto profile = preferenceProfileService.getOrCreateActiveProfile();
                return new ProfileLoadResult(profile, profile == null);
            }
            return new ProfileLoadResult(null, false);
        } catch (Exception e) {
            log.warn("读取求职偏好档案失败，为避免漏掉用户正向白名单保护已暂停排雷词建议: {}", e.getMessage());
            return new ProfileLoadResult(null, true);
        }
    }

    private CanonicalJob resolveCanonicalJob(String platform, Long jobId, String jobKey) {
        if (adapterRegistry == null) return null;
        PlatformJobAdapter adapter = adapterRegistry.find(platform).orElse(null);
        if (adapter == null) return null;
        try {
            if (jobId != null && jobId > 0) {
                CanonicalJob byId = adapter.getJobById(jobId);
                if (byId != null) return byId;
            }
            if (isNonBlank(jobKey)) {
                return adapter.getJobByKey(jobKey.trim());
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static Double resolveSalaryMedianK(String salaryText) {
        if (!isNonBlank(salaryText)) return null;
        BossService.MonthlySalaryRange range = BossService.parseMonthlySalaryRange(salaryText);
        if (range == null) return null;
        double mid = (range.minK() + range.maxK()) / 2.0;
        return mid > 0 ? Math.round(mid * 10.0) / 10.0 : null;
    }

    private static List<NameCountDto> topN(Map<String, Integer> map, int limit) {
        return map.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(limit)
                .map(e -> new NameCountDto(e.getKey(), e.getValue()))
                .toList();
    }

    private static boolean isEligibleForKeywordAnalysis(JobFeedbackEntity row) {
        if (row == null) return false;
        String rc = normalizeReasonCode(row.getReasonCode());
        if (REASON_ROLE_MISMATCH.equals(rc)) return true;
        return REASON_UNSPECIFIED.equals(rc)
                && !ACTION_BLACKLIST_COMPANY.equalsIgnoreCase(row.getActionType());
    }

    private static FeedbackInsightsDto emptyInsights(int days, Long trackId) {
        return FeedbackInsightsDto.builder()
                .days(days)
                .trackId(trackId)
                .totalCount(0)
                .ignoreCount(0)
                .blacklistCount(0)
                .unclassifiedCount(0)
                .reasonDistribution(List.of())
                .topIndustries(List.of())
                .topScales(List.of())
                .salaryBands(List.of())
                .suggestions(List.of())
                .build();
    }

    private static String safeNormalizePlatform(String raw) {
        if (raw == null || raw.isBlank()) return ScoringModels.PLATFORM_BOSS;
        try {
            return ScoringModels.normalizePlatform(raw);
        } catch (Exception e) {
            return ScoringModels.PLATFORM_BOSS;
        }
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String clampNullable(String s, int maxLen) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        return t.length() <= maxLen ? t : t.substring(0, maxLen);
    }
}
