package com.waternet.backend.risk.kb;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 知识库规则行（kb_rule + 来源名称）。
 * 供知识库管理页直接序列化，也供建议引擎生成 actionItems / evidence。
 */
public record KbRule(
        String ruleId,
        String material,
        int ageFrom,
        Integer ageTo,
        int stage,
        String actionCode,
        String actionLabel,
        String levelHint,
        Integer windowHours,
        Integer reviewDays,
        String ownerRole,
        Integer costLevel,
        boolean shutdown,
        String evidenceTpl,
        String sourceId,
        String sourceTitle,
        int version,
        String status,
        LocalDate effectiveFrom,
        LocalDateTime updatedAt
) {

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ruleId", ruleId);
        m.put("material", material);
        m.put("ageFrom", ageFrom);
        m.put("ageTo", ageTo);
        m.put("stage", stage);
        m.put("stageLabel", KbRuleService.STAGES.getOrDefault(stage, "阶段" + stage));
        m.put("actionCode", actionCode);
        m.put("actionLabel", actionLabel);
        m.put("levelHint", levelHint);
        m.put("windowHours", windowHours);
        m.put("reviewDays", reviewDays);
        m.put("ownerRole", ownerRole);
        m.put("costLevel", costLevel);
        m.put("shutdown", shutdown);
        m.put("evidenceTpl", evidenceTpl);
        m.put("sourceId", sourceId);
        m.put("sourceTitle", sourceTitle);
        m.put("version", version);
        m.put("status", status);
        m.put("effectiveFrom", effectiveFrom);
        m.put("updatedAt", updatedAt);
        return m;
    }

    /** 证据模板渲染：支持 {age} / {material} / {threshold} 占位。 */
    public String renderEvidence(double age, String normalizedMaterial) {
        String template = evidenceTpl;
        if (template == null || template.isBlank()) {
            template = normalizedMaterial + "管龄 {age} 年命中规则 " + ruleId;
        }
        return template
                .replace("{age}", String.valueOf(Math.round(age)))
                .replace("{material}", normalizedMaterial == null ? material : normalizedMaterial)
                .replace("{threshold}", ageRangeText());
    }

    public String ageRangeText() {
        return ageFrom + "–" + (ageTo == null ? "∞" : ageTo) + " 年";
    }
}