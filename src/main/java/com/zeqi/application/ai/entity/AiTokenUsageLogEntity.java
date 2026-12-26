package com.zeqi.application.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("ai_token_usage_log")
public class AiTokenUsageLogEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("day_key")
    private String dayKey;

    @TableField("scene_key")
    private String sceneKey;

    @TableField("provider_id")
    private String providerId;

    @TableField("provider_name")
    private String providerName;

    @TableField("model_name")
    private String modelName;

    @TableField("prompt_tokens")
    private Integer promptTokens;

    @TableField("completion_tokens")
    private Integer completionTokens;

    @TableField("cached_tokens")
    private Integer cachedTokens;

    @TableField("total_tokens")
    private Integer totalTokens;

    @TableField("usage_known")
    private Integer usageKnown;

    @TableField("estimated_cost")
    private Double estimatedCost;

    private String currency;

    @TableField("elapsed_ms")
    private Long elapsedMs;

    private Integer success;

    @TableField("fallback_used")
    private Integer fallbackUsed;

    @TableField("error_code")
    private String errorCode;

    @TableField("session_id")
    private String sessionId;

    @TableField("created_at")
    private String createdAt;
}
