package com.waternet.backend.risk.plans;

import com.waternet.backend.risk.RiskAnalysisService;
import com.waternet.backend.risk.RiskScoringService;
import com.waternet.backend.risk.rules.RiskRuleConfigService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PipePlanServiceTest {
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final RiskScoringService scoring = mock(RiskScoringService.class);
    final RiskAnalysisService analysis = mock(RiskAnalysisService.class);
    final RiskRuleConfigService rules = mock(RiskRuleConfigService.class);
    final PipePlanService service = new PipePlanService(jdbc, scoring, analysis, rules);
    final Map<String, Object> score = Map.of("level", "高风险", "totalScore", 82d, "ageYears", 45);

    void given(String action, String install) {
        Map<String,Object> pipe = new LinkedHashMap<>(Map.of(
                "pipe_no", "P-1", "material", "铸铁管", "diameter_mm", 300,
                "age_years", 43, "depth_m", 2.0, "install_type", install,
                "install_year", 1980, "source_attributes", "{}"));
        when(jdbc.queryForList(contains("FROM risk_pipe"), eq("P-1"))).thenReturn(List.of(pipe));
        when(scoring.calculateSourceJson("{}", 1980, 2025, null, null)).thenReturn(score);
        when(analysis.decisionAdviceFromSourceJson("{}", score)).thenReturn(Map.of(
                "summary", "知识库处置建议", "actionItems", List.of(Map.of("actionCode", action))));
    }

    @Test void sameYearAndSameKnowledgeActionOverrideCheapestCandidate() {
        given("FULL_REPLACE", "直埋");
        Map<String,Object> result = service.compare("P-1", 2025);
        assertEquals(2025, result.get("year"));
        assertEquals(45, result.get("age_years"));
        assertEquals("replace", result.get("recommended_code"));
        verify(scoring).calculateSourceJson("{}", 1980, 2025, null, null);
        // No latest-year snapshot may override the year selected by the user.
        verify(jdbc).queryForList(contains("FROM risk_pipe"), eq("P-1"));
        verifyNoMoreInteractions(jdbc);
        List<?> options = (List<?>) result.get("options");
        assertEquals(1L, options.stream().map(o -> (Map<?,?>) o)
                .filter(o -> Boolean.TRUE.equals(o.get("recommended"))).count());
    }

    @Test void inapplicableKnowledgeActionRequiresReviewInsteadOfSilentSubstitution() {
        given("FULL_REPLACE", "桥跨");
        Map<String,Object> result = service.compare("P-1", 2025);
        assertNull(result.get("recommended_code"));
        assertTrue(result.get("decision_reason").toString().contains("专项复核"));
    }

    @Test void inspectionAdviceDoesNotBecomeAnUnjustifiedConstructionRecommendation() {
        given("CCTV_INSPECTION", "直埋");
        assertNull(service.compare("P-1", 2025).get("recommended_code"));
    }

    @Test void partialReplacementIsNotSilentlyEscalatedToFullReplacement() {
        given("PARTIAL_REPLACE", "直埋");
        assertNull(service.compare("P-1", 2025).get("recommended_code"));
    }
}
