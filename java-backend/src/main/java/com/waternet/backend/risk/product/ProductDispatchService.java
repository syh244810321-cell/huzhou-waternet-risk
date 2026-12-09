package com.waternet.backend.risk.product;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.common.*;
import com.waternet.backend.risk.disposition.RiskDispositionService;
import com.waternet.backend.risk.disposition.dto.DispositionActionRequest;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ProductDispatchService {
  private final RiskProductService product;
  private final RiskDispositionService disposition;
  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;

  @Transactional
  public Map<String, Object> dispatch(
      String pipeNo, int year, String batch, DispositionActionRequest request) {
    jdbc.execute("LOCK TABLE risk_pipe IN SHARE MODE");
    var decision = product.decision(pipeNo, year, false);
    if (!Objects.equals(batch, decision.get("batchId")))
      throw new BusinessException(ErrorCode.BAD_REQUEST, "评估批次已切换，请重新生成计划后确认");
    var assignment = mapper.convertValue(request, DispositionActionRequest.class);
    if (assignment.getDueAt() == null || assignment.getDueAt().isBlank())
      assignment.setDueAt(String.valueOf(decision.get("dueAt")));
    decision.put(
        "adoptedAssignment",
        Map.of(
            "assignee",
            String.valueOf(assignment.getAssignUserId()),
            "dueAt",
            assignment.getDueAt(),
            "remark",
            assignment.getRemark() == null ? "" : assignment.getRemark()));
    var result = disposition.dispatch(pipeNo, assignment);
    if (!Boolean.TRUE.equals(result.get("reused")))
      try {
        jdbc.update(
            "UPDATE repair_order SET advice_snapshot=?::jsonb WHERE order_id=?::uuid",
            mapper.writeValueAsString(decision),
            String.valueOf(result.get("order_id")));
      } catch (Exception e) {
        throw new BusinessException(ErrorCode.INTERNAL_ERROR, "决策证据保存失败，派单已回滚");
      }
    return result;
  }
}
