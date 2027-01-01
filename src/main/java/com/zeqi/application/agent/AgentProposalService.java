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
            if (scope.equals("TRACK_ONLY") && trackId == null) scope = Scope.ALL_RELATED.name();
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
        ProposalDto prop = store.findProposal(proposalId);
        if (prop == null) throw new IllegalArgumentException("未找到该提案");
        if (!"PENDING".equals(prop.status())) throw new ConflictException("该提案已处理，请刷新查看");

        Map<String, Object> merged = new LinkedHashMap<>(prop.payload());
        if (overrides != null) merged.putAll(overrides);

        boolean isFact = TYPE_SAVE_CAREER_FACT.equals(prop.proposalType());
        String title = str(merged.get("title"), prop.title());
        String content = str(merged.get("content"), prop.summary());
        long rev = memoryService.workspaceRevision();

        Entry saved;
        if (isFact) {
            Scope scope = parseScope(str(merged.get("reuseScope"), "ALL_RELATED"));
            Long trackId = parseLong(merged.get("trackId"));
            if (scope == Scope.TRACK_ONLY && trackId == null) scope = Scope.ALL_RELATED;
            String anchor = str(merged.get("experienceAnchor"), "");
            saved = memoryService.saveConfirmedAnswer(rev, new EntryInput(
                    Category.CAREER_FACT, title, content, "PERMANENT",
                    scope == Scope.TRACK_ONLY ? trackId : null, scope, null, anchor, ""));
        } else {
            Category cat = parseNoteCategory(str(merged.get("category"), "PREFERENCE_EXPLICIT"));
            String ttl = str(merged.get("ttlTier"), "STAGE");
            if (!ttl.equals("PERMANENT") && !ttl.equals("STAGE") && !ttl.equals("EPHEMERAL")) ttl = "STAGE";
            saved = memoryService.save(rev, null, new EntryInput(
                    cat, title, content, ttl, null, null, null, null, null));
        }

        String snap = store.encode(Map.of(
                "entryId", saved.id(),
                "title", Objects.toString(saved.title(), ""),
                "content", Objects.toString(saved.content(), "")
        ));
        store.write(() -> {
            store.markProposalStatus(proposalId, "PENDING", "APPLIED", saved.id(), snap);
            return null;
        });
        return store.findProposal(proposalId);
    }

    public ProposalDto reject(String proposalId) {
        ProposalDto prop = store.findProposal(proposalId);
        if (prop == null) throw new IllegalArgumentException("未找到该提案");
        if (!"PENDING".equals(prop.status())) throw new ConflictException("该提案已处理");
        store.write(() -> {
            store.markProposalStatus(proposalId, "PENDING", "REJECTED", null, null);
            return null;
        });
        return store.findProposal(proposalId);
    }

    /** 撤销已采纳的提案：若用户事后手动编辑了内容或锁定了该条记录，拒绝静默覆盖。 */
    public ProposalDto undo(String proposalId) {
        if (memoryService == null) throw new IllegalStateException("职业资料服务尚未就绪");
        ProposalDto prop = store.findProposal(proposalId);
        if (prop == null) throw new IllegalArgumentException("未找到该提案");
        if (!"APPLIED".equals(prop.status()) || prop.appliedTargetId() == null) {
            throw new ConflictException("只有已确认生效的提案才能撤销");
        }
        String snapJson = store.readProposalSnapshot(proposalId);
        var snap = store.decode(snapJson, new com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {}, Map.<String, String>of());
        String expectedTitle = snap.getOrDefault("title", "");
        String expectedContent = snap.getOrDefault("content", "");
        String targetId = prop.appliedTargetId();

        // 校验记录未被用户二次编辑或锁定，防止撤销误删用户手改内容
        var rows = store.db.queryForList("SELECT status,locked,title,content FROM agent_memory_item WHERE id=?", targetId);
        if (!rows.isEmpty()) {
            var row = rows.getFirst();
            if ("ACTIVE".equals(row.get("status"))) {
                if (Integer.valueOf(1).equals(row.get("locked"))) {
                    throw new ConflictException("该条记录已被你锁定，请先在「我的资料」中解锁后再处理");
                }
                String actualTitle = Objects.toString(row.get("title"), "");
                String actualContent = Objects.toString(row.get("content"), "");
                if (!expectedTitle.equals(actualTitle) || !expectedContent.equals(actualContent)) {
                    throw new ConflictException("你在采纳后已手动修改过这条记录，为防误删请前往「我的资料」单独管理");
                }
                memoryService.reject(memoryService.workspaceRevision(), targetId);
            }
        }
        store.write(() -> {
            store.markProposalStatus(proposalId, "APPLIED", "UNDONE", targetId, snapJson);
            return null;
        });
        return store.findProposal(proposalId);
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
