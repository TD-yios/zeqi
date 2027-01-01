package com.zeqi.application.career;

import com.zeqi.application.diagnostics.DiagnosticLogSanitizer;
import com.zeqi.application.scoring.service.ResumeSanitizer;
import java.util.regex.Pattern;

/** 在脱敏、截断、拼接之前先按原字段拦截，避免只截掉凭证名称而留下令牌。 */
public final class CareerPrivacy {
    private CareerPrivacy() {}
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)(?:api[ _-]?(?:key|secret)|cookie|authorization|bearer|password|token|密钥|口令|密码)[\"'\\s]*[:=：]"
            + "|\\bsk-[\\w-]{5,}|(?<![a-z])[a-z]:[\\\\/]|\\\\\\\\[^\\s\\\\]+\\\\|(?:^|\\s)/(?:home|Users|root|private|tmp|var|etc|opt)/");
    public static boolean unsafe(String value) {
        return value!=null && (SENSITIVE.matcher(value).find() || DiagnosticLogSanitizer.containsCredentialsOrPath(value));
    }

    static boolean sensitive(com.fasterxml.jackson.databind.JsonNode node) {
        if (node.isTextual()) return unsafe(node.textValue());
        for (var child:node) if (sensitive(child)) return true;
        return false;
    }

    public static String field(String value) {
        return value==null || unsafe(value) ? "" : ResumeSanitizer.sanitizeField(value).strip();
    }

    public static String resume(String text,String title) {
        if (text==null || text.isBlank()) return "";
        String safe=text.lines().filter(line -> !unsafe(line)).collect(java.util.stream.Collectors.joining("\n"));
        return ResumeSanitizer.sanitizeResumeWithReportForExternalAi(safe,title).sanitizedText();
    }
}
