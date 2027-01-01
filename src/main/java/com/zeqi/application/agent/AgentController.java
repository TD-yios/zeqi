package com.zeqi.application.agent;

import com.zeqi.application.security.AuthLockService;
import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.application.service.AiChatStreamClient;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.zeqi.application.agent.AgentModels.*;

@Slf4j
@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
public class AgentController {
    private final AgentStore store;
    private final AgentWorkbenchService workbench;
    private final AgentRuntimeService runtime;
    private final AgentProposalService proposals;

    private final ConcurrentHashMap<String, AiChatStreamClient.RequestCancelScope> activeRuns = new ConcurrentHashMap<>();
    private final ExecutorService streamExecutor = Executors.newVirtualThreadPerTaskExecutor();

    @ModelAttribute
    void protect(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        LocalAccessGuard.requireLocalAccess(request, "请在本机或已解锁会话中使用择栖参谋");
        if (!"GET".equals(request.getMethod()) && !"HEAD".equals(request.getMethod())
                && !AuthLockService.CSRF_HEADER_VALUE.equals(request.getHeader(AuthLockService.CSRF_HEADER_NAME))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请通过择栖页面操作");
        }
    }

    @GetMapping("/workbench")
    public WorkbenchBrief workbench() {
        return workbench.buildBrief();
    }

    @GetMapping("/sessions")
    public List<SessionSummary> listSessions() {
        return store.listSessions(30);
    }

    @GetMapping("/sessions/{id}")
    public SessionDetail getSession(@PathVariable String id) {
        SessionSummary summary = store.findSession(id);
        if (summary == null) throw new IllegalArgumentException("未找到该历史对话");
        return new SessionDetail(summary, store.listRecentMessages(id, 100), store.listProposalsForSession(id));
    }

    @DeleteMapping("/sessions/{id}")
    public Map<String, Object> deleteSession(@PathVariable String id) {
        store.deleteSession(id);
        return Map.of("success", true);
    }

    @PostMapping("/chat")
    public TurnResult chat(@RequestBody ChatRequest req) {
        return runtime.runTurn(req, null);
    }

    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody ChatRequest req) {
        SseEmitter emitter = new SseEmitter(180_000L);
        String runId = UUID.randomUUID().toString();
        AiChatStreamClient.RequestCancelScope scope = new AiChatStreamClient.RequestCancelScope();
        activeRuns.put(runId, scope);

        Runnable cleanup = () -> {
            scope.cancel();
            activeRuns.remove(runId);
        };
        emitter.onCompletion(() -> activeRuns.remove(runId));
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        streamExecutor.submit(() -> {
            try (var ignored = scope.bindToCurrentThread()) {
                sendEvent(emitter, "start", Map.of("runId", runId));
                TurnResult result = runtime.runTurn(req, new AgentRuntimeService.TurnListener() {
                    @Override public void onTrace(ToolTrace trace) { sendEvent(emitter, "trace", trace); }
                    @Override public void onCard(AgentCard card) { sendEvent(emitter, "card", card); }
                    @Override public void onDelta(String text) { sendEvent(emitter, "delta", Map.of("text", text)); }
                });
                sendEvent(emitter, "done", result);
                emitter.complete();
            } catch (BudgetExceededException be) {
                sendEvent(emitter, "error", Map.of("code", "BUDGET_EXCEEDED", "message", be.getMessage()));
                emitter.complete();
            } catch (IllegalArgumentException iae) {
                sendEvent(emitter, "error", Map.of("code", "BAD_REQUEST", "message", iae.getMessage()));
                emitter.complete();
            } catch (Exception e) {
                log.warn("参谋流式回复异常: {}", e.getMessage());
                sendEvent(emitter, "error", Map.of("code", "RUNTIME_ERROR",
                        "message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "参谋暂时无法回复，请稍后重试")));
                emitter.complete();
            } finally {
                activeRuns.remove(runId);
            }
        });
        return emitter;
    }

    @PostMapping("/chat/{runId}/cancel")
    public Map<String, Object> cancelRun(@PathVariable String runId) {
        AiChatStreamClient.RequestCancelScope scope = activeRuns.remove(runId);
        if (scope != null) scope.cancel();
        return Map.of("cancelled", scope != null);
    }

    @PostMapping("/proposals/{id}/confirm")
    public ProposalDto confirmProposal(@PathVariable String id, @RequestBody(required = false) Map<String, Object> overrides) {
        return proposals.confirm(id, overrides);
    }

    @PostMapping("/proposals/{id}/reject")
    public ProposalDto rejectProposal(@PathVariable String id) {
        return proposals.reject(id);
    }

    @PostMapping("/proposals/{id}/undo")
    public ProposalDto undoProposal(@PathVariable String id) {
        return proposals.undo(id);
    }

    @PutMapping("/settings")
    public Map<String, Object> updateSettings(@RequestBody Map<String, Object> body) {
        if (body != null && body.get("dailyTokenBudget") instanceof Number n) {
            store.updateDailyTokenBudget(n.longValue());
        }
        if (body != null && body.get("agentEnabled") instanceof Boolean enabled) {
            store.updateAgentEnabled(enabled);
        }
        return Map.of(
                "dailyTokenBudget", store.dailyTokenBudget(),
                "agentEnabled", store.isAgentEnabled()
        );
    }

    private static void sendEvent(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (Exception ignore) {}
    }

    @ExceptionHandler({IllegalArgumentException.class, ConflictException.class, BudgetExceededException.class})
    public ResponseEntity<Map<String, String>> handleError(RuntimeException e) {
        int status = e instanceof ConflictException ? 409 : e instanceof BudgetExceededException ? 429 : 400;
        return ResponseEntity.status(status).body(Map.of("message", Objects.toString(e.getMessage(), "请求失败")));
    }
}
