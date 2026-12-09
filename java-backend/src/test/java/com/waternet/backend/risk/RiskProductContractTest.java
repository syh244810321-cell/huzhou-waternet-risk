package com.waternet.backend.risk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.risk.disposition.RiskDispositionService;
import com.waternet.backend.risk.rules.RiskRuleConfigService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RiskProductContractTest {
    @Test void fullRescoreRequiresRuleManagementInsteadOfReadPermission() throws Exception {
        var permission = RiskOverviewController.class.getMethod("refresh", Integer.class)
                .getAnnotation(RequirePermission.class);
        assertEquals("api:risk:rules", permission.value());
    }

    @Test void readingAnUnassessedYearDoesNotCreateSnapshotsOrRunScoring() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RiskScoringService scoring = mock(RiskScoringService.class);
        RiskBulkScoringService service = new RiskBulkScoringService(jdbc, scoring,
                new ObjectMapper(), mock(RiskDispositionService.class), mock(RiskRuleConfigService.class));
        BusinessException error = assertThrows(BusinessException.class, () -> service.summary(2025));
        assertTrue(error.getMessage().contains("尚无评估快照"));
        verifyNoInteractions(scoring);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }
}
