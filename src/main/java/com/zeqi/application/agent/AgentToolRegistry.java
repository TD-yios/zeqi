package com.zeqi.application.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.career.AgentCoreContextProvider;
import com.zeqi.application.career.CareerFactSelectorService;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.UserResumeEntity;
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

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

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

    private static final Pattern TAILOR_INTENT_PATTERN = Pattern.compile(
            "(改.{0,6}简历|简历.{0,6}(改|优化|定制|润色|重写|调整|草稿|更新)|定制.{0,6}简历|优化.{0,6}简历|重写.{0,6}简历|润色.{0,6}简历|生成.{0,6}(定制|简历|草稿)|融入.{0,6}(简历|草稿)|更新.{0,6}草稿)"
    );
    private static final Pattern NEGATIVE_TAILOR_INTENT_PATTERN = Pattern.compile(
            "((先)?(不|别|勿|不要|不用|无需|不必|暂不|先不|先别|别帮我|不要帮我|不需要).{0,6}(改|优化|定制|重写|润色|生成|更新|动).{0,6}(简历|草稿)|(简历|草稿).{0,6}(先)?(不|别|勿|不要|不用|无需|不必|暂不|先不|先别).{0,4}(改|优化|定制|重写|润色|生成|更新|动))"
    );

    /** B1: 服务端轻量写入授权判定，仅当显式定制场景、追问续写或用户明确正向表达改简历意图时才开放 tailor_resume_for_job。 */
    public static boolean isTailorIntentAuthorized(ChatRequest req) {
        if (req == null) return false;
        if ("TAILOR_RESUME".equalsIgnoreCase(Objects.toString(req.sceneHint(), "").trim())) return true;
        if (req.questionId() != null && !req.questionId().isBlank()) return true;
        String msg = Objects.toString(req.message(), "");
        if (NEGATIVE_TAILOR_INTENT_PATTERN.matcher(msg).find()) return false;
        return TAILOR_INTENT_PATTERN.matcher(msg).find();
    }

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
                        "resumeId", prop("integer", "指定简历 ID（可选，优先读取原始简历）"),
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
                "仅当用户明确要求针对某岗位改简历/优化简历，或回答先前追问以更新草稿时调用。生成未采纳的候选定制稿（绝不直接覆盖已定稿或自动投递）并返回改动摘要与追问。",
                schema(Map.of(
                        "platform", prop("string", "目标岗位平台，如 boss（本地岗位必填）"),
                        "jobId", prop("integer", "目标本地岗位 ID（本地岗位必填）"),
                        "trackId", prop("integer", "求职方向 ID（可选）"),
                        "resumeId", prop("integer", "指定原始简历 ID（可选，默认使用活跃原始简历）"),
                        "workspaceId", prop("integer", "已有定制草稿 ID（回答追问更新同一草稿时传入）"),
                        "questionId", prop("string", "正在回答的追问 ID（回答追问更新草稿时传入）"),
                        "answer", prop("string", "用户补充的真实经历回答内容（不超过 400 字）"),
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
        return openAiToolsSchema(true);
    }

    public JSONArray openAiToolsSchema(boolean allowTailor) {
        JSONArray arr = new JSONArray();
        for (ToolSpec s : specs.values()) {
            if (!allowTailor && TOOL_TAILOR_RESUME.equals(s.name())) continue;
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
        return jsonPlanToolsDescription(true);
    }

    public String jsonPlanToolsDescription(boolean allowTailor) {
        StringBuilder sb = new StringBuilder();
        for (ToolSpec s : specs.values()) {
            if (!allowTailor && TOOL_TAILOR_RESUME.equals(s.name())) continue;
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
        Long trackId = preferUserLong(ctxReq != null ? ctxReq.trackId() : null, args, "trackId");
        String platform = preferUserStr(ctxReq != null ? ctxReq.platform() : null, args, "platform");
        String minGrade = optStr(args, "minGrade", null);
        String keyword = optStr(args, "keyword", null);
        int limit = Math.max(1, Math.min(10, args.optInt("limit", 6)));

        Map<String, Object> res = toolFacade.listJobs(trackId, platform, minGrade, "ACTIVE", keyword, null, "score", limit, 0);
        Object topTrackId = res.get("trackId");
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
                    row.put("trackId", m.get("trackId") != null ? m.get("trackId") : topTrackId);
                    row.put("title", m.get("title"));
                    row.put("company", m.get("company"));
                    row.put("salary", m.get("salary"));
                    row.put("location", m.get("location"));
                    row.put("grade", m.get("grade"));
                    row.put("totalScore", m.get("totalScore"));
                    Object risks = m.get("vetoReasons") != null ? m.get("vetoReasons") : m.get("riskFlags");
                    row.put("riskFlags", risks);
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
        Long trackId = preferUserLong(ctxReq != null ? ctxReq.trackId() : null, args, "trackId");
        Map<String, Object> detail = toolFacade.getJobDetail(jobRef, platform, jobId, null, trackId, INTERNAL_READ_CTX);
        String sanitized = AgentEgressSanitizer.wrapUntrustedData("岗位详情与背调", json.writeValueAsString(detail));
        return new ToolOutcome(true, sanitized, List.of(), null);
    }

    private ToolOutcome runGetResumeAndFacts(JSONObject args, ChatRequest ctxReq) throws Exception {
        // 用户通过界面显式关联的简历与方向拥有最高优先级，绝不允许模型参数擅自篡改或跨份串读
        Long trackId = preferUserLong(ctxReq != null ? ctxReq.trackId() : null, args, "trackId");
        Long explicitResumeId = preferUserLong(ctxReq != null ? ctxReq.resumeId() : null, args, "resumeId");
        String hint = optStr(args, "targetJobHint", ctxReq != null ? ctxReq.message() : "");
        Map<String, Object> out = new LinkedHashMap<>();
        Long masterId = null;

        // B2: 严格按原始母版溯源，绝不把 AI_OPTIMIZED 优化另存稿当成独立事实依据；
        // 当 userResumeService 就绪但找不到原始母版（例如原稿已删仅剩 AI 优化稿）时，绝不回退 toolFacade 捞回 AI 衍生稿。
        if (userResumeService != null) {
            UserResumeService.ResumeDetailResult resolved = resolveSourceMasterDetail(explicitResumeId, trackId);
            if (resolved != null && resolved.resume() != null) {
                masterId = resolved.resume().getId();
                out.put("resumeId", masterId);
                // 统一使用匿名标识，绝不把含真实姓名的简历档案标题直传大模型
                out.put("resumeTitle", "原始简历 #" + masterId);
                String rawResumeText;
                if (resolved.resume().isManuallyEditedText()) {
                    rawResumeText = resolved.draft() != null ? Objects.toString(resolved.draft().getStructuredMarkdown(), "") : "";
                } else {
                    rawResumeText = resolved.draft() != null && resolved.draft().getStructuredMarkdown() != null
                            && !resolved.draft().getStructuredMarkdown().isBlank()
                            ? resolved.draft().getStructuredMarkdown()
                            : Objects.toString(resolved.sanitizedText(), "");
                    if (rawResumeText.isBlank()) rawResumeText = Objects.toString(resolved.summaryText(), "");
                }
                out.put("resumeMarkdown", AgentEgressSanitizer.clip(
                        AgentEgressSanitizer.sanitizeResume(rawResumeText, Objects.toString(resolved.resume().getTitle(), "")), 4200));
            } else {
                out.put("resumeNotice", explicitResumeId != null
                        ? "未找到该简历对应的原始底稿（AI 优化另存稿不能单独作为事实依据），请先在「简历中心」上传或选择原始简历。"
                        : "尚未上传原始简历（AI 优化另存稿不能单独作为事实依据），请先在「简历中心」上传一份原始简历。");
            }
        } else if (toolFacade != null) {
            try {
                Map<String, Object> r = toolFacade.getResume(trackId);
                if ("AI_OPTIMIZED".equalsIgnoreCase(Objects.toString(r.get("generatedOrigin"), ""))) {
                    out.put("resumeNotice", "当前仅有 AI 优化另存稿，缺少原始简历作为事实依据，请先上传原始简历。");
                } else {
                    Object rid = r.get("resumeId");
                    if (rid instanceof Number n) masterId = n.longValue();
                    out.put("resumeId", rid);
                    out.put("resumeTitle", masterId != null ? "原始简历 #" + masterId : "原始简历");
                    String rawResumeText = Objects.toString(r.get("sanitizedText"), "");
                    if (rawResumeText.isBlank()) rawResumeText = Objects.toString(r.get("summaryText"), "");
                    out.put("resumeMarkdown", AgentEgressSanitizer.clip(
                            AgentEgressSanitizer.sanitizeResume(rawResumeText, Objects.toString(r.get("title"), "")), 4200));
                }
            } catch (Exception e) {
                out.put("resumeNotice", "尚未上传本地简历母版");
            }
        } else {
            out.put("resumeNotice", "尚未上传本地简历母版");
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

    /**
     * B2: 统一原始母版溯源：显式 resumeId → 方向绑定母版 → 全局原始活跃母版（过滤 AI_OPTIMIZED 另存母版）。
     * 若命中 AI_OPTIMIZED 或定制稿，通过 evidenceForScoring 回溯原始底稿，杜绝 AI 自我强化污染。
     */
    private UserResumeService.ResumeDetailResult resolveSourceMasterDetail(Long explicitResumeId, Long trackId) {
        if (userResumeService == null) return null;
        if (explicitResumeId != null && explicitResumeId > 0) {
            return resolveToOriginalMaster(explicitResumeId);
        }
        if (trackId != null && trackId > 0 && jobTrackService != null) {
            try {
                JobTrackEntity track = jobTrackService.getTrackEntityById(trackId);
                if (track != null && track.getResumeId() != null && track.getResumeId() > 0) {
                    UserResumeService.ResumeDetailResult d = resolveToOriginalMaster(track.getResumeId());
                    if (d != null) return d;
                }
            } catch (Exception ignored) {}
        }
        try {
            List<ResumeModels.ResumeSummaryDto> all = userResumeService.listResumes();
            ResumeModels.ResumeSummaryDto fallbackOriginal = null;
            for (ResumeModels.ResumeSummaryDto item : all) {
                if (item == null || "TAILORED".equalsIgnoreCase(item.getResumeKind())) continue;
                if ("AI_OPTIMIZED".equalsIgnoreCase(item.getGeneratedOrigin())) continue;
                if (item.isActive()) {
                    return userResumeService.getResumeDetail(item.getId());
                }
                if (fallbackOriginal == null) fallbackOriginal = item;
            }
            if (fallbackOriginal != null) {
                return userResumeService.getResumeDetail(fallbackOriginal.getId());
            }
            Long globalId = userResumeService.resolveGlobalDefaultMasterResumeId(true);
            if (globalId != null) return resolveToOriginalMaster(globalId);
        } catch (Exception ignored) {}
        return null;
    }

    private UserResumeService.ResumeDetailResult resolveToOriginalMaster(Long resumeId) {
        if (resumeId == null || resumeId <= 0 || userResumeService == null) return null;
        UserResumeService.ResumeDetailResult detail = userResumeService.getResumeDetail(resumeId);
        if (detail == null || detail.resume() == null) return null;
        String kind = detail.resume().getResumeKind();
        String origin = detail.resume().getGeneratedOrigin();
        if ("TAILORED".equalsIgnoreCase(kind) || "AI_OPTIMIZED".equalsIgnoreCase(origin)) {
            try {
                return userResumeService.evidenceForScoring(resumeId);
            } catch (Exception ignored) {
                // 若原始母版已不存在，显式拒绝把 AI 生成稿当原始事实
                return null;
            }
        }
        return detail;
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
        // B1: 服务端二次授权门禁——非明确定制意图/追问续写，绝不允许模型越权写入或覆盖简历草稿
        if (!isTailorIntentAuthorized(ctxReq)) {
            return new ToolOutcome(false,
                    "{\"blocked\":true,\"error\":\"用户本轮未要求生成或修改简历，已拦截写入操作；如需定制请先征得用户确认。\"}",
                    List.of(), "未授权写入简历");
        }

        // 用户显式选中的岗位、方向、简历和草稿拥有最高优先级，绝不允许模型参数越权覆盖
        Long pinnedJobId = ctxReq != null && ctxReq.jobId() != null && ctxReq.jobId() > 0 ? ctxReq.jobId() : null;
        String platform = pinnedJobId != null
                ? preferUserStr(ctxReq.platform(), args, "platform")
                : optStr(args, "platform", ctxReq != null ? ctxReq.platform() : null);
        Long jobId = preferUserLong(pinnedJobId, args, "jobId");
        Long trackId = preferUserLong(ctxReq != null ? ctxReq.trackId() : null, args, "trackId");
        Long explicitResumeId = preferUserLong(ctxReq != null ? ctxReq.resumeId() : null, args, "resumeId");
        Long workspaceId = preferUserLong(ctxReq != null ? ctxReq.workspaceId() : null, args, "workspaceId");
        String questionId = preferUserStr(ctxReq != null ? ctxReq.questionId() : null, args, "questionId");
        String expectedAtRaw = ctxReq != null ? ctxReq.expectedUpdatedAt() : null;
        String focus = optStr(args, "userFocusNote", null);
        boolean answering = questionId != null && !questionId.isBlank();

        // B8: 追问续写模式——直接定位同一份定制草稿并传递 workspaceId + expectedUpdatedAt + questionId + answer
        Long sourceMasterId = null;
        LocalDateTime expectedUpdatedAt = parseLocalDateTimeQuietly(expectedAtRaw);
        String mode = jobId != null && jobId > 0 ? "JOB" : "GENERAL";
        String normalizedPlatform = platform != null ? ScoringModels.normalizePlatform(platform) : null;

        if (answering) {
            if (workspaceId == null || workspaceId <= 0) {
                return new ToolOutcome(false, "{\"error\":\"缺少正在更新的定制草稿标识，请重新点开追问再回答\"}", List.of(), "缺少草稿 ID");
            }
            UserResumeService.ResumeDetailResult wsDetail = userResumeService.getResumeDetail(workspaceId);
            if (wsDetail == null || wsDetail.resume() == null) {
                return new ToolOutcome(false, "{\"error\":\"未找到对应的定制简历草稿\"}", List.of(), "草稿不存在");
            }
            var ws = wsDetail.resume();
            if (ws.getTailorMode() != null && !ws.getTailorMode().isBlank()) mode = ws.getTailorMode();
            if (ws.getTargetPlatform() != null && !ws.getTargetPlatform().isBlank()) normalizedPlatform = ws.getTargetPlatform();
            if (ws.getTargetJobId() != null) jobId = ws.getTargetJobId();
            if (ws.getTargetTrackId() != null) trackId = ws.getTargetTrackId();
            if (expectedUpdatedAt == null) expectedUpdatedAt = ws.getUpdatedAt();
            Long parentId = ws.getPendingCandidate() != null && ws.getPendingCandidate().getSourceResumeId() != null
                    ? ws.getPendingCandidate().getSourceResumeId()
                    : ws.getParentResumeId();
            var masterDetail = resolveSourceMasterDetail(parentId != null ? parentId : explicitResumeId, trackId);
            sourceMasterId = masterDetail != null && masterDetail.resume() != null ? masterDetail.resume().getId() : parentId;
        } else {
            var masterDetail = resolveSourceMasterDetail(explicitResumeId, trackId);
            sourceMasterId = masterDetail != null && masterDetail.resume() != null ? masterDetail.resume().getId() : null;
        }
        if (sourceMasterId == null) {
            return new ToolOutcome(false, "{\"error\":\"请先在「简历中心」上传一份原始简历\"}", List.of(), "未找到原始简历");
        }

        // B1: 手改草稿防误覆盖——非追问续写且未带确认版本时，若同目标已存在未采纳候选稿，直接返回现有草稿卡片而非覆盖
        if (!answering && expectedUpdatedAt == null) {
            UserResumeEntity existing = userResumeService.findOptimization(
                    sourceMasterId, mode, normalizedPlatform, jobId, trackId, workspaceId);
            if (existing == null && jobId != null && jobId > 0) {
                Long defaultTrackId = null;
                if (jobTrackService != null) {
                    try {
                        JobTrackEntity def = jobTrackService.getDefaultTrackEntity();
                        if (def != null) defaultTrackId = def.getId();
                    } catch (Exception ignored) {}
                }
                if (trackId == null && defaultTrackId != null) {
                    existing = userResumeService.findTailorWorkspaceForJob(normalizedPlatform, jobId, defaultTrackId);
                } else if (trackId != null && Objects.equals(trackId, defaultTrackId)) {
                    existing = userResumeService.findTailorWorkspaceForJob(normalizedPlatform, jobId, null);
                }
            }
            if (existing != null && existing.getPendingCandidateJson() != null && !existing.getPendingCandidateJson().isBlank()) {
                UserResumeService.ResumeDetailResult existingDetail = userResumeService.getResumeDetail(existing.getId());
                ResumeModels.ResumeTailorWorkbenchDto prior = existingDetail != null && existingDetail.resume() != null
                        ? existingDetail.resume().getPendingCandidate() : null;
                if (prior != null) {
                    prior.setSavedResumeId(existing.getId());
                    String updatedStr = existingDetail.resume().getUpdatedAt() != null
                            ? existingDetail.resume().getUpdatedAt().toString() : null;
                    AgentCard existingCard = buildTailorCandidateCard(prior, updatedStr, true);
                    Map<String, Object> notice = new LinkedHashMap<>();
                    notice.put("status", "EXISTING_CANDIDATE_PRESERVED");
                    notice.put("savedResumeId", existing.getId());
                    notice.put("message", "该岗位已存在未采纳的定制简历草稿，为避免覆盖你此前的修改已为你保留原草稿。可直接回答卡片中的追问继续完善，或前往简历中心对比与重生成。");
                    return new ToolOutcome(true, AgentEgressSanitizer.sanitizeToolJson(json.writeValueAsString(notice), 2000),
                            List.of(existingCard), null);
                }
            }
        }

        String answerText = null;
        if (answering) {
            String rawAns = optStr(args, "answer", ctxReq != null ? ctxReq.message() : "");
            answerText = AgentEgressSanitizer.clip(stripFollowUpPrefix(rawAns), 380);
            if (answerText.isBlank()) {
                return new ToolOutcome(false, "{\"error\":\"请补充具体的真实经历内容后再更新简历草稿\"}", List.of(), "回答为空");
            }
        }

        ResumeModels.TailorResumeRequest req = ResumeModels.TailorResumeRequest.builder()
                .mode(mode)
                .workspaceId(workspaceId)
                .expectedUpdatedAt(expectedUpdatedAt)
                .questionId(answering ? questionId : null)
                .answer(answering ? answerText : null)
                .platform(normalizedPlatform)
                .jobId(jobId)
                .trackId(trackId)
                .userFocusNote(focus)
                .build();
        ResumeModels.ResumeTailorWorkbenchDto dto = resumeTailorService.tailorResume(sourceMasterId, req);

        String savedUpdatedAt = null;
        if (dto.getSavedResumeId() != null) {
            try {
                var savedDet = userResumeService.getResumeDetail(dto.getSavedResumeId());
                if (savedDet != null && savedDet.resume() != null && savedDet.resume().getUpdatedAt() != null) {
                    savedUpdatedAt = savedDet.resume().getUpdatedAt().toString();
                }
            } catch (Exception ignored) {}
        }

        AgentCard card = buildTailorCandidateCard(dto, savedUpdatedAt, false);
        Map<String, Object> llmSummary = new LinkedHashMap<>();
        llmSummary.put("status", answering ? "CANDIDATE_UPDATED_WITH_ANSWER" : "CANDIDATE_READY");
        llmSummary.put("savedResumeId", dto.getSavedResumeId());
        llmSummary.put("targetJob", Objects.toString(dto.getTargetCompanyName(), "") + " · " + Objects.toString(dto.getTargetJobTitle(), ""));
        llmSummary.put("changeSummary", dto.getChangeSummary());
        llmSummary.put("followUpQuestions", dto.getFollowUpQuestions());
        llmSummary.put("warnings", dto.getWarnings());
        return new ToolOutcome(true, AgentEgressSanitizer.sanitizeToolJson(json.writeValueAsString(llmSummary), 3500), List.of(card), null);
    }

    private static AgentCard buildTailorCandidateCard(
            ResumeModels.ResumeTailorWorkbenchDto dto, String savedUpdatedAt, boolean preservedExisting
    ) {
        Map<String, Object> cardPayload = new LinkedHashMap<>();
        cardPayload.put("savedResumeId", dto.getSavedResumeId());
        cardPayload.put("savedResumeUpdatedAt", savedUpdatedAt);
        cardPayload.put("sourceResumeId", dto.getSourceResumeId());
        cardPayload.put("targetPlatform", dto.getTargetPlatform());
        cardPayload.put("targetJobId", dto.getTargetJobId());
        cardPayload.put("targetTrackId", dto.getTargetTrackId());
        cardPayload.put("targetJobTitle", dto.getTargetJobTitle());
        cardPayload.put("targetCompanyName", dto.getTargetCompanyName());
        cardPayload.put("generationMode", dto.getGenerationMode());
        cardPayload.put("preservedExisting", preservedExisting);
        cardPayload.put("changeSummary", dto.getChangeSummary());
        cardPayload.put("tailoredSummary", dto.getTailoredSummary());
        cardPayload.put("tailoredGreeting", dto.getTailoredGreeting());
        cardPayload.put("changes", dto.getChanges() != null ? dto.getChanges().stream().limit(6).toList() : List.of());
        cardPayload.put("followUpQuestions", dto.getFollowUpQuestions() != null ? dto.getFollowUpQuestions() : List.of());
        cardPayload.put("warnings", dto.getWarnings() != null ? dto.getWarnings() : List.of());
        cardPayload.put("tailoredMarkdownPreview", AgentEgressSanitizer.clip(dto.getTailoredMarkdown(), 1600));
        return new AgentCard("TAILOR_CANDIDATE", cardPayload);
    }

    private static String stripFollowUpPrefix(String raw) {
        if (raw == null) return "";
        String trimmed = raw.strip();
        int idx = trimmed.indexOf("我的实际情况是：");
        if (idx >= 0 && idx < 80) {
            String rest = trimmed.substring(idx + "我的实际情况是：".length()).strip();
            if (!rest.isEmpty()) return rest;
        }
        return trimmed;
    }

    private static LocalDateTime parseLocalDateTimeQuietly(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return LocalDateTime.parse(raw.trim()); }
        catch (Exception ignored) { return null; }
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
            Map<?, ?> jobMap = det.get("job") instanceof Map<?, ?> j
                    ? j
                    : (det.get("basic") instanceof Map<?, ?> b ? b : null);
            if (jobMap != null) {
                title = Objects.toString(jobMap.get("title"), "");
                company = Objects.toString(jobMap.get("company"), "");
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

    private static String preferUserStr(String userExplicit, JSONObject args, String key) {
        if (userExplicit != null && !userExplicit.isBlank()) return userExplicit.trim();
        return optStr(args, key, null);
    }

    private static Long preferUserLong(Long userExplicit, JSONObject args, String key) {
        if (userExplicit != null && userExplicit > 0) return userExplicit;
        return optLong(args, key, null);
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
