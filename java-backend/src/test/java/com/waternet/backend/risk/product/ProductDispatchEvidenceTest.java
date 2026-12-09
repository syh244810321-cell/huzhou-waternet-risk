package com.waternet.backend.risk.product;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.risk.disposition.RiskDispositionService;
import com.waternet.backend.risk.disposition.dto.DispositionActionRequest;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

class ProductDispatchEvidenceTest {
  @Test
  void adoptedSnapshotRetainsTheExactReviewedBackendSteps() throws Exception {
    var product = mock(RiskProductService.class);
    var disposition = mock(RiskDispositionService.class);
    var jdbc = mock(JdbcTemplate.class);
    var mapper = new ObjectMapper();
    var steps = List.of("复核流速记录，安排现场测压", "上传现场及完工照片");
    Map<String, Object> decision =
        new LinkedHashMap<>(
            Map.of("batchId", "B1", "steps", steps, "dueAt", "2026-12-03T12:00:00"));
    when(product.decision("P1", 2024, false)).thenReturn(decision);
    when(disposition.dispatch(eq("P1"), any()))
        .thenReturn(Map.of("order_id", "d6736b87-b31c-4a47-a0fd-1dfbaef795d9", "reused", false));
    var assignment = new DispositionActionRequest();
    assignment.setAssignUserId(1);
    new ProductDispatchService(product, disposition, jdbc, mapper)
        .dispatch("P1", 2024, "B1", assignment);
    var json = ArgumentCaptor.forClass(String.class);
    verify(jdbc)
        .update(
            contains("SET advice_snapshot"),
            json.capture(),
            eq("d6736b87-b31c-4a47-a0fd-1dfbaef795d9"));
    assertEquals(steps, mapper.readValue(json.getValue(), Map.class).get("steps"));
  }
}
