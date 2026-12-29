package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobApplicationTrackerEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.mapper.JobTrackMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * M2（Issue #3）：跨平台统一待处理未投递岗位水位统计服务。
 */
@Slf4j
@Service
public class PendingQueueCountService {
    private static final long TTL_NANOS = TimeUnit.SECONDS.toNanos(30);
    private record CachedCount(Integer count, long refreshedAt, boolean valid) {}

    private final ConcurrentHashMap<String, CachedCount> cache = new ConcurrentHashMap<>();

    private final PlatformJobAdapterRegistry adapterRegistry;
    private final JobApplicationTrackerMapper trackerMapper;

    /** 直接只读依赖 JobTrackMapper 查现存方向 ID，避免与 JobTrackService 形成 Spring 启动循环依赖。 */
    @Autowired(required = false)
    private JobTrackMapper jobTrackMapper;

    @Autowired
    public PendingQueueCountService(
            @Autowired(required = false) PlatformJobAdapterRegistry adapterRegistry,
            @Autowired(required = false) JobApplicationTrackerMapper trackerMapper
    ) {
        this.adapterRegistry = adapterRegistry;
        this.trackerMapper = trackerMapper;
    }

    public void setJobTrackMapperForTesting(JobTrackMapper jobTrackMapper) {
        this.jobTrackMapper = jobTrackMapper;
    }

    /** 返回有效统计供调度判断。查询失败时保留上一次可展示的数字。 */
    public Integer countPendingForPlatform(String rawPlatform) {
        if (adapterRegistry == null) return null;
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        CachedCount cached = cache.get(platform);
        if (isCurrent(cached)) return cached.valid() ? cached.count() : null;

        CachedCount updated = cache.compute(platform, (key, previous) -> {
            if (isCurrent(previous)) return previous;
            try {
                PlatformJobAdapter adapter = adapterRegistry.find(key).orElse(null);
                if (adapter == null) return null;
                Set<Long> validTrackIds = loadValidTrackIds();
                int count = validTrackIds.isEmpty()
                        ? adapter.countPendingUndeliveredJobs(loadActiveTrackedJobKeys(key))
                        : adapter.countPendingUndeliveredJobs(loadActiveTrackedJobKeys(key), validTrackIds);
                return new CachedCount(count, System.nanoTime(), true);
            } catch (Exception e) {
                log.debug("统计平台 {} 待处理岗位水位失败: {}", key, e.getMessage());
                return new CachedCount(previous != null ? previous.count() : null, System.nanoTime(), false);
            }
        });
        return updated != null && updated.valid() ? updated.count() : null;
    }

    private static boolean isCurrent(CachedCount cached) {
        return cached != null && cached.refreshedAt() != Long.MIN_VALUE
                && System.nanoTime() - cached.refreshedAt() < TTL_NANOS;
    }

    public Integer cachedPendingForPlatform(String platform) {
        CachedCount cached = cache.get(platform);
        return cached != null ? cached.count() : null;
    }

    public void invalidate(String platform) {
        cache.computeIfPresent(platform, (key, previous) -> new CachedCount(previous.count(), Long.MIN_VALUE, false));
    }

    public void invalidateAll() {
        cache.keySet().forEach(this::invalidate);
    }

    private Set<String> loadActiveTrackedJobKeys(String platform) {
        if (trackerMapper == null) return Collections.emptySet();
        List<JobApplicationTrackerEntity> rows = trackerMapper.selectList(
                new QueryWrapper<JobApplicationTrackerEntity>()
                        .select("job_key")
                        .eq("platform", platform)
                        .isNull("removed_at"));
        if (rows == null || rows.isEmpty()) return Collections.emptySet();
        Set<String> keys = new HashSet<>(rows.size());
        for (JobApplicationTrackerEntity row : rows) {
            if (row != null && row.getJobKey() != null && !row.getJobKey().isBlank()) {
                keys.add(row.getJobKey().trim());
            }
        }
        return keys;
    }

    private Set<Long> loadValidTrackIds() {
        if (jobTrackMapper == null) return Collections.emptySet();
        try {
            List<JobTrackEntity> rows = jobTrackMapper.selectList(
                    new QueryWrapper<JobTrackEntity>().select("id"));
            if (rows == null || rows.isEmpty()) return Collections.emptySet();
            Set<Long> ids = new HashSet<>(rows.size());
            for (JobTrackEntity track : rows) {
                if (track != null && track.getId() != null) {
                    ids.add(track.getId());
                }
            }
            return ids;
        } catch (Exception e) {
            log.debug("读取有效求职方向集合失败，跳过水位孤儿岗过滤: {}", e.getMessage());
            return Collections.emptySet();
        }
    }
}
