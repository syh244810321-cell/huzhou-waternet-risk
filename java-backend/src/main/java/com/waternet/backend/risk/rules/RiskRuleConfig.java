package com.waternet.backend.risk.rules;

import com.waternet.backend.risk.FactorRegistry;
import com.waternet.backend.risk.LevelRules;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L2 规则配置的运行时视图（改进设计 D6）。
 *
 * <p>只承载"可配置项"：19 个因子的满分（权重）与三条等级线。
 * 因子的展示名、计算式、规则编号、依据来源仍由 {@link FactorRegistry} 作为唯一真源，
 * 避免权重配置把解释文案一起改坏。</p>
 */
public record RiskRuleConfig(
        Long id,
        int version,
        String status,
        String note,
        String publisher,
        LocalDateTime publishedAt,
        Map<String, Double> maxScores,
        double high,
        double mediumHigh,
        double medium
) {

    public static RiskRuleConfig defaults() {
        Map<String, Double> max = new LinkedHashMap<>();
        for (FactorRegistry.FactorDefinition def : FactorRegistry.all()) {
            max.put(def.key(), def.maxScore());
        }
        return new RiskRuleConfig(null, 0, "default", "内置默认权重", null, null,
                Collections.unmodifiableMap(max),
                LevelRules.HIGH_THRESHOLD, LevelRules.MEDIUM_HIGH_THRESHOLD, LevelRules.MEDIUM_THRESHOLD);
    }

    public double maxScore(String key) {
        Double value = maxScores.get(key);
        return value == null ? FactorRegistry.get(key).maxScore() : value;
    }

    public double dimensionMax(String dimension) {
        double sum = 0;
        for (FactorRegistry.FactorDefinition def : FactorRegistry.byDimension(dimension)) {
            sum += maxScore(def.key());
        }
        return sum;
    }

    public double totalMax() {
        double sum = 0;
        for (FactorRegistry.FactorDefinition def : FactorRegistry.all()) {
            sum += maxScore(def.key());
        }
        return sum;
    }

    public String levelOf(double score) {
        if (score >= high) {
            return LevelRules.HIGH;
        }
        if (score >= mediumHigh) {
            return LevelRules.MEDIUM_HIGH;
        }
        if (score >= medium) {
            return LevelRules.MEDIUM;
        }
        return LevelRules.LOW;
    }

    public String levelColorOf(double score) {
        return LevelRules.colorOf(levelOf(score));
    }

    public Map<String, Double> levels() {
        Map<String, Double> levels = new LinkedHashMap<>();
        levels.put("high", high);
        levels.put("mediumHigh", mediumHigh);
        levels.put("medium", medium);
        return levels;
    }

    /** 落库 / 回滚复制的 JSON 结构。 */
    public Map<String, Object> toJsonMap() {
        List<Map<String, Object>> factors = FactorRegistry.all().stream()
                .map(def -> Map.<String, Object>of("key", def.key(), "maxScore", maxScore(def.key())))
                .toList();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("factors", factors);
        json.put("levels", levels());
        return json;
    }
}