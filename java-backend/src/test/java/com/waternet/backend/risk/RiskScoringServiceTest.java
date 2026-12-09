package com.waternet.backend.risk;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RiskScoringServiceTest {
    @Test void explicitFutureScenarioYearDoesNotSilentlyFallBack(){
        var service=new RiskScoringService(mock(JdbcTemplate.class),new ObjectMapper());
        var result=service.calculate(Map.of("installYear",2000),2030,0);
        assertEquals(2030,result.get("currentYear"));
    }
    @Test
    void returnsExplainableFourPartScoreAndCalibratedMaintenanceWeights() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("velocity_ms"), eq(Double.class)))
                .thenReturn(List.of(0.5, 1.0, 1.5));
        when(jdbc.queryForList(contains("flow_lps"), eq(Double.class)))
                .thenReturn(List.of(1.0, 2.0, 3.0));
        RiskScoringService service = new RiskScoringService(jdbc, new ObjectMapper());

        Map<String, Object> result = service.calculate(Map.ofEntries(
                Map.entry("ageYears", 60), Map.entry("material", "铸铁管"),
                Map.entry("diameterMm", 300), Map.entry("jointType", "承插接口"),
                Map.entry("installType", "架空"), Map.entry("groundwaterLevelM", 8),
                Map.entry("pressureMpa", 0.55), Map.entry("operationStatus", "异常"),
                Map.entry("velocityMs", 1.0), Map.entry("flowLps", 2.0),
                Map.entry("accidentCount", 2), Map.entry("inspectionPerYear", 0),
                Map.entry("majorRepairs", 3), Map.entry("lastRenovationYear", 1990),
                Map.entry("geo", "回填土"), Map.entry("traffic", "重"),
                Map.entry("buildingDensity", "高"), Map.entry("roadType", "主干道")));

        assertEquals(93.5, ((Number) result.get("totalScore")).doubleValue(), 0.001);
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> components = (Map<String, Map<String, Object>>) result.get("components");
        assertEquals(25.0, ((Number) components.get("operations").get("score")).doubleValue(), 0.001);
        assertEquals(20.0, ((Number) components.get("environment").get("score")).doubleValue(), 0.001);
    }

    @Test
    void countsRecentCompletedRepairsAsAccidentOccurrence() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(contains("velocity_ms"), eq(Double.class)))
                .thenReturn(List.of(0.5, 1.0, 1.5));
        when(jdbc.queryForList(contains("flow_lps"), eq(Double.class)))
                .thenReturn(List.of(1.0, 2.0, 3.0));
        RiskScoringService service = new RiskScoringService(jdbc, new ObjectMapper());

        Map<String, Object> input = Map.ofEntries(
                Map.entry("ageYears", 60), Map.entry("material", "铸铁管"),
                Map.entry("diameterMm", 300), Map.entry("jointType", "承插接口"),
                Map.entry("installType", "架空"), Map.entry("groundwaterLevelM", 8),
                Map.entry("pressureMpa", 0.55), Map.entry("operationStatus", "异常"),
                Map.entry("velocityMs", 1.0), Map.entry("flowLps", 2.0),
                Map.entry("accidentCount", 0), Map.entry("inspectionPerYear", 0),
                Map.entry("majorRepairs", 3), Map.entry("lastRenovationYear", 1990),
                Map.entry("geo", "回填土"), Map.entry("traffic", "重"),
                Map.entry("buildingDensity", "高"), Map.entry("roadType", "主干道"));

        double base = ((Number) service.calculate(input, 2026, 0).get("totalScore")).doubleValue();
        Map<String, Object> withRepair = service.calculate(input, 2026, 1);

        // 事故次数 0 → 1，历史事故因子由 1 分升至 7 分，总分抬高 6 分
        assertEquals(base + 6.0, ((Number) withRepair.get("totalScore")).doubleValue(), 0.001);
        assertEquals(1, withRepair.get("recentRepairs90d"));
    }
}
