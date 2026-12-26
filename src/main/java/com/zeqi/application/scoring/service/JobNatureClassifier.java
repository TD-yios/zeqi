package com.zeqi.application.scoring.service;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.service.BossService;
import com.zeqi.application.soe.dto.SoeModels;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 跨平台统一的求职性质（全职 / 校招 / 实习 / 兼职）映射与 0-Key 本地归类工具。
 * <p>
 * 标准代码与央国企（SoeModels）及广西人才网（GxrcCollector）保持 100% 一致：
 * - SOCIAL：全职（社招）
 * - CAMPUS：校招（应届）
 * - INTERN：实习（日常/暑期实习）
 * - PART_TIME：兼职
 * 空列表表示「不限」。
 */
public final class JobNatureClassifier {

    public static final String NATURE_SOCIAL = "SOCIAL";
    public static final String NATURE_CAMPUS = "CAMPUS";
    public static final String NATURE_INTERN = "INTERN";
    public static final String NATURE_PART_TIME = "PART_TIME";
    public static final String NATURE_GENERAL = "GENERAL";

    public static final List<String> CANONICAL_NATURES = List.of(
            NATURE_SOCIAL,
            NATURE_CAMPUS,
            NATURE_INTERN,
            NATURE_PART_TIME
    );

    public static final String BOSS_EXP_STUDENT = "在校生";
    public static final String BOSS_EXP_FRESH_GRAD = "应届毕业生";

    private static final Pattern INTERN_EN_PATTERN = Pattern.compile("(?i)\\bintern(?:ship)?\\b");
    private static final Pattern INTERN_SCHEDULE_PATTERN = Pattern.compile("\\d+\\s*天\\s*/\\s*周|每周\\s*\\d+\\s*天|实习\\s*\\d+\\s*个?月");
    private static final Pattern CAMPUS_TITLE_PATTERN = Pattern.compile("校招|校园招聘|应届|管培生|秋招|春招|20\\d{2}届|(?<!\\d)[2-3]\\d届");
    private static final Pattern PART_TIME_TITLE_PATTERN = Pattern.compile("兼职|小时工|钟点工|临时工");

    private JobNatureClassifier() {}

    /**
     * 将任意代码或中文标签归一化为有序去重的标准求职性质列表（空列表表示不限）。
     */
    public static List<String> normalizeNatures(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> matched = new HashSet<>();
        for (String item : raw) {
            String code = normalizeSingleNature(item);
            if (code != null) {
                matched.add(code);
            }
        }
        List<String> ordered = new ArrayList<>();
        for (String code : CANONICAL_NATURES) {
            if (matched.contains(code)) {
                ordered.add(code);
            }
        }
        return ordered;
    }

    public static String normalizeSingleNature(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String t = raw.trim();
        String upper = t.toUpperCase(Locale.ROOT);
        if ("不限".equals(t) || "ALL".equals(upper) || "0".equals(t) || NATURE_GENERAL.equals(upper)) {
            return null;
        }
        return switch (upper) {
            case NATURE_SOCIAL, "FULL_TIME", "FULLTIME", "1901", "全职", "社招", "全职社招", "社会招聘" -> NATURE_SOCIAL;
            case NATURE_CAMPUS, "FRESH_GRAD", "GRADUATE", "校招", "校园招聘", "应届", "应届生", "应届毕业生", "毕业生" -> NATURE_CAMPUS;
            case NATURE_INTERN, "INTERNSHIP", "实习", "日常实习", "暑期实习", "实习生", "在校生" -> NATURE_INTERN;
            case NATURE_PART_TIME, "PARTTIME", "1903", "兼职" -> NATURE_PART_TIME;
            default -> {
                if (t.contains("实习")) yield NATURE_INTERN;
                if (t.contains("校招") || t.contains("应届")) yield NATURE_CAMPUS;
                if (t.contains("兼职")) yield NATURE_PART_TIME;
                if (t.contains("全职") || t.contains("社招")) yield NATURE_SOCIAL;
                yield null;
            }
        };
    }

    /**
     * 兼容读取旧单值 job_type（不限 / 全职 / 兼职）。
     */
    public static List<String> fromLegacyJobType(String jobType) {
        String code = normalizeSingleNature(jobType);
        return code != null ? new ArrayList<>(List.of(code)) : new ArrayList<>();
    }

    /**
     * 从 Boss 平台筛选（jobType + experience）反推多选求职性质：
     * 仅在 Boss jobType 与当前档案映射值确实发生变化时调用，避免弱字典反向降损已有 INTERN/CAMPUS。
     */
    public static List<String> fromBossConfigFilters(String bossJobType, Collection<String> bossExperiences) {
        String normalizedType = bossJobType != null ? bossJobType.trim() : "";
        boolean hasStudent = false;
        boolean hasFreshGrad = false;
        boolean hasNonStudent = false;
        if (bossExperiences != null) {
            for (String raw : bossExperiences) {
                if (raw == null || raw.isBlank()) continue;
                String t = raw.trim();
                if ("不限".equals(t) || "0".equals(t)) continue;
                if (BOSS_EXP_STUDENT.equals(t) || "108".equals(t)) {
                    hasStudent = true;
                } else if (BOSS_EXP_FRESH_GRAD.equals(t) || "应届生".equals(t) || "102".equals(t)) {
                    hasFreshGrad = true;
                } else {
                    hasNonStudent = true;
                }
            }
        }
        if ("兼职".equals(normalizedType) || "1903".equals(normalizedType)) {
            return new ArrayList<>(List.of(NATURE_PART_TIME));
        }
        if ("全职".equals(normalizedType) || "1901".equals(normalizedType)) {
            if (!hasNonStudent && hasFreshGrad && !hasStudent) {
                return new ArrayList<>(List.of(NATURE_CAMPUS));
            }
            return new ArrayList<>(List.of(NATURE_SOCIAL));
        }
        // 不限 / 0 / 空：若经验纯学生子集，则还原为对应校招/实习；否则为不限 []
        if (!hasNonStudent && (hasStudent || hasFreshGrad)) {
            List<String> inferred = new ArrayList<>();
            if (hasFreshGrad) inferred.add(NATURE_CAMPUS);
            if (hasStudent) inferred.add(NATURE_INTERN);
            return inferred;
        }
        return new ArrayList<>();
    }

    /**
     * 解析档案当前生效的求职性质列表：
     * - 显式传入 preferredJobNatures（含空列表 [] 表示不限）时优先使用；
     * - 仅当 preferredJobNatures 为 null（历史构造器只设了 jobType）时平滑回退 jobType。
     */
    public static List<String> effectiveJobNatures(PreferenceProfileDto profile) {
        if (profile == null) {
            return new ArrayList<>();
        }
        if (profile.getPreferredJobNatures() != null) {
            return normalizeNatures(profile.getPreferredJobNatures());
        }
        return fromLegacyJobType(profile.getJobType());
    }

    /**
     * 将多选求职性质映射为 Boss 旧字典 jobType（不限 / 全职 / 兼职）：
     * 含「实习」或同时混选兼职与全职/校招时必须回落为「不限」，避免 Boss jobType=1901(全职) 误杀日常实习岗。
     */
    public static String toLegacyBossJobTypeLabel(Collection<String> natures) {
        List<String> norm = normalizeNatures(natures);
        if (norm.isEmpty()) {
            return "不限";
        }
        if (norm.contains(NATURE_INTERN)) {
            return "不限";
        }
        if (norm.size() == 1 && NATURE_PART_TIME.equals(norm.get(0))) {
            return "兼职";
        }
        if (norm.contains(NATURE_PART_TIME)) {
            return "不限";
        }
        // 纯全职、纯校招或「全职+校招」在 Boss 上均归属全职
        return "全职";
    }

    public static boolean includesIntern(Collection<String> natures) {
        return normalizeNatures(natures).contains(NATURE_INTERN);
    }

    public static boolean includesIntern(PreferenceProfileDto profile) {
        return includesIntern(effectiveJobNatures(profile));
    }

    public static boolean isPureIntern(PreferenceProfileDto profile) {
        List<String> natures = effectiveJobNatures(profile);
        return natures.size() == 1 && NATURE_INTERN.equals(natures.get(0));
    }

    /**
     * 含「实习」方向下，采集端禁止向商业平台下发月薪档位硬过滤，防止按天计薪（如 150-200元/天）的实习岗在平台端被直接筛空。
     */
    public static boolean shouldSkipPlatformMonthlySalaryFilter(PreferenceProfileDto profile) {
        return includesIntern(profile);
    }

    /**
     * 为 Boss 搜索补齐「实习 / 校招」对应的经验字典项：
     * 仅当求职性质为纯学生子集（实习、校招或实习+校招，不含社招全职/兼职）时自动并入「在校生 / 应届毕业生」，
     * 避免在「全职+实习」混选时把社招经验全部收窄成仅限在校生。
     */
    public static List<String> mergeBossExperienceNames(List<String> explicitExperiences, Collection<String> natures) {
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        if (explicitExperiences != null) {
            for (String exp : explicitExperiences) {
                if (exp != null && !exp.isBlank() && !"不限".equals(exp.trim()) && !"0".equals(exp.trim())) {
                    merged.add(exp.trim());
                }
            }
        }
        List<String> norm = normalizeNatures(natures);
        boolean pureStudentScope = !norm.isEmpty()
                && !norm.contains(NATURE_SOCIAL)
                && !norm.contains(NATURE_PART_TIME)
                && (norm.contains(NATURE_INTERN) || norm.contains(NATURE_CAMPUS));
        if (pureStudentScope) {
            if (norm.contains(NATURE_INTERN)) {
                merged.add(BOSS_EXP_STUDENT);
            }
            if (norm.contains(NATURE_CAMPUS)) {
                merged.add(BOSS_EXP_FRESH_GRAD);
            }
        }
        return new ArrayList<>(merged);
    }

    /**
     * 智联招聘工作性质（URL 参数 {@code et}，2026-12-26 现网实测支持逗号多选）：
     * 2=全职，1=兼职/临时，4=实习，5=校园；留空或全选 4 项时返回空串（不限）。
     */
    public static String toZhilianJobStatusCodes(Collection<String> natures) {
        List<String> norm = normalizeNatures(natures);
        if (norm.isEmpty() || norm.size() >= CANONICAL_NATURES.size()) {
            return "";
        }
        List<String> codes = new ArrayList<>();
        for (String n : norm) {
            switch (n) {
                case NATURE_SOCIAL -> codes.add("2");
                case NATURE_CAMPUS -> codes.add("5");
                case NATURE_INTERN -> codes.add("4");
                case NATURE_PART_TIME -> codes.add("1");
                default -> {}
            }
        }
        return String.join(",", codes);
    }

    /**
     * 51job（前程无忧）工作类型（URL 参数 {@code jobType}，2026-12-26 现网实测支持逗号多选）：
     * 01=全职（含校招全职），02=兼职，03=实习；留空或覆盖全部 3 项时返回空列表（不限）。
     */
    public static List<String> toJob51JobTypeCodes(Collection<String> natures) {
        List<String> norm = normalizeNatures(natures);
        if (norm.isEmpty()) {
            return Collections.emptyList();
        }
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        if (norm.contains(NATURE_SOCIAL) || norm.contains(NATURE_CAMPUS)) {
            codes.add("01");
        }
        if (norm.contains(NATURE_PART_TIME)) {
            codes.add("02");
        }
        if (norm.contains(NATURE_INTERN)) {
            codes.add("03");
        }
        if (codes.size() >= 3) {
            return Collections.emptyList();
        }
        return new ArrayList<>(codes);
    }

    /**
     * 51job（前程无忧）工作年限补充（URL 参数 {@code workYear}，2026-12-26 现网实测支持逗号多选，
     * 01=在校生/应届生，06=无需经验）：
     * - 纯校招 -> ["01"]，精准命中应届校招全职；
     * - 校招+实习 -> ["01", "06"]，既覆盖应届/在校生与标「无需经验」的实习岗，又过滤 1-3 年以上社招全职噪音；
     * - 纯实习、含社招全职/兼职或留空 -> 空列表（纯实习已由 jobType=03 精准限定，避免额外收窄）。
     */
    public static List<String> toJob51WorkYearCodes(Collection<String> natures) {
        List<String> norm = normalizeNatures(natures);
        if (norm.isEmpty() || !norm.contains(NATURE_CAMPUS)) {
            return Collections.emptyList();
        }
        if (norm.contains(NATURE_SOCIAL) || norm.contains(NATURE_PART_TIME)) {
            return Collections.emptyList();
        }
        if (norm.contains(NATURE_INTERN)) {
            return List.of("01", "06");
        }
        return List.of("01");
    }

    /**
     * 猎聘工作年限（URL 参数 {@code workYearCode}，2026-12-26 现网实测严格单选）：
     * 纯实习 -> 2（实习生），纯校招 -> 1（应届生）；多选、社招、兼职或留空均返回空串，交由本地工作台细筛。
     */
    public static String toLiepinWorkYearCode(Collection<String> natures) {
        List<String> norm = normalizeNatures(natures);
        if (norm.size() != 1) {
            return "";
        }
        return switch (norm.get(0)) {
            case NATURE_INTERN -> "2";
            case NATURE_CAMPUS -> "1";
            default -> "";
        };
    }

    /**
     * 将求职性质映射为广西人才网已实测的 workProperty 码（0=不限, -1=毕业生, 915=全职, 916=兼职, 1009=实习）。
     * 当方向未限定求职性质时保留平台配置页原值；多选跨类型时宽拉（0=不限）交由本地工作台细筛。
     */
    public static int resolveGxrcWorkProperty(PreferenceProfileDto profile, int fallbackConfigWorkProperty) {
        List<String> natures = effectiveJobNatures(profile);
        if (natures.isEmpty()) {
            return fallbackConfigWorkProperty;
        }
        if (natures.size() > 1) {
            return 0;
        }
        return switch (natures.get(0)) {
            case NATURE_INTERN -> 1009;
            case NATURE_CAMPUS -> -1;
            case NATURE_SOCIAL -> 915;
            case NATURE_PART_TIME -> 916;
            default -> fallbackConfigWorkProperty;
        };
    }

    /**
     * 将求职性质映射为央国企招聘（SOE）的 recruitmentTypes 过滤列表（空列表表示沿用 SOE 平台原配置）。
     */
    public static List<String> toSoeRecruitmentTypes(Collection<String> natures) {
        List<String> norm = normalizeNatures(natures);
        if (norm.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String n : norm) {
            if (NATURE_SOCIAL.equals(n)) out.add(SoeModels.RECRUIT_SOCIAL);
            else if (NATURE_CAMPUS.equals(n)) out.add(SoeModels.RECRUIT_CAMPUS);
            else if (NATURE_INTERN.equals(n)) out.add(SoeModels.RECRUIT_INTERN);
        }
        return new ArrayList<>(out);
    }

    /**
     * 校验一条央国企岗位是否符合某条轨道显式声明的求职性质：
     * - 轨道未显式勾选 preferredJobNatures（null 或归一化后为空）时默认全部兼容；
     * - 若轨道显式勾选了央国企不存在的类型（例如纯「兼职」PART_TIME），明确返回 false，绝不把社招/校招/实习混入；
     * - 至少包含一种央国企支持类型时，GENERAL 综合公告保持兼容，不误杀跨类型官方招录公告。
     */
    public static boolean isSoeJobCompatibleWithProfile(String jobRecruitmentType, PreferenceProfileDto profile) {
        if (profile == null || profile.getPreferredJobNatures() == null) {
            return true;
        }
        List<String> norm = normalizeNatures(profile.getPreferredJobNatures());
        if (norm.isEmpty()) {
            return true;
        }
        List<String> allowed = toSoeRecruitmentTypes(norm);
        if (allowed.isEmpty()) {
            return false;
        }
        if (jobRecruitmentType == null || jobRecruitmentType.isBlank()
                || SoeModels.RECRUIT_GENERAL.equalsIgnoreCase(jobRecruitmentType.trim())) {
            return true;
        }
        return allowed.contains(jobRecruitmentType.trim().toUpperCase(Locale.ROOT));
    }

    /**
     * 0-Key 跨平台岗位性质归类（优先信任 SOE / GXRC 原生入库字段，商业平台按强证据归类）：
     * 返回值：INTERN / CAMPUS / SOCIAL / PART_TIME / GENERAL。
     */
    public static String classifyJob(BossJobDataEntity job) {
        if (job == null) {
            return NATURE_SOCIAL;
        }
        String explicit = job.getRecruitmentType() != null ? job.getRecruitmentType().trim().toUpperCase(Locale.ROOT) : "";
        if (NATURE_INTERN.equals(explicit)
                || NATURE_CAMPUS.equals(explicit)
                || NATURE_SOCIAL.equals(explicit)
                || NATURE_PART_TIME.equals(explicit)) {
            return explicit;
        }

        String title = job.getJobName() != null ? job.getJobName().trim() : "";
        String exp = job.getExperience() != null ? job.getExperience().trim() : "";
        String salary = job.getSalary() != null ? job.getSalary().trim() : "";
        List<String> labels = PreScreenScoringService.parseStringList(job.getJobLabels());
        String labelsJoined = labels.isEmpty() ? "" : String.join(" ", labels);

        boolean titleHasIntern = title.contains("实习") || INTERN_EN_PATTERN.matcher(title).find();
        boolean titleHasPartTime = PART_TIME_TITLE_PATTERN.matcher(title).find();
        boolean labelsHasPartTime = labels.stream().anyMatch(l -> l != null && l.contains("兼职"));
        // 51job 校招全职岗经验与标签常为复合串「在校生/应届生」，仅独立「在校生」（不含应届/毕业）才算实习强信号
        boolean labelsHasIntern = labels.stream().anyMatch(l -> l != null && (l.contains("实习")
                || isStandaloneInternStudentText(l) || INTERN_SCHEDULE_PATTERN.matcher(l).find()));
        boolean expHasIntern = isStandaloneInternStudentText(exp) || exp.contains("实习")
                || INTERN_SCHEDULE_PATTERN.matcher(exp).find()
                || (exp.contains("个月") && !exp.contains("年"));
        boolean dailyWage = BossService.parseDailyWage(salary) != null;

        // 1. 显式兼职且非实习优先归兼职，避免“兼职发传单 200元/天”混入实习
        if ((titleHasPartTime || labelsHasPartTime) && !titleHasIntern && !labelsHasIntern && !expHasIntern) {
            return NATURE_PART_TIME;
        }

        // 2. 实习强信号优先于校招（如「2027届暑期实习」首先是实习）
        if (titleHasIntern || expHasIntern || labelsHasIntern || dailyWage) {
            return NATURE_INTERN;
        }

        // 3. 校招 / 应届强信号（兼容智联 workType="校园"）
        boolean expHasCampus = exp.contains("应届") || exp.contains("毕业生") || exp.contains("在校/应届");
        boolean titleHasCampus = CAMPUS_TITLE_PATTERN.matcher(title).find();
        boolean labelsHasCampus = labels.stream().anyMatch(l -> l != null && ("校园".equals(l.trim())
                || l.contains("校招") || l.contains("应届") || l.contains("校园招聘") || l.contains("管培")));
        if (titleHasCampus || expHasCampus || labelsHasCampus) {
            return NATURE_CAMPUS;
        }

        if (NATURE_GENERAL.equals(explicit)) {
            return NATURE_GENERAL;
        }
        return NATURE_SOCIAL;
    }

    private static boolean isStandaloneInternStudentText(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return text.contains("在校生") && !text.contains("应届") && !text.contains("毕业");
    }

    /**
     * 工作台快捷胶囊过滤（ALL/空 = 全部；SOCIAL / CAMPUS / INTERN / PART_TIME）。
     */
    public static boolean matchesWorkbenchFilter(BossJobDataEntity job, String recruitmentTypeFilter) {
        if (recruitmentTypeFilter == null || recruitmentTypeFilter.isBlank()
                || "ALL".equalsIgnoreCase(recruitmentTypeFilter.trim())) {
            return true;
        }
        String target = normalizeSingleNature(recruitmentTypeFilter);
        if (target == null) {
            target = recruitmentTypeFilter.trim().toUpperCase(Locale.ROOT);
        }
        String actual = classifyJob(job);
        return target.equals(actual);
    }

    public static String natureLabel(String code) {
        if (code == null || code.isBlank()) return "";
        return switch (code.trim().toUpperCase(Locale.ROOT)) {
            case NATURE_SOCIAL -> "全职";
            case NATURE_CAMPUS -> "校招";
            case NATURE_INTERN -> "实习";
            case NATURE_PART_TIME -> "兼职";
            case NATURE_GENERAL -> "综合";
            default -> "";
        };
    }

    /**
     * 供前端偏好页下拉/多选渲染的标准性质字典。
     */
    public static List<Map<String, String>> natureCatalogOptions() {
        return List.of(
                Map.of("code", NATURE_SOCIAL, "label", "全职", "hint", "常规社招全职岗位"),
                Map.of("code", NATURE_CAMPUS, "label", "校招", "hint", "应届毕业生 / 管培生全职"),
                Map.of("code", NATURE_INTERN, "label", "实习", "hint", "日常实习 / 暑期实习（兼容日薪）"),
                Map.of("code", NATURE_PART_TIME, "label", "兼职", "hint", "灵活兼职岗位")
        );
    }
}
