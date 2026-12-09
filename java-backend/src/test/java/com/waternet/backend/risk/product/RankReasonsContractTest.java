package com.waternet.backend.risk.product;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.risk.*;
import com.waternet.backend.risk.disposition.RiskDispositionService;
import com.waternet.backend.risk.plans.PipePlanService;
import com.waternet.backend.risk.rules.RiskRuleConfigService;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class RankReasonsContractTest {
  ProductModelClient model = mock(ProductModelClient.class);
  RiskProductService service =
      spy(
          new RiskProductService(
              mock(JdbcTemplate.class),
              new ObjectMapper(),
              model,
              mock(RiskBulkScoringService.class),
              mock(RiskScoringService.class),
              mock(RiskAnalysisService.class),
              mock(RiskRuleConfigService.class),
              mock(PipePlanService.class),
              mock(RiskDispositionService.class)));

  @Test
  void staleOrChangedBatchCannotReuseCachedEvidence() {
    doReturn(Map.of("stale", true, "batch_id", "new")).when(service).metadata(2024);
    assertThrows(BusinessException.class, () -> service.rankReasons(2024, "new", List.of("P1")));
    doReturn(Map.of("stale", false, "batch_id", "new")).when(service).metadata(2024);
    assertThrows(BusinessException.class, () -> service.rankReasons(2024, "old", List.of("P1")));
    verifyNoInteractions(model);
  }

  @Test
  void pageLimitsAndDuplicatesAreRejectedBeforeModelCall() {
    assertThrows(
        BusinessException.class, () -> service.rankReasons(2024, "batch", List.of("P1", "P1")));
    assertThrows(
        BusinessException.class,
        () ->
            service.rankReasons(
                2024,
                "batch",
                java.util.stream.IntStream.range(0, 51).mapToObj(n -> "P" + n).toList()));
    verifyNoInteractions(model);
  }

  @Test
  void explanationRequiresRiskReadPermission() throws Exception {
    assertEquals(
        "api:risk:read",
        RiskProductController.class
            .getMethod("rankReasons", RiskProductController.RankReasonsRequest.class)
            .getAnnotation(RequirePermission.class)
            .value());
  }
}
