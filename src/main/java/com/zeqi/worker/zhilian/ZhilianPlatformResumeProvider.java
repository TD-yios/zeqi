package com.zeqi.worker.zhilian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitUntilState;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.scoring.dto.PlatformResumeModels;
import com.zeqi.application.scoring.dto.PlatformResumeModels.PlatformResumeFetchResult;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.PlatformResumeProvider;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.utils.PlatformWebReadUtils;
import com.zeqi.worker.utils.PlatformWebReadUtils.CapturedJson;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 智联招聘「在线简历」只读同步实现（TODO-11，2026-12-28 登录态真机实测校准）。
 * <p>
 * 严格单向只读（平台 → 择栖）：短生命周期临时 Tab 访问 https://i.zhaopin.com/resume，
 * 捕获同站点 JSON 并按同简历身份合并全部章节与附件清单，辅以清洗后的 DOM 容器抽取兜底（绝不落库页头/页脚/ICP 样板）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ZhilianPlatformResumeProvider implements PlatformResumeProvider {

    private static final String DOMAIN = "zhaopin.com";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    public static final String ZHILIAN_RESUME_URL = "https://i.zhaopin.com/resume";
    private static final long POST_FIRST_CAPTURE_SETTLE_MS = 1_000L;
    private static final long MIN_MULTI_CAPTURE_WINDOW_MS = 1_200L;

    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Autowired(required = false)
    private BrowserDiagnosticsService diagnosticsService;

    @Override
    public boolean supportsResumeSync(String platform) {
        return ScoringModels.PLATFORM_ZHILIAN.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public PlatformResumeFetchResult fetchOnlineResume(String platform) {
        if (playwrightManager == null) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN,
                    PlatformResumeModels.STATUS_ERROR, "浏览器管理器未就绪");
        }
        String key = PlatformWebReadUtils.toManagerPlatformKey(ScoringModels.PLATFORM_ZHILIAN);
        if (!playwrightManager.isLoggedIn(key) && !playwrightManager.hasSavedSession(key)) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN,
                    PlatformResumeModels.STATUS_NOT_LOGGED_IN, "请先登录智联招聘后再同步在线简历");
        }
        try {
            return playwrightManager.callWithReadOnlyTab(key, this::fetchZhilianOnlineResumeInTab);
        } catch (Exception e) {
            log.warn("智联只读同步在线简历失败: {}", e.getMessage());
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN,
                    PlatformResumeModels.STATUS_ERROR, "读取智联在线简历失败，请确认登录状态后重试");
        }
    }

    private PlatformResumeFetchResult fetchZhilianOnlineResumeInTab(Page page) {
        long startMs = System.currentTimeMillis();
        boolean detailedDiag = diagnosticsService != null && diagnosticsService.isDetailedEnabled();
        List<CapturedJson> capturedBodies = new CopyOnWriteArrayList<>();
        AtomicLong lastCaptureAtMs = new AtomicLong(0L);
        AtomicLong firstUsableAtMs = new AtomicLong(0L);

        page.onRequestFinished(req -> {
            try {
                Response resp = req.response();
                if (resp != null && PlatformWebReadUtils.isResumeApiUrl(resp.url(), DOMAIN)
                        && !isZhilianResumeNoiseUrl(resp.url())) {
                    PlatformWebReadUtils.captureJsonBodySafe(resp, capturedBodies, c ->
                            lastCaptureAtMs.set(System.currentTimeMillis()));
                }
            } catch (Exception ignored) {}
        });

        page.navigate(ZHILIAN_RESUME_URL, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        PlatformWebReadUtils.waitUntil(page, () -> {
            if (isVerify(page) || isLogin(page)) return true;
            MergedResume merged = mergeCapturedResumesDetailed(capturedBodies);
            if (merged == null) return false;
            long now = System.currentTimeMillis();
            long firstAt = firstUsableAtMs.compareAndSet(0L, now) ? now : firstUsableAtMs.get();
            long quietMs = now - Math.max(firstAt, lastCaptureAtMs.get());
            long elapsedSinceFirst = now - firstAt;
            return quietMs >= POST_FIRST_CAPTURE_SETTLE_MS && elapsedSinceFirst >= MIN_MULTI_CAPTURE_WINDOW_MS;
        }, 10_000);

        if (isVerify(page)) {
            if (platformRiskCooldown != null) platformRiskCooldown.recordPause(ScoringModels.PLATFORM_ZHILIAN, Instant.now());
            recordZhilianResumeDiag(detailedDiag, "RISK_PAUSED", startMs, page, capturedBodies, null, "NONE", 0, 0);
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN,
                    PlatformResumeModels.STATUS_RISK_PAUSED, "读取智联在线简历时触发安全验证，已暂停保护账号");
        }
        if (isLogin(page)) {
            recordZhilianResumeDiag(detailedDiag, "NOT_LOGGED_IN", startMs, page, capturedBodies, null, "NONE", 0, 0);
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN,
                    PlatformResumeModels.STATUS_NOT_LOGGED_IN, "智联招聘登录态已失效，请重新登录");
        }

        MergedResume merged = mergeCapturedResumesDetailed(capturedBodies);
        if (merged == null) {
            List<CapturedJson> directBodies = PlatformWebReadUtils.fetchCandidateJsonInPage(page, List.of(
                    "https://fe-api.zhaopin.com/c/i/resume",
                    "https://fe-api.zhaopin.com/c/i/resume/detail",
                    "https://fe-api.zhaopin.com/c/i/user/resume/detail"
            ));
            if (!directBodies.isEmpty()) {
                capturedBodies.addAll(directBodies);
                merged = mergeCapturedResumesDetailed(capturedBodies);
            }
        }

        LinkedHashSet<String> attachments = new LinkedHashSet<>();
        if (merged != null && merged.attachments() != null) attachments.addAll(merged.attachments());
        attachments.addAll(collectCapturedAttachments(capturedBodies));
        attachments.addAll(PlatformWebReadUtils.extractAttachmentNamesFromDom(page));

        String markdown = merged != null ? merged.markdown() : null;
        String chosenSource = merged != null ? "API" : "NONE";
        if (markdown == null || PlatformWebReadUtils.countEffectiveChars(markdown) < PlatformWebReadUtils.MIN_USABLE_RESUME_CHARS) {
            // [PIT-13] 实测智联简历页根容器为 #root（旧 class 选择器全为 0）；但仅在 JSON 不可用时兜底，避免 DOM 对项目 slice(0,2) 折叠丢项（2026-12-28 真机实证）
            String domText = PlatformWebReadUtils.extractResumeDomText(page,
                    List.of("[class*='resume-detail']", "[class*='resume-content']", ".resume-main",
                            "[class*='resume-box']", "[class*='resume-wrap']", "main", "#root"),
                    "智联招聘在线简历");
            if (domText != null) {
                markdown = domText;
                chosenSource = "DOM";
            }
        }

        if (markdown == null || PlatformWebReadUtils.countEffectiveChars(markdown) < PlatformWebReadUtils.MIN_USABLE_RESUME_CHARS) {
            log.info("智联在线简历正文未确认（落地页={}，捕获接口={}，附件={}）",
                    PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)),
                    PlatformWebReadUtils.summarizeApiPaths(capturedBodies), attachments.size());
            recordZhilianResumeDiag(detailedDiag, "EMPTY", startMs, page, capturedBodies, merged, "NONE", 0, attachments.size());
            String hint = attachments.isEmpty()
                    ? "未在智联招聘读取到完整的在线简历正文，请先完善智联在线简历或直接导入本地 PDF / Word 简历"
                    : "智联在线简历正文较空（检测到 " + attachments.size() + " 份平台附件），建议直接上传本地 PDF / Word 简历原件";
            return new PlatformResumeFetchResult(
                    ScoringModels.PLATFORM_ZHILIAN, PlatformResumeModels.STATUS_EMPTY, hint,
                    "智联招聘在线简历", null, PlatformResumeModels.SOURCE_ONLINE_RESUME,
                    new ArrayList<>(attachments)
            );
        }

        String title = merged != null && merged.title() != null && !merged.title().isBlank()
                ? merged.title() : "智联招聘在线简历";
        String identityHash = merged != null && merged.resumeIdentity() != null && !merged.resumeIdentity().isBlank()
                ? PlatformWebReadUtils.sha256Hex("zhilian:resume:" + merged.resumeIdentity()) : null;
        String sourceIdentity = identityHash != null ? "zhilian:" + identityHash : null;
        log.info("智联在线简历只读同步成功：title={}, chars={}, attachments={}", title, markdown.length(), attachments.size());
        recordZhilianResumeDiag(detailedDiag, "SUCCESS", startMs, page, capturedBodies, merged, chosenSource,
                markdown.length(), attachments.size());
        return new PlatformResumeFetchResult(
                ScoringModels.PLATFORM_ZHILIAN,
                PlatformResumeModels.STATUS_SUCCESS,
                "已从智联招聘同步在线简历",
                title,
                markdown,
                PlatformResumeModels.SOURCE_ONLINE_RESUME,
                new ArrayList<>(attachments),
                sourceIdentity
        );
    }

    private void recordZhilianResumeDiag(
            boolean detailedDiag,
            String outcome,
            long startMs,
            Page page,
            List<CapturedJson> capturedBodies,
            MergedResume merged,
            String source,
            int chars,
            int attachmentCount
    ) {
        if (!detailedDiag || diagnosticsService == null || !diagnosticsService.isDetailedEnabled()) {
            return;
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("outcome", outcome);
        meta.put("source", source);
        meta.put("elapsedMs", Math.max(0L, System.currentTimeMillis() - startMs));
        meta.put("landingUrl", PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)));
        meta.put("capturedJsonCount", capturedBodies != null ? capturedBodies.size() : 0);
        meta.put("chars", chars);
        meta.put("attachments", attachmentCount);
        if (merged != null) {
            meta.put("sections", merged.sectionCountsSummary());
            meta.put("mergedResponses", merged.mergedResponseCount());
        }
        if (capturedBodies != null && !capturedBodies.isEmpty()) {
            meta.put("apiPaths", PlatformWebReadUtils.summarizeApiPaths(capturedBodies));
            String schemas = PlatformWebReadUtils.summarizeCapturedJsonSchemasForDiag(capturedBodies, 6, 380);
            if (!schemas.isEmpty()) {
                meta.put("schemas", schemas);
            }
        }
        String level = "SUCCESS".equals(outcome) ? "INFO" : "WARN";
        diagnosticsService.record(
                ScoringModels.PLATFORM_ZHILIAN,
                BrowserDiagnosticsService.CAT_COLLECT_DIAG,
                level,
                "ZHILIAN_RESUME_SYNC_RESULT",
                "智联在线简历同步：" + outcome,
                meta
        );
    }

    // ==================== 纯函数静态解析与多响应聚合（支持单测） ====================

    public record ParsedPlatformResume(String title, String markdown, List<String> attachments) {}

    private record ParsedResumeSections(
            String resumeIdentity,
            String title,
            LinkedHashMap<String, String> baseFacts,
            String advantage,
            boolean explicitAdvantage,
            LinkedHashSet<String> expectLines,
            LinkedHashSet<String> skills,
            LinkedHashSet<String> workBlocks,
            LinkedHashSet<String> projectBlocks,
            LinkedHashSet<String> eduBlocks,
            LinkedHashSet<String> attachments
    ) {
        boolean hasHistory() {
            return !workBlocks.isEmpty() || !projectBlocks.isEmpty() || !eduBlocks.isEmpty();
        }

        boolean hasSubstantiveContent() {
            boolean hasProfile = !baseFacts.isEmpty() && explicitAdvantage;
            return hasHistory() || hasProfile || !expectLines.isEmpty() || !skills.isEmpty();
        }

        boolean hasAnySignal() {
            return hasSubstantiveContent() || !baseFacts.isEmpty() || explicitAdvantage || !attachments.isEmpty();
        }

        int sectionKindsCount() {
            int c = 0;
            if (!baseFacts.isEmpty()) c++;
            if (advantage != null && !advantage.isBlank()) c++;
            if (!expectLines.isEmpty()) c++;
            if (!skills.isEmpty()) c++;
            if (!workBlocks.isEmpty()) c++;
            if (!projectBlocks.isEmpty()) c++;
            if (!eduBlocks.isEmpty()) c++;
            return c;
        }
    }

    private record MergedResume(
            String resumeIdentity,
            String title,
            String markdown,
            List<String> attachments,
            String sectionCountsSummary,
            int mergedResponseCount
    ) {}

    static boolean isZhilianResumeNoiseUrl(String rawUrl) {
        String path = PlatformWebReadUtils.platformPath(rawUrl, DOMAIN);
        if (path.isEmpty()) return false;
        // [PIT-13] 排除智联 88KB 字典接口 /resume/common 与经历数组恒空的 /resume/analysis/abstract 等噪声接口（2026-12-28 真机实证）
        return path.contains("/resume/common")
                || path.contains("/resume/completion")
                || path.contains("/resume/diagnosis")
                || path.contains("/resume/top-services")
                || path.contains("/resume/nlp-result")
                || path.contains("/resume/analysis/")
                || path.contains("/resumecheck/");
    }

    public static ParsedPlatformResume pickBestResume(List<CapturedJson> bodies) {
        MergedResume merged = mergeCapturedResumesDetailed(bodies);
        return merged == null ? null : new ParsedPlatformResume(merged.title(), merged.markdown(), merged.attachments());
    }

    private static MergedResume mergeCapturedResumesDetailed(List<CapturedJson> bodies) {
        if (bodies == null || bodies.isEmpty()) return null;

        Map<String, List<ParsedResumeSections>> groupedByIdentity = new LinkedHashMap<>();
        List<ParsedResumeSections> anonymousBody = new ArrayList<>();
        List<ParsedResumeSections> anonymousAttachmentsOnly = new ArrayList<>();

        for (CapturedJson b : bodies) {
            if (b == null || !PlatformWebReadUtils.isResumeApiUrl(b.url(), DOMAIN) || isZhilianResumeNoiseUrl(b.url())) {
                continue;
            }
            ParsedResumeSections part = parseResumeSections(b.body());
            if (part == null || !part.hasAnySignal()) continue;
            if (part.resumeIdentity() != null && !part.resumeIdentity().isBlank()) {
                groupedByIdentity.computeIfAbsent(part.resumeIdentity(), k -> new ArrayList<>()).add(part);
            } else if (!part.hasSubstantiveContent() && part.baseFacts().isEmpty() && !part.explicitAdvantage()
                    && !part.attachments().isEmpty()) {
                anonymousAttachmentsOnly.add(part);
            } else {
                anonymousBody.add(part);
            }
        }

        if (groupedByIdentity.isEmpty() && anonymousBody.isEmpty()) return null;

        // 按同一份简历聚合：存在多份简历身份时仅共享纯附件响应，严禁将匿名正文混拼进不同简历；先过滤 <30 字再按章节数排序
        MergedResume best = null;
        int bestSections = -1;
        int bestChars = -1;
        if (!groupedByIdentity.isEmpty()) {
            boolean singleIdentity = groupedByIdentity.size() == 1;
            for (var entry : groupedByIdentity.entrySet()) {
                List<ParsedResumeSections> combined = new ArrayList<>(entry.getValue());
                if (singleIdentity) {
                    combined.addAll(anonymousBody);
                }
                combined.addAll(anonymousAttachmentsOnly);
                MergedResume cand = buildMergedResume(entry.getKey(), combined);
                if (cand == null) continue;
                int chars = PlatformWebReadUtils.countEffectiveChars(cand.markdown());
                if (chars < PlatformWebReadUtils.MIN_USABLE_RESUME_CHARS) continue;
                int sec = countMarkdownSections(cand.markdown());
                if (sec > bestSections || (sec == bestSections && chars > bestChars)) {
                    best = cand;
                    bestSections = sec;
                    bestChars = chars;
                }
            }
        } else {
            List<ParsedResumeSections> allAnon = new ArrayList<>(anonymousBody);
            allAnon.addAll(anonymousAttachmentsOnly);
            MergedResume cand = buildMergedResume(null, allAnon);
            if (cand != null && PlatformWebReadUtils.countEffectiveChars(cand.markdown()) >= PlatformWebReadUtils.MIN_USABLE_RESUME_CHARS) {
                best = cand;
            }
        }
        return best;
    }

    private static List<String> collectCapturedAttachments(List<CapturedJson> bodies) {
        if (bodies == null || bodies.isEmpty()) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (CapturedJson b : bodies) {
            if (b == null || !PlatformWebReadUtils.isResumeApiUrl(b.url(), DOMAIN) || isZhilianResumeNoiseUrl(b.url())) {
                continue;
            }
            ParsedResumeSections part = parseResumeSections(b.body());
            if (part != null && part.attachments() != null) {
                out.addAll(part.attachments());
            }
        }
        return new ArrayList<>(out);
    }

    private static MergedResume buildMergedResume(String identity, List<ParsedResumeSections> parts) {
        if (parts == null || parts.isEmpty()) return null;
        LinkedHashMap<String, String> baseFacts = new LinkedHashMap<>();
        String advantage = null;
        boolean explicitAdvantage = false;
        LinkedHashSet<String> expectLines = new LinkedHashSet<>();
        LinkedHashSet<String> skills = new LinkedHashSet<>();
        LinkedHashSet<String> workBlocks = new LinkedHashSet<>();
        LinkedHashSet<String> projectBlocks = new LinkedHashSet<>();
        LinkedHashSet<String> eduBlocks = new LinkedHashSet<>();
        LinkedHashSet<String> attachments = new LinkedHashSet<>();
        int usedCount = 0;

        for (ParsedResumeSections p : parts) {
            usedCount++;
            for (var e : p.baseFacts().entrySet()) {
                baseFacts.putIfAbsent(e.getKey(), e.getValue());
            }
            if (p.advantage() != null && !p.advantage().isBlank()) {
                if (p.explicitAdvantage() && !explicitAdvantage) {
                    advantage = p.advantage();
                    explicitAdvantage = true;
                } else if (p.explicitAdvantage() == explicitAdvantage
                        && (advantage == null || p.advantage().length() > advantage.length())) {
                    advantage = p.advantage();
                }
            }
            expectLines.addAll(p.expectLines());
            skills.addAll(p.skills());
            workBlocks.addAll(p.workBlocks());
            projectBlocks.addAll(p.projectBlocks());
            eduBlocks.addAll(p.eduBlocks());
            attachments.addAll(p.attachments());
        }

        boolean hasHistory = !workBlocks.isEmpty() || !projectBlocks.isEmpty() || !eduBlocks.isEmpty();
        boolean hasProfile = !baseFacts.isEmpty() && explicitAdvantage;
        boolean hasContent = hasHistory || hasProfile || !expectLines.isEmpty() || !skills.isEmpty();
        if (!hasContent) return null;

        List<String> baseLines = new ArrayList<>();
        for (var e : baseFacts.entrySet()) {
            baseLines.add(e.getKey() + "：" + e.getValue());
        }
        String md = PlatformWebReadUtils.buildResumeMarkdown(
                "智联招聘在线简历",
                String.join("；", baseLines),
                advantage,
                new ArrayList<>(expectLines),
                new ArrayList<>(skills),
                new ArrayList<>(workBlocks),
                new ArrayList<>(projectBlocks),
                new ArrayList<>(eduBlocks)
        );
        String summary = "base=" + baseFacts.size()
                + ",adv=" + (advantage != null && !advantage.isBlank() ? 1 : 0)
                + ",expect=" + expectLines.size()
                + ",skill=" + skills.size()
                + ",work=" + workBlocks.size()
                + ",proj=" + projectBlocks.size()
                + ",edu=" + eduBlocks.size();
        return new MergedResume(identity, "智联招聘在线简历", md, new ArrayList<>(attachments), summary, usedCount);
    }

    private static int countMarkdownSections(String md) {
        if (md == null || md.isBlank()) return 0;
        int count = 0;
        for (String line : md.split("\\r?\\n")) {
            if (line.startsWith("## ")) count++;
        }
        return count;
    }

    public static ParsedPlatformResume parseResumeResponse(CapturedJson snapshot) {
        if (snapshot == null || !PlatformWebReadUtils.isResumeApiUrl(snapshot.url(), DOMAIN)
                || isZhilianResumeNoiseUrl(snapshot.url())) {
            return null;
        }
        return parseResumeJsonSnapshot(snapshot.body());
    }

    public static ParsedPlatformResume parseResumeJsonSnapshot(String body) {
        ParsedResumeSections sections = parseResumeSections(body);
        if (sections == null || !sections.hasSubstantiveContent()) return null;
        MergedResume built = buildMergedResume(sections.resumeIdentity(), List.of(sections));
        return built == null ? null : new ParsedPlatformResume(built.title(), built.markdown(), built.attachments());
    }

    private static ParsedResumeSections parseResumeSections(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(body);
            if (!validResumeEnvelope(root)) return null;
            JsonNode outerData = validResumeEnvelope(root.get("data")) ? root.get("data") : root;
            JsonNode data = unwrapResumeNode(root, 0);
            if (data == null || !data.isObject()) return null;

            JsonNode business = PlatformWebReadUtils.firstObject(data, "Business", "business");
            String resumeIdentity = firstNonZeroIdentity(
                    PlatformWebReadUtils.firstText(data, "resumeNumber", "resumeId", "resumeNo"),
                    PlatformWebReadUtils.firstText(business, "resumeNumber", "resumeId"),
                    PlatformWebReadUtils.firstText(outerData, "resumeNumber", "resumeId")
            );

            // 1. 基础信息（[PIT-13] 智联 /c/i/resume 中 Profile 为长度为 1 的数组，extend.workYearShow 含可读年限）
            JsonNode profile = firstObjectOrFirstArrayElement(data,
                    "Profile", "userInfo", "baseInfo", "basicInfo", "personalInfo", "userMaster", "resumeBase");
            JsonNode extend = PlatformWebReadUtils.firstObject(data, "extend", "Extend");
            LinkedHashMap<String, String> baseFacts = new LinkedHashMap<>();
            addFact(baseFacts, "学历", firstHumanText(profile, data,
                    "eduHighestLevelTranslation", "eduHighestLevelTranslationCn", "eduDisplay",
                    "educationName", "degreeName", "education", "degree", "highestDegree"));
            addFact(baseFacts, "工作年限", resolveWorkYears(extend, profile, business, data));
            addFact(baseFacts, "所在城市", firstHumanText(profile, data,
                    "currentCityTranslation", "cityName", "currentCityName", "city", "liveCity"));
            addFact(baseFacts, "求职状态", firstHumanText(profile, data,
                    "currentStatusTranslationCN", "currentStatusTranslation", "jobStatusName", "currentStatus", "jobStatus"));

            // 2. 个人优势（[PIT-13] 智联 /c/i/resume 中 SelfEvaluate 为数组，正文在 selfEvaContent）
            String selfEvaluateText = extractSelfEvaluateArrayText(data);
            JsonNode evalObj = PlatformWebReadUtils.firstObject(data,
                    "evaluation", "selfEvaluation", "personalAdvantage", "comment", "SelfEvaluate");
            String explicitAdvText = PlatformWebReadUtils.firstNonBlank(
                    selfEvaluateText,
                    PlatformWebReadUtils.firstText(data, "selfEvaluation", "advantage", "personalAdvantage", "selfDesc", "selfComment", "selfEvaluate"),
                    PlatformWebReadUtils.firstText(profile, "selfEvaluation", "advantage", "selfComment"),
                    PlatformWebReadUtils.firstText(evalObj, "selfEvaContent", "content", "description", "comment", "text", "summary"));
            String advantage = PlatformWebReadUtils.firstNonBlank(
                    explicitAdvText,
                    PlatformWebReadUtils.firstText(data, "summary", "introduce", "comment", "highlight"),
                    PlatformWebReadUtils.firstText(profile, "summary", "comment"));
            boolean hasExplicitAdvantage = explicitAdvText != null && !explicitAdvText.isBlank();

            // 3. 求职意向（[PIT-13] 优先取 UnifiedPurpose / resolvedUnifiedPurposes / fullTimePurposeList，避免重复）
            LinkedHashSet<String> expectLines = new LinkedHashSet<>();
            JsonNode intents = PlatformWebReadUtils.firstArray(data,
                    "UnifiedPurpose", "resolvedUnifiedPurposes", "fullTimePurposeList",
                    "intentionList", "jobIntentionList", "expectList", "jobIntentions", "purposes", "purpose");
            if (intents != null) {
                for (JsonNode it : intents) {
                    addExpectLine(expectLines, it);
                }
            } else {
                JsonNode singleIntent = PlatformWebReadUtils.firstObject(data, "jobIntention", "intention", "expectInfo", "purpose");
                if (singleIntent != null) addExpectLine(expectLines, singleIntent);
            }

            // 4. 专业技能（[PIT-13] 智联为单数 ProfessionalSkill[]，字段为 proskillName，辅以工作经历 skillTagList[].name）
            LinkedHashSet<String> skills = new LinkedHashSet<>();
            for (String skillKey : List.of("ProfessionalSkill", "skillList", "skills", "skillTags", "professionalSkills", "specialSkills")) {
                JsonNode skillArr = PlatformWebReadUtils.getFieldIgnoreCase(data, skillKey);
                if (skillArr != null && skillArr.isArray()) {
                    skills.addAll(PlatformWebReadUtils.extractStringList(skillArr,
                            "proskillName", "skillName", "name", "tagName", "title"));
                }
            }

            // 5. 工作经历与实习经历
            LinkedHashSet<String> workBlocks = new LinkedHashSet<>();
            JsonNode works = firstArrayOrWrappedList(data,
                    "WorkExperience", "workExperiences", "workExpList", "workExperienceList", "workList");
            if (works != null) {
                for (JsonNode w : works) {
                    if (w == null || !w.isObject()) continue;
                    JsonNode tagList = PlatformWebReadUtils.firstArray(w, "skillTagList");
                    if (tagList != null) {
                        skills.addAll(PlatformWebReadUtils.extractStringList(tagList, "name", "skillName"));
                    }
                    String comp = PlatformWebReadUtils.firstText(w, "companyName", "orgName", "company");
                    String role = PlatformWebReadUtils.firstText(w, "jobTitle", "positionName", "position", "title", "jobName");
                    String period = buildPeriod(
                            PlatformWebReadUtils.firstText(w, "startDate", "beginDate", "startTime", "dateStart", "startDateFormat"),
                            PlatformWebReadUtils.firstText(w, "endDate", "endTime", "dateEnd", "endDateFormat"));
                    String desc = PlatformWebReadUtils.firstText(w,
                            "workDesc", "jobDescription", "workDescription", "jobDesc", "workContent",
                            "description", "content", "responsibility", "duty", "duties", "performance", "achievements", "summary", "detail");
                    if (comp == null && role == null && desc == null) continue;
                    StringBuilder wb = new StringBuilder("### ");
                    wb.append(PlatformWebReadUtils.firstNonBlank(comp, "企业经历"));
                    if (role != null) wb.append(" · ").append(role);
                    if (!period.isBlank()) wb.append("（").append(period).append("）");
                    if (desc != null) wb.append("\n").append(desc);
                    workBlocks.add(wb.toString());
                }
            }
            JsonNode practices = firstArrayOrWrappedList(data, "PracticeExperience", "practiceExperiences");
            if (practices != null) {
                for (JsonNode pr : practices) {
                    if (pr == null || !pr.isObject()) continue;
                    String name = PlatformWebReadUtils.firstText(pr, "pracName", "practiceName", "name", "title");
                    String period = buildPeriod(
                            PlatformWebReadUtils.firstText(pr, "pracStartDate", "pracStartDateFormat", "startDate"),
                            PlatformWebReadUtils.firstText(pr, "pracEndDate", "pracEndDateFormat", "endDate"));
                    String desc = PlatformWebReadUtils.firstText(pr, "pracDesc", "description", "content");
                    if (name == null && desc == null) continue;
                    StringBuilder wb = new StringBuilder("### ");
                    wb.append(PlatformWebReadUtils.firstNonBlank(name, "实践经历"));
                    if (!period.isBlank()) wb.append("（").append(period).append("）");
                    if (desc != null) wb.append("\n").append(desc);
                    workBlocks.add(wb.toString());
                }
            }

            // 6. 项目经历（[PIT-13] 智联官方前端核证 ProjectExperience 使用 proExpProjectName / proExpProjectDesc / proExpStartDate / proExpEndDate）
            LinkedHashSet<String> projectBlocks = new LinkedHashSet<>();
            JsonNode projects = firstArrayOrWrappedList(data,
                    "ProjectExperience", "projectExperiences", "projectExpList", "projectList", "projects", "projectInfoList");
            if (projects != null) {
                for (JsonNode p : projects) {
                    if (p == null || !p.isObject()) continue;
                    String name = PlatformWebReadUtils.firstText(p,
                            "proExpProjectName", "projectName", "projName", "name", "title", "projectTitle");
                    String role = PlatformWebReadUtils.firstText(p,
                            "proExpRole", "role", "roleName", "projectRole", "position", "jobTitle");
                    String period = buildPeriod(
                            PlatformWebReadUtils.firstText(p, "proExpStartDate", "proExpStartDateFormat",
                                    "projectStartDate", "startDate", "beginDate", "startTime", "dateStart"),
                            PlatformWebReadUtils.firstText(p, "proExpEndDate", "proExpEndDateFormat",
                                    "projectEndDate", "endDate", "endTime", "dateEnd"));
                    String desc = PlatformWebReadUtils.firstText(p,
                            "proExpProjectDesc", "projectDescription", "projectDesc", "projectContent", "projectDuty",
                            "description", "responsibility", "duty", "duties", "content", "detail", "summary");
                    String perf = PlatformWebReadUtils.firstText(p,
                            "projectPerformance", "performance", "achievement", "achievements");
                    if (name == null && desc == null && perf == null) continue;
                    StringBuilder pb = new StringBuilder("### ");
                    pb.append(PlatformWebReadUtils.firstNonBlank(name, "项目经历"));
                    if (role != null) pb.append(" · ").append(role);
                    if (!period.isBlank()) pb.append("（").append(period).append("）");
                    if (desc != null) pb.append("\n").append(desc);
                    if (perf != null && (desc == null || !desc.contains(perf))) {
                        pb.append("\n项目成果：").append(perf);
                    }
                    projectBlocks.add(pb.toString());
                }
            }

            // 7. 教育经历（[PIT-13] 智联 /c/i/resume 全带 edu 前缀：eduSchoolName / eduMajorV / eduBackgroundTranslation / eduStartDate / eduEndDate）
            LinkedHashSet<String> eduBlocks = new LinkedHashSet<>();
            JsonNode edus = firstArrayOrWrappedList(data,
                    "EducationExperience", "educationExperiences", "educationList", "eduExpList",
                    "eduList", "eduExperiences", "educations", "educationBackground", "eduBackground");
            if (edus != null) {
                for (JsonNode e : edus) {
                    if (e == null || !e.isObject()) continue;
                    String school = PlatformWebReadUtils.firstText(e, "eduSchoolName", "schoolName", "school", "university", "collegeName");
                    String major = firstHumanText(e, null, "eduMajorV", "majorName", "major", "specialty", "speciality");
                    String degree = firstHumanText(e, null,
                            "eduBackgroundTranslation", "eduLevelName", "educationLevelName",
                            "educationName", "degreeName", "degree", "education");
                    String period = buildPeriod(
                            PlatformWebReadUtils.firstText(e, "eduStartDate", "eduStartDateFormat",
                                    "startDate", "beginDate", "startTime", "dateStart"),
                            PlatformWebReadUtils.firstText(e, "eduEndDate", "eduEndDateFormat",
                                    "endDate", "endTime", "dateEnd"));
                    String line = String.join(" · ", Arrays.asList(school, major, degree).stream()
                            .filter(s -> s != null && !s.isBlank()).toList());
                    if (!line.isBlank()) {
                        eduBlocks.add("- " + line + (!period.isBlank() ? "（" + period + "）" : ""));
                    }
                }
            }

            // 8. 附件简历（兼容 /c/i/resume 与 cgate.zhaopin.com/resumeapi/parseMultiple/getFileList 的 fileList[]）
            LinkedHashSet<String> attachments = new LinkedHashSet<>();
            for (String attKey : List.of("fileList", "attachmentList", "attachments", "annexList", "attachResumes", "AtachResume")) {
                JsonNode attArr = PlatformWebReadUtils.getFieldIgnoreCase(data, attKey);
                if (attArr == null && outerData != data && outerData != null && outerData.isObject()) {
                    attArr = PlatformWebReadUtils.getFieldIgnoreCase(outerData, attKey);
                }
                if (attArr != null && attArr.isArray()) {
                    attachments.addAll(PlatformWebReadUtils.extractStringList(attArr, "fileName", "name", "attachName", "title"));
                }
            }

            return new ParsedResumeSections(
                    resumeIdentity, "智联招聘在线简历", baseFacts, advantage, hasExplicitAdvantage,
                    expectLines, skills, workBlocks, projectBlocks, eduBlocks, attachments
            );
        } catch (Exception e) {
            return null;
        }
    }

    private static void addExpectLine(LinkedHashSet<String> out, JsonNode it) {
        if (it == null || !it.isObject()) return;
        String pos = firstHumanText(it, null,
                "pnewPreferredJobTypeTranslation", "pnewPreferredJobTypeFirstTranslation",
                "preferredJobTypeTranslation", "preferredJobTypeFirstTranslation",
                "positionName", "jobTypeName", "expectJobName", "subJobTypeName", "title");
        String city = firstHumanText(it, null,
                "preferredLocationTranslation", "preferredLocationFirstTranslation",
                "preferredCityDistrictTranslation", "cityName", "workCity", "city");
        String sal = firstHumanText(it, null,
                "preferredSalaryTranslation", "salaryDesc", "salaryName", "salary");
        if (sal == null || sal.isBlank()) {
            Integer lo = PlatformWebReadUtils.parseOptionalPositiveInt(it, "preferredSalaryMin", "minSalary", "salaryMin");
            Integer hi = PlatformWebReadUtils.parseOptionalPositiveInt(it, "preferredSalaryMax", "maxSalary", "salaryMax");
            int[] range = PlatformWebReadUtils.normalizeSalaryRangeToK(lo, hi);
            if (range != null && range[0] > 0 && range[1] >= range[0]) {
                sal = range[0] == range[1] ? range[0] + "K" : range[0] + "-" + range[1] + "K";
            }
        }
        String line = PlatformWebReadUtils.buildExpectLabel(pos, city, sal);
        if (!line.isBlank()) out.add("- " + line);
    }

    private static String extractSelfEvaluateArrayText(JsonNode data) {
        JsonNode node = PlatformWebReadUtils.getFieldIgnoreCase(data, "SelfEvaluate");
        if (node == null || node.isNull()) return null;
        if (node.isTextual()) {
            String s = node.asText().trim();
            return s.isEmpty() ? null : s;
        }
        if (node.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode el : node) {
                if (el == null || el.isNull()) continue;
                String s = el.isTextual()
                        ? el.asText().trim()
                        : PlatformWebReadUtils.firstText(el, "selfEvaContent", "content", "description", "text", "comment");
                if (s != null && !s.isBlank()) parts.add(s.trim());
            }
            return parts.isEmpty() ? null : String.join("\n", parts);
        }
        return null;
    }

    private static JsonNode firstObjectOrFirstArrayElement(JsonNode parent, String... keys) {
        if (parent == null || !parent.isObject() || keys == null) return null;
        for (String key : keys) {
            JsonNode v = PlatformWebReadUtils.getFieldIgnoreCase(parent, key);
            if (v == null || v.isNull()) continue;
            if (v.isObject() && !v.isEmpty()) return v;
            if (v.isArray() && !v.isEmpty()) {
                JsonNode first = v.get(0);
                if (first != null && first.isObject() && !first.isEmpty()) return first;
            }
        }
        return null;
    }

    private static JsonNode firstArrayOrWrappedList(JsonNode parent, String... keys) {
        if (parent == null || !parent.isObject() || keys == null) return null;
        for (String key : keys) {
            JsonNode v = PlatformWebReadUtils.getFieldIgnoreCase(parent, key);
            if (v == null || v.isNull()) continue;
            if (v.isArray() && !v.isEmpty()) return v;
            if (v.isObject()) {
                JsonNode inner = PlatformWebReadUtils.firstArray(v, "list", "items", "data", "records");
                if (inner != null) return inner;
            }
        }
        return null;
    }

    private static String firstNonZeroIdentity(String... candidates) {
        if (candidates == null) return null;
        for (String c : candidates) {
            if (c != null && !c.isBlank() && !"0".equals(c.trim())) {
                return c.trim();
            }
        }
        return null;
    }

    private static String resolveWorkYears(JsonNode extend, JsonNode profile, JsonNode business, JsonNode data) {
        String label = PlatformWebReadUtils.firstNonBlank(
                firstHumanText(extend, null, "workYearShow"),
                firstHumanText(profile, data, "workYearsName", "yearWorkingTranslation", "workExperience"));
        if (label != null && !label.matches("-?\\d+")) {
            return label;
        }
        for (String raw : new String[]{
                PlatformWebReadUtils.firstText(extend, "workYearShow"),
                PlatformWebReadUtils.firstText(profile, "workYears", "workingYears", "userWorkYears"),
                PlatformWebReadUtils.firstText(business, "workyears"),
                PlatformWebReadUtils.firstText(data, "workYears", "workingYears")
        }) {
            if (raw == null) continue;
            String trimmed = raw.trim();
            if (trimmed.matches("\\d{1,2}")) {
                int years = Integer.parseInt(trimmed);
                if (years > 0 && years <= 60) return years + "年";
            }
        }
        return null;
    }

    private static String firstHumanText(JsonNode primary, JsonNode fallback, String... keys) {
        for (JsonNode src : new JsonNode[]{primary, fallback}) {
            if (src == null || !src.isObject()) continue;
            for (String key : keys) {
                String v = PlatformWebReadUtils.firstText(src, key);
                if (v != null && !v.isBlank() && !v.matches("-?\\d+")) {
                    return v.trim();
                }
            }
        }
        return null;
    }

    private static boolean validResumeEnvelope(JsonNode root) {
        return PlatformWebReadUtils.validBusinessEnvelope(root, Set.of("0", "200"), "status", Set.of("0", "1", "200", "ok"), false);
    }

    private static JsonNode unwrapResumeNode(JsonNode node, int depth) {
        if (node == null || depth > 4) return node;
        if (node.isTextual()) {
            String trimmed = node.asText().trim();
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                try {
                    JsonNode parsed = MAPPER.readTree(trimmed);
                    if (!validResumeEnvelope(parsed)) return null;
                    return unwrapResumeNode(parsed, depth + 1);
                } catch (Exception ignored) {}
            }
            return null;
        }
        if (!node.isObject() || !validResumeEnvelope(node)) return null;
        for (String key : List.of("data", "resumeDetail", "resumeContent", "resume", "detail", "userResume")) {
            JsonNode child = PlatformWebReadUtils.getFieldIgnoreCase(node, key);
            if (child == null || child.isNull()) continue;
            if (child.isTextual()) {
                JsonNode parsedStr = unwrapResumeNode(child, depth + 1);
                if (parsedStr != null && parsedStr.isObject() && hasResumeSectionKeys(parsedStr)) return parsedStr;
            } else if (child.isObject()) {
                if (!validResumeEnvelope(child)) {
                    if ("data".equalsIgnoreCase(key)) return null;
                    continue;
                }
                JsonNode unwrapped = unwrapResumeNode(child, depth + 1);
                if (unwrapped != null && unwrapped.isObject() && hasResumeSectionKeys(unwrapped)) return unwrapped;
            }
        }
        JsonNode dataField = node.get("data");
        if (dataField != null && dataField.isObject()) {
            return validResumeEnvelope(dataField) ? dataField : null;
        }
        return node;
    }

    private static boolean hasResumeSectionKeys(JsonNode n) {
        return PlatformWebReadUtils.firstArray(n,
                "WorkExperience", "workExperiences", "workExpList", "workExperienceList", "workList",
                "EducationExperience", "educationExperiences", "educationList", "eduExpList", "eduList",
                "ProjectExperience", "projectExperiences", "projectExpList", "projectList", "projects",
                "ProfessionalSkill", "skillList", "skills", "professionalSkills",
                "UnifiedPurpose", "resolvedUnifiedPurposes", "fullTimePurposeList", "purpose",
                "Profile", "SelfEvaluate", "fileList") != null
                || PlatformWebReadUtils.firstText(n, "selfEvaluation", "advantage", "personalAdvantage", "eduDisplay") != null;
    }

    private static void addFact(LinkedHashMap<String, String> out, String label, String val) {
        if (val != null && !val.isBlank()) out.putIfAbsent(label, val.trim());
    }

    private static String buildPeriod(String start, String end) {
        return PlatformWebReadUtils.formatResumePeriod(start, end);
    }

    private static boolean isVerify(Page page) {
        String url = PlatformWebReadUtils.safePageUrl(page);
        if (PlatformWebReadUtils.isCommonVerificationUrl(url)) return true;
        try {
            return page.locator(".nc-container:visible, #nc_1_n1z:visible, .geetest_panel:visible, iframe[src*='captcha']:visible").count() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isLogin(Page page) {
        String url = PlatformWebReadUtils.safePageUrl(page);
        if (url.isBlank()) return false;
        try {
            URI uri = URI.create(url);
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.ROOT) : "";
            return "passport.zhaopin.com".equals(host) || "login.zhaopin.com".equals(host)
                    || path.contains("/login") || path.contains("/signin");
        } catch (Exception e) {
            return false;
        }
    }
}
