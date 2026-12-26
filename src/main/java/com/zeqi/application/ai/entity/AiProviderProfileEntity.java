package com.zeqi.application.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("ai_provider_profile")
public class AiProviderProfileEntity {

    @TableId(value = "id", type = IdType.INPUT)
    private String id;

    private String name;

    private String protocol;

    @TableField("base_url")
    private String baseUrl;

    @TableField("api_key")
    private String apiKey;

    @TableField("default_model")
    private String defaultModel;

    @TableField("cached_models_json")
    private String cachedModelsJson;

    @TableField("proxy_mode")
    private String proxyMode;

    @TableField("proxy_url")
    private String proxyUrl;

    @TableField("reasoning_effort")
    private String reasoningEffort;

    @TableField("capabilities_json")
    private String capabilitiesJson;

    @TableField("extra_params_json")
    private String extraParamsJson;

    @TableField("input_price_per_1m")
    private Double inputPricePer1m;

    @TableField("output_price_per_1m")
    private Double outputPricePer1m;

    private String currency;

    @TableField("is_primary")
    private Integer isPrimary;

    @TableField("allow_as_fallback")
    private Integer allowAsFallback;

    private Integer enabled;

    @TableField("sort_order")
    private Integer sortOrder;

    private Integer version;

    @TableField("last_test_status")
    private String lastTestStatus;

    @TableField("last_test_message")
    private String lastTestMessage;

    @TableField("last_test_latency_ms")
    private Integer lastTestLatencyMs;

    @TableField("last_tested_at")
    private String lastTestedAt;

    @TableField("created_at")
    private String createdAt;

    @TableField("updated_at")
    private String updatedAt;
}
