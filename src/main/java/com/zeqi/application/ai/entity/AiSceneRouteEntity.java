package com.zeqi.application.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("ai_scene_route")
public class AiSceneRouteEntity {

    @TableId(value = "scene_key", type = IdType.INPUT)
    private String sceneKey;

    @TableField("provider_id")
    private String providerId;

    @TableField("model_override")
    private String modelOverride;

    @TableField("reasoning_effort_override")
    private String reasoningEffortOverride;

    @TableField("fallback_mode")
    private String fallbackMode;

    @TableField("fallback_provider_id")
    private String fallbackProviderId;

    @TableField("fallback_model_override")
    private String fallbackModelOverride;

    @TableField("max_tokens_budget")
    private Integer maxTokensBudget;

    @TableField("updated_at")
    private String updatedAt;
}
