package com.waternet.backend.risk.rules;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.risk.FactorRegistry;
import com.waternet.backend.risk.LevelRules;
import com.waternet.backend.risk.RiskScoringService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P1-6 L2 规则配置：校验规则与权重缩放语义。
 */
class RiskRuleConfigServiceTest {

    private final RiskRuleConfigService service =
            new RiskRuleConfigService(mock(JdbcTemplate.class), new ObjectMapper(), null);

    @Test
    void acceptsBuiltInWeightsAndDefaultLevels() {
        RiskRuleConfig config = service.validate(new RiskRuleConfigService.RuleConfigRequest(
                defaultFactors(), new RiskRuleConfigService.RuleLevels(null, null, null), "基线"));

        assertEquals(19, config.maxScores().size());
        assertEquals(100.0, config.totalMax(), 0.001);
        assertEquals(LevelRules.HIGH_THRESHOLD, config.high(), 0.001);
        assertEquals(LevelRules.MEDIUM_HIGH_THRESHOLD, config.mediumHigh(), 0.001);
        assertEquals(LevelRules.MEDIUM_THRESHOLD, config.medium(), 0.001);
    }

    @Test
    void rejectsWeightTotalOtherThanHundred() {
        List<RiskRuleConfigService.FactorWeight> factors = defaultFactors();
        factors.set(0, new RiskRuleConfigService.FactorWeight(factors.get(0).key(),
                factors.get(0).maxScore() + 5));

        BusinessException e = assertThrows(BusinessException.class, () -> service.validate(
                new RiskRuleConfigService.RuleConfigRequest(factors, null, null)));
        assertEquals("因子满分合计必须为 100（当前 105.0）", e.getMessage());
    }

    @Test
    void rejectsMissingFactorAndUnknownFactor() {
        List<RiskRuleConfigService.FactorWeight> missing = defaultFactors();
        missing.remove(0);
        assertThrows(BusinessException.class, () -> service.validate(
                new RiskRuleConfigService.RuleConfigRequest(missing, null, null)));

        List<RiskRuleConfigService.FactorWeight> unknown = defaultFactors();
        unknown.set(0, new RiskRuleConfigService.FactorWeight("not-a-factor", 10.0));
        assertThrows(BusinessException.class, () -> service.validate(
                new RiskRuleConfigService.RuleConfigRequest(unknown, null, null)));
    }

    @Test
    void rejectsInvalidLevelOrder() {
        BusinessException e = assertThrows(BusinessException.class, () -> service.validate(
                new RiskRuleConfigService.RuleConfigRequest(defaultFactors(),
                        new RiskRuleConfigService.RuleLevels(50.0, 60.0, 45.0), null)));
        assertEquals("等级线需满足：0 < 中风险 < 较高风险 < 高风险 ≤ 100", e.getMessage());
    }

    @Test
    void scalesFactorScoreByConfiguredMaxScore() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("velocity_ms"), eq(Double.class)))
                .thenReturn(List.of(0.5, 1.0, 1.5));
        when(jdbc.queryForList(contains("flow_lps"), eq(Double.class)))
                .thenReturn(List.of(1.0, 2.0, 3.0));
        RiskScoringService scoring = new RiskScoringService(jdbc, new ObjectMapper());

        Map<String, Object> input = Map.ofEntries(
                Map.entry("ageYears", 60), Map.entry("material", "铸铁管"),
                Map.entry("diameterMm", 300), Map.entry("jointType", "承插接口"),
                Map.entry("installType", "架空"), Map.entry("groundwaterLevelM", 8),
                Map.entry("pressureMpa", 0.55), Map.entry("operationStatus", "异常"),
                Map.entry("velocityMs", 1.0), Map.entry("flowLps", 2.0),
                Map.entry("accidentCount", 2), Map.entry("inspectionPerYear", 0),
                Map.entry("majorRepairs", 3), Map.entry("lastRenovationYear", 1990),
                Map.entry("geo", "回填土"), Map.entry("traffic", "重"),
                Map.entry("buildingDensity", "高"), Map.entry("roadType", "主干道"));

        double base = ((Number) scoring.calculate(input).get("totalScore")).doubleValue();
        assertEquals(93.5, base, 0.001);

        // 管龄满分 10 → 20（管龄 60 年打满），总分应 +10，因子满分同步显示 20
        Map<String, Double> weights = new LinkedHashMap<>(RiskRuleConfig.defaults().maxScores());
        weights.put("age", 20.0);
        RiskRuleConfig config = new RiskRuleConfig(null, 7, "draft", null, null, null,
                weights, 75, 60, 45);

        Map<String, Object> result = scoring.calculate(input, 2026, 0, config);
        assertEquals(base + 10.0, ((Number) result.get("totalScore")).doubleValue(), 0.001);
        assertEquals(7, result.get("ruleConfigVersion"));

        @SuppressWarnings("unchecked")
        Map<String, Object> basic = (Map<String, Object>) ((Map<String, Object>) result.get("components")).get("basic");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> factors = (List<Map<String, Object>>) basic.get("factors");
        Map<String, Object> age = factors.stream()
                .filter(f -> "age".equals(f.get("key"))).findFirst().orElseThrow();
        assertEquals(20.0, ((Number) age.get("maxScore")).doubleValue(), 0.001);
        assertEquals(20.0, ((Number) age.get("score")).doubleValue(), 0.001);
    }

    private static List<RiskRuleConfigService.FactorWeight> defaultFactors() {
        List<RiskRuleConfigService.FactorWeight> list = new ArrayList<>();
        for (FactorRegistry.FactorDefinition def : FactorRegistry.all()) {
            list.add(new RiskRuleConfigService.FactorWeight(def.key(), def.maxScore()));
        }
        return list;
    }
}