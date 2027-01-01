package com.zeqi.application.agent;

import com.zeqi.application.career.AgentMemoryService;
import com.zeqi.application.career.CareerModels;
import com.zeqi.application.career.CareerModels.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import static com.zeqi.application.agent.AgentModels.*;

/**
 * M4 L2 写操作提案服务：所有参谋提议写入的经历素材/长期记忆必须先以 PENDING 预览卡落盘，
 * 经用户明确点击「确认记住」才写入 agent_memory_item，并支持撤销防覆写校验。
 */
@Service
public class AgentProposalService {
    public static final String TYPE_SAVE_CAREER_FACT = "SAVE_CAREER_FACT";
    public static final String TYPE_SAVE_MEMORY_NOTE = "SAVE_MEMORY_NOTE";

    private final AgentStore store;
    private final AgentMemoryService memoryService;

    @Autowired
    public AgentProposalService(AgentStore store, @Autowired(required = false) AgentMemoryService memoryService) {
        this.store = store;
        this.memoryService = memoryService;
    }

    public ProposalDto proposeMemory(String sessionId, boolean isCareerFact, String title, String content,
                                     String experienceAnchor, String reuseScope, Long trackId, String category) {
        String cleanTitle = AgentEgressSanitizer.clip(AgentEgressSanitizer.sanitizeField(title), 40);
        String cleanContent = AgentEgressSanitizer.clip(AgentEgressSanitizer.sanitizeField(content), 400);
        if (cleanContent.isBlank()) throw new IllegalArgumentException("提案内容不能为空");
        if (cleanTitle.isBlank()) cleanTitle = isCareerFact ? "补充经历" : "求职偏好";

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("isCareerFact", isCareerFact);
        payload.put("title", cleanTitle);
        payload.put("content", cleanContent);
        if (isCareerFact) {
            payload.put("category", Category.CAREER_FACT.name());
            payload.put("experienceAnchor", AgentEgressSanitizer.clip(AgentEgressSanitizer.sanitizeField(experienceAnchor), 120));
            String scope = reuseScope != null && !reuseScope.isBlank() ? reuseScope.trim().toUpperCase() : Scope.ALL_RELATED.name();
            if (!scope.equals("ALL_RELATED") && !scope.equals("TRACK_ONLY") && !scope.equals("PERSONAL_ONLY")) {
                scope = Scope.ALL_RELATED.name();
            }
            // B5: 指定方向缺失时绝不静默扩大为 ALL_RELATED，安全收窄为仅个人记录
            if (scope.equals("TRACK_ONLY") && trackId == null) scope = Scope.PERSONAL_ONLY.name();
            payload.put("reuseScope", scope);
            if (trackId != null) payload.put("trackId", trackId);
        } else {
            String cat = category != null && !category.isBlank() ? category.trim().toUpperCase() : Category.PREFERENCE_EXPLICIT.name();
            try {
                Category parsed = Category.valueOf(cat);
                if (parsed == Category.CAREER_FACT) cat = Category.PREFERENCE_EXPLICIT.name();
            } catch (IllegalArgumentException e) {
                cat = Category.PREFERENCE_EXPLICIT.name();
            }
            payload.put("category", cat);
            payload.put("ttlTier", "STAGE");
        }
        String type = isCareerFact ? TYPE_SAVE_CAREER_FACT : TYPE_SAVE_MEMORY_NOTE;
        return store.insertProposal(sessionId, type, cleanTitle, cleanContent, payload);
    }

    public ProposalDto confirm(String proposalId, Map<String, Object> overrides) {
        if (memoryService == null) throw new IllegalStateException("职业资料服务尚未就绪");
        // B6: 记忆写入与提案状态更新置于同一 SQLite 事务内，避免半成功状态；同步更新确认后的文案以便历史回显一致
        return store.write(() -> {
            ProposalDto prop = store.findProposal(proposalId);
            if (prop == null) throw new IllegalArgumentException("未找到该提案");
            if (!"PENDING".equals(prop.status())) throw new ConflictException("该提案已处理，请刷新查看");

            Map<String, Object> merged = new LinkedHashMap<>(prop.payload());
            if (overrides != null) merged.putAll(overrides);

            boolean isFact = TYPE_SAVE_CAREER_FACT.equals(prop.proposalType());
            String title = AgentEgressSanitizer.clip(AgentEgressSanitizer.sanitizeField(str(merged.get("title"), prop.title())), 40);
            String content = AgentEgressSanitizer.clip(AgentEgressSanitizer.sanitizeField(str(merged.get("content"), prop.summary())), 400);
            if (content.isBlank()) throw new IllegalArgumentException("提案内容不能为空");
            long rev = memoryService.workspaceRevision();

            Entry saved;
            if (isFact) {
                Scope scope = parseScope(str(merged.get("reuseScope"), "ALL_RELATED"));
                Long trackId = parseLong(merged.get("trackId"));
                // B5: 确认时选择 TRACK_ONLY 但未提供有效方向 ID，明确报错绝不静默扩权为 ALL_RELATED
                if (scope == Scope.TRACK_ONLY && (trackId == null || trackId <= 0)) {
                    throw new IllegalArgumentException("选择「仅指定求职方向」时请先指定具体求职方向");
                }
                String anchor = AgentEgressSanitizer.clip(AgentEgressSanitizer.sanitizeField(str(merged.get("experienceAnchor"), "")), 120);
                merged.put("title", title);
                merged.put("content", content);
                merged.put("reuseScope", scope.name());
                merged.put("experienceAnchor", anchor);
                if (scope == Scope.TRACK_ONLY) merged.put("trackId", trackId);
                else merged.remove("trackId");
                saved = memoryService.saveConfirmedAnswer(rev, new EntryInput(
                        Category.CAREER_FACT, title, content, "PERMANENT",
                        scope == Scope.TRACK_ONLY ? trackId : null, scope, null, anchor, ""));
            } else {
                Category cat = parseNoteCategory(str(merged.get("category"), "PREFERENCE_EXPLICIT"));
                String ttl = str(merged.get("ttlTier"), "STAGE");
                if (!ttl.equals("PERMANENT") && !ttl.equals("STAGE") && !ttl.equals("EPHEMERAL")) ttl = "STAGE";
                merged.put("title", title);
                merged.put("content", content);
                merged.put("category", cat.name());
                merged.put("ttlTier", ttl);
                saved = memoryService.save(rev, null, new EntryInput(
                        cat, title, content, ttl, null, null, null, null, null));
            }

            Map<String, String> snapMap = captureMemorySnapshot(saved.id(), saved.title(), saved.content());
            String snap = store.encode(snapMap);
            store.markProposalApplied(proposalId, "PENDING", title, content, merged, saved.id(), snap);
            return store.findProposal(proposalId);
        });
    }

    public ProposalDto reject(String proposalId) {
        return store.write(() -> {
            ProposalDto prop = store.findProposal(proposalId);
            if (prop == null) throw new IllegalArgumentException("未找到该提案");
            if (!"PENDING".equals(prop.status())) throw new ConflictException("该提案已处理");
            store.markProposalStatus(proposalId, "PENDING", "REJECTED", null, null);
            return store.findProposal(proposalId);
        });
    }

    /** 撤销已采纳的提案：全字段快照核对（含归属、复用范围、方向与锁定状态），防止误删用户二次手改内容（B6）。 */
    public ProposalDto undo(String proposalId) {
        if (memoryService == null) throw new IllegalStateException("职业资料服务尚未就绪");
        return store.write(() -> {
            ProposalDto prop = store.findProposal(proposalId);
            if (prop == null) throw new IllegalArgumentException("未找到该提案");
            if (!"APPLIED".equals(prop.status()) || prop.appliedTargetId() == null) {
                throw new ConflictException("只有已确认生效的提案才能撤销");
            }
            String snapJson = store.readProposalSnapshot(proposalId);
            var snap = store.decode(snapJson, new com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {}, Map.<String, String>of());
            String targetId = prop.appliedTargetId();

            var rows = store.db.queryForList(
                    "SELECT status,locked,title,content,category,track_id,fact_meta_json FROM agent_memory_item WHERE id=?",
                    targetId);
            if (!rows.isEmpty()) {
                var row = rows.getFirst();
                if ("ACTIVE".equals(row.get("status"))) {
                    if (Integer.valueOf(1).equals(row.get("locked"))) {
                        throw new ConflictException("该条记录已被你锁定，请先在「我的资料」中解锁后再处理");
                    }
                    boolean unchanged = Objects.equals(snap.getOrDefault("title", ""), Objects.toString(row.get("title"), ""))
                            && Objects.equals(snap.getOrDefault("content", ""), Objects.toString(row.get("content"), ""))
                            && (!snap.containsKey("category") || Objects.equals(snap.get("category"), Objects.toString(row.get("category"), "")))
                            && (!snap.containsKey("trackId") || Objects.equals(snap.get("trackId"), Objects.toString(row.get("track_id"), "")))
                            && (!snap.containsKey("factMetaJson") || Objects.equals(snap.get("factMetaJson"), Objects.toString(row.get("fact_meta_json"), "")));
                    if (!unchanged) {
                        throw new ConflictException("你在采纳后已手动修改过这条记录，为防误删请前往「我的资料」单独管理");
                    }
                    memoryService.reject(memoryService.workspaceRevision(), targetId);
                }
            }
            store.markProposalStatus(proposalId, "APPLIED", "UNDONE", targetId, snapJson);
            return store.findProposal(proposalId);
        });
    }

    private Map<String, String> captureMemorySnapshot(String entryId, String fallbackTitle, String fallbackContent) {
        Map<String, String> snap = new LinkedHashMap<>();
        snap.put("entryId", entryId);
        var rows = store.db.queryForList(
                "SELECT title,content,category,track_id,fact_meta_json FROM agent_memory_item WHERE id=?", entryId);
        if (!rows.isEmpty()) {
            var row = rows.getFirst();
            snap.put("title", Objects.toString(row.get("title"), ""));
            snap.put("content", Objects.toString(row.get("content"), ""));
            snap.put("category", Objects.toString(row.get("category"), ""));
            snap.put("trackId", Objects.toString(row.get("track_id"), ""));
            snap.put("factMetaJson", Objects.toString(row.get("fact_meta_json"), ""));
        } else {
            snap.put("title", Objects.toString(fallbackTitle, ""));
            snap.put("content", Objects.toString(fallbackContent, ""));
        }
        return snap;
    }

    private static String str(Object o, String fallback) {
        if (o == null) return fallback;
        String s = String.valueOf(o).strip();
        return s.isEmpty() ? fallback : s;
    }

    private static Long parseLong(Object o) {
        if (o instanceof Number n) return n.longValue();
        if (o instanceof String s && !s.isBlank()) {
            try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignore) {}
        }
        return null;
    }

    private static Scope parseScope(String raw) {
        try { return Scope.valueOf(raw.trim().toUpperCase()); }
        catch (Exception e) { return Scope.ALL_RELATED; }
    }

    private static Category parseNoteCategory(String raw) {
        try {
            Category c = Category.valueOf(raw.trim().toUpperCase());
            return c == Category.CAREER_FACT ? Category.PREFERENCE_EXPLICIT : c;
        } catch (Exception e) {
            return Category.PREFERENCE_EXPLICIT;
        }
    }
}
