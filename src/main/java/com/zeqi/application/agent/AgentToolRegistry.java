package com.zeqi.application.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.career.AgentCoreContextProvider;
import com.zeqi.application.career.CareerFactSelectorService;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.ResumeTailorService;
import com.zeqi.application.scoring.service.UserResumeService;
import com.zeqi.application.toolfacade.ToolExecutionContext;
import com.zeqi.application.toolfacade.ZeQiToolFacade;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.*;

import static com.zeqi.application.agent.AgentModels.*;

/**
 * M4 参谋受控工具注册表（严格三级授权：L1 自动只读 / L2 显式意图预览写入 / L3 仅拉起人工操作界面）。
 * 绝不盲目暴露 MCP 全量工具，永不直接触碰 Playwright DOM 或静默外发投递。
 */
@Slf4j
@Service
public class AgentToolRegistry {

    public static final String TOOL_LIST_JOBS = "list_recommended_jobs";
    public static final String TOOL_GET_JOB_DETAIL = "get_job_detail";
    public static final String TOOL_GET_RESUME_AND_FACTS = "get_resume_and_facts";
    public static final String TOOL_LIST_TRACKS_STATUS = "list_tracks_and_status";
    public static final String TOOL_MARKET_INSIGHTS = "get_market_insights";
    public static final String TOOL_TAILOR_RESUME = "tailor_resume_for_job";
    public static final String TOOL_PROPOSE_MEMORY = "propose_career_memory";
    public static final String TOOL_OPEN_DELIVER_CONFIRM = "open_deliver_confirm";

    public record ToolSpec(String name, String label, AuthLevel authLevel, String description, JSONObject parametersSchema) {}
    public record ToolOutcome(boolean ok, String sanitizedOutput, List<AgentCard> cards, String error) {}

    private static final ToolExecutionContext INTERNAL_READ_CTX =
            new ToolExecutionContext(ToolExecutionContext.CallerChannel.INTERNAL_AGENT, false, true);

    private final ObjectMapper json;
    private final ZeQiToolFacade toolFacade;
    private final UserResumeService userResumeService;
    private final ResumeTailorService resumeTailorService;
    private final JobTrackService jobTrackService;
    private final CareerFactSelectorService factSelector;
    private final AgentCoreContextProvider careerContext;
    private final AgentProposalService proposalService;

    private final Map<String, ToolSpec> specs = new LinkedHashMap<>();

    @Autowired
    public AgentToolRegistry(
            ObjectMapper json,
            @Autowired(required = false) ZeQiToolFacade toolFacade,
            @Autowired(required = false) UserResumeService userResumeService,
            @Autowired(required = false) ResumeTailorService resumeTailorService,
            @Autowired(required = false) JobTrackService jobTrackService,
            @Autowired(required = false) CareerFactSelectorService factSelector,
            @Autowired(required = false) AgentCoreContextProvider careerContext,
            @Autowired(required = false) AgentProposalService proposalService
    ) {
        this.json = json;
        this.toolFacade = toolFacade;
        this.userResumeService = userResumeService;
        this.resumeTailorService = resumeTailorService;
        this.jobTrackService = jobTrackService;
        this.factSelector = factSelector;
        this.careerContext = careerContext;
        this.proposalService = proposalService;
        registerSpecs();
    }

    private void registerSpecs() {
        register(TOOL_LIST_JOBS, "检索本地岗位库", AuthLevel.L1_AUTO_READ,
                "按评分或时间检索用户本机已采集的岗位列表，用于推荐最值得投递的岗位或筛选方向。",
                schema(Map.of(
                        "keyword", prop("string", "岗位或技能关键词（可选）"),
                        "platform", prop("string", "平台代码 boss/liepin/zhilian/51job/soe/wpin/gxrc 或 all"),
                        "trackId", prop("integer", "求职方向 ID（可选）"),
                        "minGrade", prop("string", "最低评级 S/A/B（可选）"),
                        "limit", prop("integer", "返回条数 1~10，默认 6")
                )));
        register(TOOL_GET_JOB_DETAIL, "读取岗位详情与研判", AuthLevel.L1_AUTO_READ,
                "读取单个本地岗位的完整 JD、已有评分、公司背调摘要与风险信号。",
                schema(Map.of(
                        "platform", prop("string", "平台代码，如 boss"),
                        "jobId", prop("integer", "岗位 ID"),
                        "jobRef", prop("string", "可选 jobRef，如 boss:123")
                )));
        register(TOOL_GET_RESUME_AND_FACTS, "读取脱敏简历与已确认经历", AuthLevel.L1_AUTO_READ,
                "读取用户当前活跃原始简历（强制脱敏）及相关的已确认职业经历素材与职业画像。",
                schema(Map.of(
                        "trackId", prop("integer", "求职方向 ID（可选）"),
                        "targetJobHint", prop("string", "目标岗位关键词，用于匹配相关补充经历（可选）")
                )));
        register(TOOL_LIST_TRACKS_STATUS, "查看求职方向与近期进展", AuthLevel.L1_AUTO_READ,
                "查看用户的求职方向列表、投递漏斗、待回复会话与面试日程。",
                schema(Map.of()));
        register(TOOL_MARKET_INSIGHTS, "查询本地市场行情", AuthLevel.L1_AUTO_READ,
                "汇总本地已采集岗位的薪资分位（P25/中位/P75）与高频技能需求。",
                schema(Map.of(
                        "city", prop("string", "城市名（可选）"),
                        "keyword", prop("string", "岗位方向或关键词（可选）")
                )));
        register(TOOL_TAILOR_RESUME, "生成岗位定制简历草稿", AuthLevel.L2_EXPLICIT_WRITE,
                "仅当用户明确要求针对某岗位改简历/优化简历时调用。生成未采纳的候选定制稿（绝不直接覆盖已定稿或自动投递）并返回改动摘要与追问。",
                schema(Map.of(
                        "platform", prop("string", "目标岗位平台，如 boss（本地岗位必填）"),
                        "jobId", prop("integer", "目标本地岗位 ID（本地岗位必填）"),
                        "trackId", prop("integer", "求职方向 ID（可选）"),
                        "resumeId", prop("integer", "指定母版简历 ID（可选，默认使用活跃原始母版）"),
                        "userFocusNote", prop("string", "用户特别强调的侧重点或补充说明（可选）")
                )));
        register(TOOL_PROPOSE_MEMORY, "提议记住真实经历或偏好", AuthLevel.L2_EXPLICIT_WRITE,
                "当用户在对话中主动提到简历里没写的新增真实经历、量化成果或明确求职底线/偏好时调用。仅生成待用户确认的提案卡片，绝不静默写库。",
                schema(Map.of(
                        "isCareerFact", prop("boolean", "true 表示真实做过的职业经历/成果；false 表示求职偏好、顾虑或复盘"),
                        "title", prop("string", "简短标题（不超过 30 字）"),
                        "content", prop("string", "客观还原用户原话的真实事实或偏好，绝不夸大或编造（不超过 300 字）"),
                        "experienceAnchor", prop("string", "所属公司或职位（可选，仅真实经历填写）"),
                        "reuseScope", prop("string", "ALL_RELATED | TRACK_ONLY | PERSONAL_ONLY，默认 ALL_RELATED")
                )));
        register(TOOL_OPEN_DELIVER_CONFIRM, "拉起人工投递确认", AuthLevel.L3_UI_HANDOFF,
                "当用户明确表示准备投递某个本地岗位时，仅返回前端拉起人工确认弹窗的卡片，绝不自动发送消息。",
                schema(Map.of(
                        "platform", prop("string", "平台代码，如 boss"),
                        "jobId", prop("integer", "本地岗位 ID")
                )));
    }

    private void register(String name, String label, AuthLevel level, String desc, JSONObject params) {
        specs.put(name, new ToolSpec(name, label, level, desc, params));
    }

    public ToolSpec spec(String name) {
        return specs.get(name);
    }

    public Collection<ToolSpec> allSpecs() {
        return specs.values();
    }

    public JSONArray openAiToolsSchema() {
        JSONArray arr = new JSONArray();
        for (ToolSpec s : specs.values()) {
            arr.put(new JSONObject()
                    .put("type", "function")
                    .put("function", new JSONObject()
                            .put("name", s.name())
                            .put("description", s.description())
                            .put("parameters", s.parametersSchema())));
        }
        return arr;
    }

    public String jsonPlanToolsDescription() {
        StringBuilder sb = new StringBuilder();
        for (ToolSpec s : specs.values()) {
            sb.append("- ").append(s.name()).append(" [").append(s.authLevel().name()).append("]: ")
                    .append(s.description()).append(" 参数: ").append(s.parametersSchema().optJSONObject("properties")).append("\n");
        }
        return sb.toString();
    }

    public ToolOutcome execute(String sessionId, String toolName, JSONObject args, ChatRequest ctxReq) {
        ToolSpec spec = specs.get(toolName);
        if (spec == null) {
            return new ToolOutcome(false, "{\"error\":\"未授权或不存在的工具\"}", List.of(), "未授权工具: " + toolName);
        }
        JSONObject safeArgs = args != null ? args : new JSONObject();
        try {
            return switch (toolName) {
                case TOOL_LIST_JOBS -> runListJobs(safeArgs, ctxReq);
                case TOOL_GET_JOB_DETAIL -> runGetJobDetail(safeArgs, ctxReq);
                case TOOL_GET_RESUME_AND_FACTS -> runGetResumeAndFacts(safeArgs, ctxReq);
                case TOOL_LIST_TRACKS_STATUS -> runListTracksAndStatus();
                case TOOL_MARKET_INSIGHTS -> runMarketInsights(safeArgs);
                case TOOL_TAILOR_RESUME -> runTailorResume(safeArgs, ctxReq);
                case TOOL_PROPOSE_MEMORY -> runProposeMemory(sessionId, safeArgs, ctxReq);
                case TOOL_OPEN_DELIVER_CONFIRM -> runOpenDeliverConfirm(safeArgs, ctxReq);
                default -> new ToolOutcome(false, "{\"error\":\"未知工具\"}", List.of(), "未知工具");
            };
        } catch (Exception e) {
            log.warn("参谋工具 {} 执行失败: {}", toolName, e.getMessage());
            String msg = AgentEgressSanitizer.clip(AgentEgressSanitizer.sanitizeField(e.getMessage()), 180);
            if (msg.isBlank()) msg = "工具暂时不可用";
            return new ToolOutcome(false, new JSONObject().put("error", msg).toString(), List.of(), msg);
        }
    }

    private ToolOutcome runListJobs(JSONObject args, ChatRequest ctxReq) throws Exception {
        if (toolFacade == null) return new ToolOutcome(false, "{\"error\":\"岗位库服务未就绪\"}", List.of(), "岗位库未就绪");
        Long trackId = optLong(args, "trackId", ctxReq != null ? ctxReq.trackId() : null);
        String platform = optStr(args, "platform", ctxReq != null ? ctxReq.platform() : null);
        String minGrade = optStr(args, "minGrade", null);
        String keyword = optStr(args, "keyword", null);
        int limit = Math.max(1, Math.min(10, args.optInt("limit", 6)));

        Map<String, Object> res = toolFacade.listJobs(trackId, platform, minGrade, "ACTIVE", keyword, null, "score", limit, 0);
        List<AgentCard> cards = new ArrayList<>();
        Object rawItems = res.get("items");
        if (rawItems instanceof List<?> list && !list.isEmpty()) {
            List<Map<String, Object>> compact = new ArrayList<>();
            for (int i = 0; i < Math.min(5, list.size()); i++) {
                if (list.get(i) instanceof Map<?, ?> m) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("platform", m.get("platform"));
                    row.put("platformLabel", m.get("platformLabel"));
                    row.put("jobId", m.get("jobId"));
                    row.put("jobRef", m.get("jobRef"));
                    row.put("trackId", m.get("trackId"));
                    row.put("title", m.get("title"));
                    row.put("company", m.get("company"));
                    row.put("salary", m.get("salary"));
                    row.put("location", m.get("location"));
                    row.put("grade", m.get("grade"));
                    row.put("totalScore", m.get("totalScore"));
                    row.put("riskFlags", m.get("riskFlags"));
                    compact.add(row);
                }
            }
            if (!compact.isEmpty()) {
                cards.add(new AgentCard("JOB_RECOMMENDATIONS", Map.of("items", compact, "total", res.getOrDefault("total", compact.size()))));
            }
        }
        String sanitized = AgentEgressSanitizer.wrapUntrustedData("本地岗位列表", json.writeValueAsString(res));
        return new ToolOutcome(true, sanitized, cards, null);
    }

    private ToolOutcome runGetJobDetail(JSONObject args, ChatRequest ctxReq) throws Exception {
        if (toolFacade == null) return new ToolOutcome(false, "{\"error\":\"岗位库服务未就绪\"}", List.of(), "岗位库未就绪");
        String jobRef = optStr(args, "jobRef", null);
        String platform = optStr(args, "platform", ctxReq != null ? ctxReq.platform() : null);
        Long jobId = optLong(args, "jobId", ctxReq != null ? ctxReq.jobId() : null);
        Long trackId = optLong(args, "trackId", ctxReq != null ? ctxReq.trackId() : null);
        Map<String, Object> detail = toolFacade.getJobDetail(jobRef, platform, jobId, null, trackId, INTERNAL_READ_CTX);
        String sanitized = AgentEgressSanitizer.wrapUntrustedData("岗位详情与背调", json.writeValueAsString(detail));
        return new ToolOutcome(true, sanitized, List.of(), null);
    }

    private ToolOutcome runGetResumeAndFacts(JSONObject args, ChatRequest ctxReq) throws Exception {
        Long trackId = optLong(args, "trackId", ctxReq != null ? ctxReq.trackId() : null);
        String hint = optStr(args, "targetJobHint", ctxReq != null ? ctxReq.message() : "");
        Map<String, Object> out = new LinkedHashMap<>();
        Long masterId = null;
        if (toolFacade != null) {
            try {
                Map<String, Object> r = toolFacade.getResume(trackId);
                Object rid = r.get("resumeId");
                if (rid instanceof Number n) masterId = n.longValue();
                out.put("resumeId", rid);
                out.put("resumeTitle", AgentEgressSanitizer.sanitizeField(Objects.toString(r.get("title"), "")));
                String rawResumeText = Objects.toString(r.get("sanitizedText"), "");
                if (rawResumeText.isBlank()) rawResumeText = Objects.toString(r.get("summaryText"), "");
                out.put("resumeMarkdown", AgentEgressSanitizer.clip(
                        AgentEgressSanitizer.sanitizeResume(rawResumeText, Objects.toString(r.get("title"), "")), 4200));
            } catch (Exception e) {
                out.put("resumeNotice", "尚未上传本地简历母版");
            }
        }
        if (careerContext != null) {
            var core = careerContext.core(trackId, masterId, hint);
            if (!core.text().isBlank()) out.put("careerProfile", core.text());
        }
        if (factSelector != null) {
            List<String> facts = factSelector.forJob(trackId, masterId, hint, 6);
            if (!facts.isEmpty()) out.put("confirmedFacts", facts);
        }
        String sanitized = AgentEgressSanitizer.sanitizeToolJson(json.writeValueAsString(out), 5500);
        return new ToolOutcome(true, sanitized, List.of(), null);
    }

    private ToolOutcome runListTracksAndStatus() throws Exception {
        if (toolFacade == null) return new ToolOutcome(false, "{\"error\":\"状态服务未就绪\"}", List.of(), "状态服务未就绪");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tracks", toolFacade.listTracks(false));
        out.put("dailyStatus", toolFacade.getDailyStatus(3, 8, INTERNAL_READ_CTX));
        return new ToolOutcome(true, AgentEgressSanitizer.sanitizeToolJson(json.writeValueAsString(out), 5000), List.of(), null);
    }

    private ToolOutcome runMarketInsights(JSONObject args) throws Exception {
        if (toolFacade == null) return new ToolOutcome(false, "{\"error\":\"行情服务未就绪\"}", List.of(), "行情服务未就绪");
        Map<String, Object> res = toolFacade.marketInsights(
                optStr(args, "city", null), optStr(args, "keyword", null), null);
        return new ToolOutcome(true, AgentEgressSanitizer.sanitizeToolJson(json.writeValueAsString(res), 4500), List.of(), null);
    }

    private ToolOutcome runTailorResume(JSONObject args, ChatRequest ctxReq) throws Exception {
        if (resumeTailorService == null || userResumeService == null) {
            return new ToolOutcome(false, "{\"error\":\"简历定制服务未就绪\"}", List.of(), "简历定制服务未就绪");
        }
        String platform = optStr(args, "platform", ctxReq != null ? ctxReq.platform() : null);
        Long jobId = optLong(args, "jobId", ctxReq != null ? ctxReq.jobId() : null);
        Long trackId = optLong(args, "trackId", ctxReq != null ? ctxReq.trackId() : null);
        Long resumeId = optLong(args, "resumeId", ctxReq != null ? ctxReq.resumeId() : null);
        String focus = optStr(args, "userFocusNote", null);

        if (resumeId == null) {
            resumeId = userResumeService.getCurrentProfileActiveResumeId();
            if (resumeId == null) resumeId = userResumeService.resolveGlobalDefaultMasterResumeId(true);
        }
        if (resumeId == null) {
            return new ToolOutcome(false, "{\"error\":\"请先在「简历中心」上传一份原始简历\"}", List.of(), "未找到原始简历");
        }

        ResumeModels.TailorResumeRequest req = ResumeModels.TailorResumeRequest.builder()
                .mode(jobId != null && jobId > 0 ? "JOB" : "GENERAL")
                .platform(platform != null ? ScoringModels.normalizePlatform(platform) : null)
                .jobId(jobId)
                .trackId(trackId)
                .userFocusNote(focus)
                .build();
        ResumeModels.ResumeTailorWorkbenchDto dto = resumeTailorService.tailorResume(resumeId, req);

        Map<String, Object> cardPayload = new LinkedHashMap<>();
        cardPayload.put("savedResumeId", dto.getSavedResumeId());
        cardPayload.put("sourceResumeId", dto.getSourceResumeId());
        cardPayload.put("targetPlatform", dto.getTargetPlatform());
        cardPayload.put("targetJobId", dto.getTargetJobId());
        cardPayload.put("targetJobTitle", dto.getTargetJobTitle());
        cardPayload.put("targetCompanyName", dto.getTargetCompanyName());
        cardPayload.put("generationMode", dto.getGenerationMode());
        cardPayload.put("changeSummary", dto.getChangeSummary());
        cardPayload.put("tailoredSummary", dto.getTailoredSummary());
        cardPayload.put("tailoredGreeting", dto.getTailoredGreeting());
        cardPayload.put("changes", dto.getChanges() != null ? dto.getChanges().stream().limit(6).toList() : List.of());
        cardPayload.put("followUpQuestions", dto.getFollowUpQuestions() != null ? dto.getFollowUpQuestions() : List.of());
        cardPayload.put("warnings", dto.getWarnings() != null ? dto.getWarnings() : List.of());
        cardPayload.put("tailoredMarkdownPreview", AgentEgressSanitizer.clip(dto.getTailoredMarkdown(), 1600));

        AgentCard card = new AgentCard("TAILOR_CANDIDATE", cardPayload);
        Map<String, Object> llmSummary = new LinkedHashMap<>();
        llmSummary.put("status", "CANDIDATE_READY");
        llmSummary.put("savedResumeId", dto.getSavedResumeId());
        llmSummary.put("targetJob", Objects.toString(dto.getTargetCompanyName(), "") + " · " + Objects.toString(dto.getTargetJobTitle(), ""));
        llmSummary.put("changeSummary", dto.getChangeSummary());
        llmSummary.put("followUpQuestions", dto.getFollowUpQuestions());
        llmSummary.put("warnings", dto.getWarnings());
        return new ToolOutcome(true, AgentEgressSanitizer.sanitizeToolJson(json.writeValueAsString(llmSummary), 3500), List.of(card), null);
    }

    private ToolOutcome runProposeMemory(String sessionId, JSONObject args, ChatRequest ctxReq) throws Exception {
        if (proposalService == null) {
            return new ToolOutcome(false, "{\"error\":\"记忆提案服务未就绪\"}", List.of(), "提案服务未就绪");
        }
        boolean isFact = args.optBoolean("isCareerFact", true);
        String title = optStr(args, "title", isFact ? "补充经历" : "求职偏好");
        String content = optStr(args, "content", "");
        String anchor = optStr(args, "experienceAnchor", "");
        String scope = optStr(args, "reuseScope", "ALL_RELATED");
        Long trackId = optLong(args, "trackId", ctxReq != null ? ctxReq.trackId() : null);

        ProposalDto prop = proposalService.proposeMemory(sessionId, isFact, title, content, anchor, scope, trackId, null);
        Map<String, Object> cardPayload = new LinkedHashMap<>();
        cardPayload.put("proposalId", prop.id());
        cardPayload.put("proposalType", prop.proposalType());
        cardPayload.put("title", prop.title());
        cardPayload.put("content", prop.summary());
        cardPayload.put("status", prop.status());
        cardPayload.put("payload", prop.payload());
        return new ToolOutcome(
                true,
                new JSONObject().put("proposalId", prop.id()).put("status", "PENDING_USER_CONFIRMATION").toString(),
                List.of(new AgentCard("MEMORY_PROPOSAL", cardPayload)),
                null
        );
    }

    private ToolOutcome runOpenDeliverConfirm(JSONObject args, ChatRequest ctxReq) {
        String platform = ScoringModels.normalizePlatform(optStr(args, "platform", ctxReq != null ? ctxReq.platform() : "boss"));
        Long jobId = optLong(args, "jobId", ctxReq != null ? ctxReq.jobId() : null);
        if (jobId == null || jobId <= 0) {
            return new ToolOutcome(false, "{\"error\":\"缺少有效的岗位 ID\"}", List.of(), "缺少岗位 ID");
        }
        // 校验岗位真实存在且绝不触发任何自动投递
        String title = "";
        String company = "";
        if (toolFacade != null) {
            Map<String, Object> det = toolFacade.getJobDetail(null, platform, jobId, null,
                    ctxReq != null ? ctxReq.trackId() : null, INTERNAL_READ_CTX);
            if (det.get("basic") instanceof Map<?, ?> b) {
                title = Objects.toString(b.get("title"), "");
                company = Objects.toString(b.get("company"), "");
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", "OPEN_DELIVER_CONFIRM");
        payload.put("platform", platform);
        payload.put("jobId", jobId);
        payload.put("jobTitle", title);
        payload.put("company", company);
        payload.put("href", "/" + platform + "?jobId=" + jobId);
        return new ToolOutcome(
                true,
                new JSONObject().put("handoff", "OPEN_DELIVER_CONFIRM").put("platform", platform).put("jobId", jobId).toString(),
                List.of(new AgentCard("UI_HANDOFF", payload)),
                null
        );
    }

    private static JSONObject schema(Map<String, JSONObject> props) {
        JSONObject p = new JSONObject();
        props.forEach(p::put);
        return new JSONObject().put("type", "object").put("properties", p);
    }

    private static JSONObject prop(String type, String description) {
        return new JSONObject().put("type", type).put("description", description);
    }

    private static String optStr(JSONObject o, String key, String fallback) {
        if (o != null && o.has(key) && !o.isNull(key)) {
            String v = o.optString(key, "").strip();
            if (!v.isEmpty()) return v;
        }
        return fallback;
    }

    private static Long optLong(JSONObject o, String key, Long fallback) {
        if (o != null && o.has(key) && !o.isNull(key)) {
            Object raw = o.opt(key);
            if (raw instanceof Number n && n.longValue() > 0) return n.longValue();
            if (raw instanceof String s && !s.isBlank()) {
                try {
                    long parsed = Long.parseLong(s.trim());
                    if (parsed > 0) return parsed;
                } catch (NumberFormatException ignore) {}
            }
        }
        return fallback;
    }
}
