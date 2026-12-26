package com.zeqi.application.ai.controller;

import com.zeqi.application.ai.AiRoutingModels.*;
import com.zeqi.application.ai.service.AiGatewayMirrorStore;
import com.zeqi.application.ai.service.AiRouteResolverService;
import com.zeqi.application.ai.service.AiTokenUsageService;
import com.zeqi.application.scoring.service.WebSearchService;
import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.application.service.AiService;
import com.zeqi.application.util.UserFriendlyErrorTranslator;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * T-31 统一 AI 模型池、分场景路由与本地用量账本 REST 控制器。
 * <p>
 * 安全红线：
 * <ul>
 *     <li>不标注 {@code @CrossOrigin(origins = "*")}；</li>
 *     <li>全端点统一经 {@link LocalAccessGuard#requireLocalAccess} 与 {@code AccessAuthFilter} 守卫；</li>
 *     <li>所有响应严禁出现明文 API Key。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/ai/routing")
@RequiredArgsConstructor
public class AiProviderRoutingController {

    private final AiRouteResolverService routeResolverService;
    private final AiTokenUsageService tokenUsageService;
    private final AiService aiService;

    @Autowired(required = false)
    private WebSearchService webSearchService;

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> getOverview(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "读取 AI 模型池配置仅允许本机或已通过访问密码锁解锁的会话访问");
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            List<ProviderSummaryDto> providers = routeResolverService.listProviderSummaries();
            List<SceneRouteDto> routes = routeResolverService.listVisibleSceneRoutes();
            resp.put("success", true);
            resp.put("providers", providers);
            resp.put("routes", routes);
            resp.put("presets", routeResolverService.getPresets());
            resp.put("anyConfigured", routeResolverService.isAnyConfigured());
            if (webSearchService != null) {
                resp.put("webSearchProvider", webSearchService.getConfiguredProvider());
                resp.put("hasLegacySearchKey", !webSearchService.getConfiguredApiKey().isBlank());
            } else {
                resp.put("webSearchProvider", WebSearchService.PROVIDER_NONE);
                resp.put("hasLegacySearchKey", false);
            }
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("加载 AI 模型池总览失败", e);
            resp.put("success", false);
            resp.put("message", UserFriendlyErrorTranslator.translate(e, "读取 AI 模型池失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    @PostMapping("/providers")
    public ResponseEntity<Map<String, Object>> saveProvider(
            @RequestBody SaveProviderRequest body,
            HttpServletRequest request
    ) {
        LocalAccessGuard.requireLocalAccess(request, "修改 AI 模型池配置仅允许本机或已通过访问密码锁解锁的会话访问");
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            ProviderSummaryDto saved = routeResolverService.saveProvider(body);
            resp.put("success", true);
            resp.put("provider", saved);
            resp.put("message", "模型渠道已保存");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        } catch (IllegalStateException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.status(409).body(resp);
        } catch (Exception e) {
            log.error("保存 AI 模型渠道失败", e);
            resp.put("success", false);
            resp.put("message", UserFriendlyErrorTranslator.translate(e, "保存模型渠道失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    @DeleteMapping("/providers/{id}")
    public ResponseEntity<Map<String, Object>> deleteProvider(
            @PathVariable("id") String id,
            HttpServletRequest request
    ) {
        LocalAccessGuard.requireLocalAccess(request, "删除 AI 模型渠道仅允许本机或已通过访问密码锁解锁的会话访问");
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            AiGatewayMirrorStore.DeleteProviderOutcome outcome = routeResolverService.deleteProvider(id);
            resp.put("success", true);
            resp.put("deletedId", outcome.deletedId());
            resp.put("newPrimaryId", outcome.newPrimaryId());
            resp.put("resetSceneKeys", outcome.resetSceneKeys());
            resp.put("message", outcome.newPrimaryId() != null
                    ? "已删除渠道凭证，并自动切换默认主力模型"
                    : "已删除渠道凭证");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        } catch (Exception e) {
            log.error("删除 AI 模型渠道失败: id={}", id, e);
            resp.put("success", false);
            resp.put("message", UserFriendlyErrorTranslator.translate(e, "删除模型渠道失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    @PostMapping("/providers/{id}/set-primary")
    public ResponseEntity<Map<String, Object>> setPrimary(
            @PathVariable("id") String id,
            HttpServletRequest request
    ) {
        LocalAccessGuard.requireLocalAccess(request, "切换默认主力模型仅允许本机或已通过访问密码锁解锁的会话访问");
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            ProviderSummaryDto updated = routeResolverService.setPrimary(id);
            resp.put("success", true);
            resp.put("provider", updated);
            resp.put("message", "已设为默认主力模型");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        } catch (Exception e) {
            log.error("切换默认主力模型失败: id={}", id, e);
            resp.put("success", false);
            resp.put("message", UserFriendlyErrorTranslator.translate(e, "切换主力模型失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    @PostMapping("/providers/{id}/toggle")
    public ResponseEntity<Map<String, Object>> toggleProvider(
            @PathVariable("id") String id,
            @RequestBody ToggleProviderRequest body,
            HttpServletRequest request
    ) {
        LocalAccessGuard.requireLocalAccess(request, "调整 AI 模型开关仅允许本机或已通过访问密码锁解锁的会话访问");
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            ProviderSummaryDto updated = routeResolverService.toggleProvider(id, body);
            resp.put("success", true);
            resp.put("provider", updated);
            resp.put("message", "已更新模型渠道状态");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        } catch (IllegalStateException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.status(409).body(resp);
        } catch (Exception e) {
            log.error("切换模型渠道开关失败: id={}", id, e);
            resp.put("success", false);
            resp.put("message", UserFriendlyErrorTranslator.translate(e, "更新模型开关失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    @PostMapping("/providers/test")
    public ResponseEntity<Map<String, Object>> testProvider(
            @RequestBody ProviderProbeRequest body,
            HttpServletRequest request
    ) {
        LocalAccessGuard.requireLocalAccess(request, "测试 AI 模型连通性仅允许本机或已通过访问密码锁解锁的会话访问");
        try {
            ResolvedAiTarget target = routeResolverService.resolveProbeTarget(body, true);
            String mode = body != null && body.getMode() != null
                    ? body.getMode().trim().toLowerCase(Locale.ROOT)
                    : "chat";

            Map<String, Object> result;
            Boolean detectedNativeSearch = null;
            if ("web_search".equals(mode)) {
                if (webSearchService == null) {
                    result = new LinkedHashMap<>();
                    result.put("success", false);
                    result.put("message", "联网背调服务未初始化");
                } else {
                    result = webSearchService.testNativeWebSearchTarget(target);
                    if (Boolean.TRUE.equals(result.get("success"))) {
                        detectedNativeSearch = true;
                        result.put("suggestedCapabilities", Map.of("supportsNativeSearch", true));
                    }
                }
            } else {
                result = aiService.testTargetConnection(target);
            }

            boolean ok = Boolean.TRUE.equals(result.get("success"));
            Integer latency = result.get("elapsedMs") instanceof Number n ? n.intValue() : null;
            String msg = result.get("message") != null ? String.valueOf(result.get("message")) : "";
            if (!"draft".equals(target.providerId()) && routeResolverService.isProbeMatchingSavedProvider(body, true)) {
                // 仅当是未改动的已存卡 chat 测通或 web_search 测通成功时回写健康状态（避免不支持联网的纯对话卡把整体测通标为 FAIL）
                if (!"web_search".equals(mode) || ok) {
                    routeResolverService.recordProbeOutcome(
                            target.providerId(), ok, msg, latency, null, detectedNativeSearch);
                }
            }
            result.put("mode", mode);
            return ok ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.warn("单卡连通性测试失败: {}", e.getMessage());
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", UserFriendlyErrorTranslator.translate(e, "模型连接测试失败")
            ));
        }
    }

    @PostMapping("/providers/models")
    public ResponseEntity<Map<String, Object>> fetchProviderModels(
            @RequestBody ProviderProbeRequest body,
            HttpServletRequest request
    ) {
        LocalAccessGuard.requireLocalAccess(request, "拉取模型列表仅允许本机或已通过访问密码锁解锁的会话访问");
        try {
            ResolvedAiTarget target = routeResolverService.resolveProbeTarget(body, false);
            Map<String, Object> result = aiService.fetchAvailableModels(target);
            boolean ok = Boolean.TRUE.equals(result.get("success"));
            if (ok && !"draft".equals(target.providerId()) && result.get("models") instanceof List<?> rawList) {
                List<String> modelIds = new ArrayList<>();
                for (Object item : rawList) {
                    if (item instanceof Map<?, ?> m && m.get("id") != null) {
                        String mid = String.valueOf(m.get("id")).trim();
                        if (!mid.isEmpty()) modelIds.add(mid);
                    }
                }
                if (!modelIds.isEmpty() && routeResolverService.isProbeMatchingSavedProvider(body, false)) {
                    routeResolverService.cacheProviderModels(target.providerId(), modelIds);
                }
            }
            return ok ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.warn("拉取渠道模型列表失败: {}", e.getMessage());
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", UserFriendlyErrorTranslator.translate(e, "拉取模型列表失败")
            ));
        }
    }

    @PutMapping("/routes")
    public ResponseEntity<Map<String, Object>> saveRoutes(
            @RequestBody SaveSceneRoutesRequest body,
            HttpServletRequest request
    ) {
        LocalAccessGuard.requireLocalAccess(request, "保存分场景路由配置仅允许本机或已通过访问密码锁解锁的会话访问");
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            AiRouteResolverService.SaveRoutesOutcome outcome = routeResolverService.saveSceneRoutes(body);
            resp.put("success", true);
            resp.put("savedCount", outcome.savedCount());
            resp.put("warnings", outcome.warnings());
            resp.put("routes", routeResolverService.listVisibleSceneRoutes());
            resp.put("message", "分场景模型分工已保存");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        } catch (Exception e) {
            log.error("保存分场景路由失败", e);
            resp.put("success", false);
            resp.put("message", UserFriendlyErrorTranslator.translate(e, "保存场景路由失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    @GetMapping("/usage")
    public ResponseEntity<Map<String, Object>> getUsage(
            @RequestParam(name = "days", defaultValue = "30") int days,
            HttpServletRequest request
    ) {
        LocalAccessGuard.requireLocalAccess(request, "查看本地 AI 用量账本仅允许本机或已通过访问密码锁解锁的会话访问");
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            UsageSummaryDto summary = tokenUsageService.summarize(days);
            resp.put("success", true);
            resp.put("data", summary);
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("查询 AI 用量账本失败", e);
            resp.put("success", false);
            resp.put("message", UserFriendlyErrorTranslator.translate(e, "读取本地用量账本失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    @DeleteMapping("/usage")
    public ResponseEntity<Map<String, Object>> clearUsage(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "清空本地 AI 用量账本仅允许本机或已通过访问密码锁解锁的会话访问");
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            tokenUsageService.clearAll();
            resp.put("success", true);
            resp.put("message", "已清空本地 AI 用量记录");
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("清空 AI 用量账本失败", e);
            resp.put("success", false);
            resp.put("message", UserFriendlyErrorTranslator.translate(e, "清空本地用量记录失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }
}
