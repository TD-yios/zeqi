package com.zeqi.application.service;

import com.zeqi.application.ai.AiRoutingModels.AiScene;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 专用 AI 调用结构化安全诊断摘要器。
 * <p>
 * 隐私与导出红线：
 * 1. 只接受固定白名单元信息字段，绝不接收或记录端点 URL、API Key、自定义头、Prompt、思考原文或模型正文；
 * 2. 仅本类 Logger 纳入诊断包 {@code EXPORT_LOGGERS}，绝不放行整个 {@link AiService}；
 * 3. 当用户关闭诊断（{@code DiagnosticMode.OFF}）时，不产生 AI 诊断事件也不写导出摘要日志。
 */
public final class AiInvocationDiagnostics {

    private static final Logger DIAG_LOG = LoggerFactory.getLogger(AiInvocationDiagnostics.class);
    private static final Pattern SAFE_TOKEN = Pattern.compile("[^A-Za-z0-9._-]");

    public enum EndpointKind {
        CHAT_COMPLETIONS,
        RESPONSES,
        DASHSCOPE_NATIVE,
        MODELS,
        UNKNOWN;

        public static EndpointKind fromUrl(String endpoint) {
            if (endpoint == null || endpoint.isBlank()) return UNKNOWN;
            String lower = endpoint.trim().toLowerCase(Locale.ROOT);
            if (lower.endsWith("/responses")) return RESPONSES;
            if (lower.endsWith("/text-generation/generation")) return DASHSCOPE_NATIVE;
            if (lower.endsWith("/models") || lower.endsWith("/api/tags")) return MODELS;
            if (lower.endsWith("/chat/completions")) return CHAT_COMPLETIONS;
            return UNKNOWN;
        }
    }

    public enum CompatFallback {
        NONE,
        STRIP_STREAM_OPTIONS,
        NON_STREAM_FALLBACK,
        NON_SSE_JSON_INPLACE,
        EFFORT_NONE_TO_MINIMAL,
        STRIP_REASONING_EFFORT,
        STRIP_OPTIONAL_PARAMS,
        SWITCH_ENDPOINT
    }

    public record Summary(
            String scene,
            EndpointKind endpoint,
            boolean stream,
            int httpStatus,
            long firstTokenMs,
            long firstContentMs,
            int reasoningChars,
            long elapsedMs,
            String finishReason,
            boolean usageKnown,
            boolean fallbackUsed,
            CompatFallback compatFallback,
            String reasoningEffortApplied,
            String result,
            String errorCode
    ) {
        public String formatLine() {
            return "scene=" + safeToken(scene, "DIRECT")
                    + " endpoint=" + (endpoint != null ? endpoint.name() : EndpointKind.UNKNOWN.name())
                    + " stream=" + stream
                    + " httpStatus=" + httpStatus
                    + " firstTokenMs=" + firstTokenMs
                    + " firstContentMs=" + firstContentMs
                    + " reasoningChars=" + Math.max(0, reasoningChars)
                    + " elapsedMs=" + Math.max(0L, elapsedMs)
                    + " finishReason=" + normalizeFinishReason(finishReason)
                    + " usageKnown=" + usageKnown
                    + " fallbackUsed=" + fallbackUsed
                    + " compatFallback=" + (compatFallback != null ? compatFallback.name() : CompatFallback.NONE.name())
                    + " reasoningEffortApplied=" + safeToken(reasoningEffortApplied, "auto")
                    + " result=" + safeToken(result, "ERROR")
                    + " errorCode=" + safeToken(errorCode, "NONE");
        }

        public Map<String, Object> toSafeMeta() {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("scene", safeToken(scene, "DIRECT"));
            meta.put("endpoint", endpoint != null ? endpoint.name() : EndpointKind.UNKNOWN.name());
            meta.put("stream", stream);
            meta.put("httpStatus", httpStatus);
            meta.put("firstTokenMs", firstTokenMs);
            meta.put("firstContentMs", firstContentMs);
            meta.put("reasoningChars", Math.max(0, reasoningChars));
            meta.put("elapsedMs", Math.max(0L, elapsedMs));
            meta.put("finishReason", normalizeFinishReason(finishReason));
            meta.put("usageKnown", usageKnown);
            meta.put("fallbackUsed", fallbackUsed);
            meta.put("compatFallback", compatFallback != null ? compatFallback.name() : CompatFallback.NONE.name());
            meta.put("reasoningEffortApplied", safeToken(reasoningEffortApplied, "auto"));
            meta.put("result", safeToken(result, "ERROR"));
            meta.put("errorCode", safeToken(errorCode, "NONE"));
            return Map.copyOf(meta);
        }
    }

    private AiInvocationDiagnostics() {}

    public static void record(BrowserDiagnosticsService diagnosticsService, Summary summary) {
        if (summary == null) return;
        if (diagnosticsService != null && !diagnosticsService.isEnabled()) {
            return;
        }
        String line = summary.formatLine();
        boolean isOk = "SUCCESS".equalsIgnoreCase(summary.result());
        if (isOk) {
            DIAG_LOG.info("{}", line);
        } else {
            DIAG_LOG.warn("{}", line);
        }
        if (diagnosticsService != null) {
            diagnosticsService.record(
                    "ai",
                    BrowserDiagnosticsService.CAT_AI_DIAG,
                    isOk ? "INFO" : "WARN",
                    safeToken(summary.result(), "AI_CALL"),
                    line,
                    summary.toSafeMeta()
            );
        }
    }

    public static String sceneName(AiScene scene) {
        return scene != null ? scene.name() : "DIRECT";
    }

    /**
     * 严格白名单收敛远端 finish_reason，杜绝服务端可控的任意自定义字符串进入诊断摘要。
     */
    public static String normalizeFinishReason(String raw) {
        if (raw == null || raw.isBlank()) return "NONE";
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "stop" -> "STOP";
            case "length" -> "LENGTH";
            case "max_tokens" -> "MAX_TOKENS";
            case "content_filter" -> "CONTENT_FILTER";
            case "tool_calls" -> "TOOL_CALLS";
            case "function_call" -> "FUNCTION_CALL";
            case "end_turn" -> "END_TURN";
            case "completed" -> "COMPLETED";
            case "incomplete" -> "INCOMPLETE";
            case "none" -> "NONE";
            default -> "UNKNOWN";
        };
    }

    static String safeToken(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String cleaned = SAFE_TOKEN.matcher(raw.trim()).replaceAll("_");
        if (cleaned.isEmpty()) return fallback;
        return cleaned.length() <= 40 ? cleaned : cleaned.substring(0, 40);
    }
}
