package com.zeqi.application.ai.service;

import com.zeqi.application.ai.AiRoutingModels.HealthSnapshot;
import com.zeqi.application.ai.AiRoutingModels.HealthStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * T-31 池化内存态短时冷却追踪器（单实例进程内维护，重启清零）。
 * <p>
 * 规则：
 * <ul>
 *     <li>连续 2 次可重试故障（429 / 502 / 503 / 504 / 超时 / 连接失败）进入 3 分钟冷却（COOLDOWN）；</li>
 *     <li>命中 402（余额不足/欠费）立即进入 10 分钟冷却（QUOTA_EXHAUSTED）；</li>
 *     <li>到期自动半开恢复 HEALTHY；手动单卡测通成功或业务请求成功立即清零恢复 HEALTHY。</li>
 * </ul>
 */
@Service
public class AiProviderHealthTracker {

    static final int RETRYABLE_FAILURE_THRESHOLD = 2;
    static final Duration RETRYABLE_COOLDOWN = Duration.ofMinutes(3);
    static final Duration QUOTA_COOLDOWN = Duration.ofMinutes(10);

    private record Entry(
            HealthStatus status,
            Instant cooldownUntil,
            int consecutiveFailures,
            String lastErrorCode
    ) {}

    private final Map<String, Entry> states = new ConcurrentHashMap<>();
    private volatile Clock clock;

    public AiProviderHealthTracker() {
        this(Clock.systemUTC());
    }

    public AiProviderHealthTracker(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public void setClockForTesting(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public void recordSuccess(String providerId) {
        if (providerId == null || providerId.isBlank()) return;
        states.remove(providerId.trim());
    }

    public void clearCooldown(String providerId) {
        recordSuccess(providerId);
    }

    public void clearAll() {
        states.clear();
    }

    public void recordRetryableFailure(String providerId, String errorCode) {
        if (providerId == null || providerId.isBlank()) return;
        String key = providerId.trim();
        Instant now = clock.instant();
        states.compute(key, (k, existing) -> {
            int nextFailures = (existing != null ? existing.consecutiveFailures() : 0) + 1;
            if (existing != null
                    && existing.status() == HealthStatus.QUOTA_EXHAUSTED
                    && existing.cooldownUntil() != null
                    && now.isBefore(existing.cooldownUntil())) {
                return new Entry(HealthStatus.QUOTA_EXHAUSTED, existing.cooldownUntil(), nextFailures, errorCode);
            }
            if (nextFailures >= RETRYABLE_FAILURE_THRESHOLD) {
                return new Entry(HealthStatus.COOLDOWN, now.plus(RETRYABLE_COOLDOWN), nextFailures, errorCode);
            }
            return new Entry(HealthStatus.HEALTHY, null, nextFailures, errorCode);
        });
    }

    public void recordQuotaExhausted(String providerId, String errorCode) {
        if (providerId == null || providerId.isBlank()) return;
        String key = providerId.trim();
        Instant now = clock.instant();
        states.compute(key, (k, existing) -> {
            int nextFailures = (existing != null ? existing.consecutiveFailures() : 0) + 1;
            return new Entry(HealthStatus.QUOTA_EXHAUSTED, now.plus(QUOTA_COOLDOWN), nextFailures, errorCode);
        });
    }

    public boolean isInCooldown(String providerId) {
        HealthSnapshot snap = getHealth(providerId);
        return snap.status() != HealthStatus.HEALTHY && snap.cooldownRemainingSeconds() > 0;
    }

    public HealthSnapshot getHealth(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return HealthSnapshot.healthy();
        }
        Entry e = states.get(providerId.trim());
        if (e == null) {
            return HealthSnapshot.healthy();
        }
        Instant now = clock.instant();
        if (e.status() == HealthStatus.HEALTHY || e.cooldownUntil() == null || !now.isBefore(e.cooldownUntil())) {
            return HealthSnapshot.healthy();
        }
        long remaining = Math.max(1L, Duration.between(now, e.cooldownUntil()).toSeconds());
        return new HealthSnapshot(e.status(), remaining, e.consecutiveFailures(), e.lastErrorCode());
    }
}
