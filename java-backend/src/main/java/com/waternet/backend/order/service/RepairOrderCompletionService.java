package com.waternet.backend.order.service;

import com.waternet.backend.entity.RepairOrder;
import com.waternet.backend.risk.RiskBulkScoringService;
import com.waternet.backend.risk.disposition.RiskDispositionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工单完工的闭环回写（实施路线图 P1-4）。
 *
 * <p>完工时按顺序做三件事：
 * <ol>
 *   <li>写入 {@code kb_case} 案例（同一工单幂等，重复触发不会重复写入）；</li>
 *   <li>把近 90 天完工维修次数回灌进评分，重算该管段并回写当年最新快照；</li>
 *   <li>把关联该工单的风险台账流转为“已处置”。</li>
 * </ol>
 * 未关联管段的工单（历史数据缺失 pipe_no）只跳过回写，不影响完工本身。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RepairOrderCompletionService {

    private final com.fasterxml.jackson.databind.ObjectMapper mapper;
    private final JdbcTemplate jdbc;
    private final RiskBulkScoringService bulkScoring;
    private final RiskDispositionService dispositionService;

    @Transactional
    public Map<String, Object> onCompleted(RepairOrder order) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order_id", order.getOrderId());
        String pipeNo = trimToNull(order.getPipeNo());
        result.put("pipe_no", pipeNo);
        if (pipeNo == null) {
            result.put("rescored", false);
            result.put("reason", "工单未关联管段，跳过案例写入与重算");
            return result;
        }

        writeCase(order, pipeNo);
        result.put("kb_case", true);

        int assessmentYear=RiskBulkScoringService.currentYear();
        try{if(order.getAdviceSnapshot()!=null){var snapshot=mapper.readTree(order.getAdviceSnapshot());if(snapshot.has("year"))assessmentYear=snapshot.get("year").asInt(assessmentYear);}}catch(Exception ignored){}
        Map<String, Object> rescore = bulkScoring.rescorePipe(pipeNo, assessmentYear);
        result.put("rescored", Boolean.TRUE.equals(rescore.get("rescored")));
        result.put("rescore", rescore);

        dispositionService.resolveByOrder(order.getOrderId(), order.getOutcome());
        result.put("disposition_resolved", true);

        log.info("[order-completion] 完工回写完成: orderId={}, pipeNo={}, score={}",
                order.getOrderId(), pipeNo, rescore.get("score"));
        return result;
    }

    private void writeCase(RepairOrder order, String pipeNo) {
        Map<String, Object> pipeInfo = loadPipeInfo(pipeNo);
        jdbc.update("INSERT INTO kb_case (order_id, pipe_no, material, age_years, actual_cause, action_taken, "
                        + "outcome, repair_cost, downtime_hours, finish_time) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (order_id) DO NOTHING",
                order.getOrderId(), pipeNo, pipeInfo.get("material"), pipeInfo.get("age_years"),
                order.getActualCause(), order.getActionTaken(), order.getOutcome(),
                order.getRepairCost(), order.getDowntimeHours(), order.getFinishTime());
    }

    private Map<String, Object> loadPipeInfo(String pipeNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT material, age_years FROM risk_pipe WHERE pipe_no = ? LIMIT 1", pipeNo);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}