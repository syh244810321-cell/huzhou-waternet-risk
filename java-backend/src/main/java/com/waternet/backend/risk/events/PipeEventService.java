package com.waternet.backend.risk.events;

import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.emergency.dto.BurstPipeDto;
import com.waternet.backend.emergency.dto.BurstSimulateRequest;
import com.waternet.backend.emergency.dto.BurstSimulateResponse;
import com.waternet.backend.emergency.service.BurstSimulateService;
import com.waternet.backend.risk.events.dto.PipeEventCreateRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 管段风险事件（实施路线图 P2-1）：人工标注 + 规则触发 + 影响分析。
 *
 * <p>影响分析直接复用 {@link BurstSimulateService} 的关阀/停水推演，
 * 仅当该 {@code pipe_no} 在 {@code pipe_topology} 中有对应管段时可用，
 * 不做跨坐标系的“就近匹配”，避免给出错误结论。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PipeEventService {

    private static final Map<String, String> TYPE_LABELS = Map.of(
            "burst", "爆管",
            "leak", "漏水",
            "pressure", "压力异常",
            "degradation", "结构性劣化",
            "manual", "人工标注");

    private static final Map<String, String> SOURCE_LABELS = Map.of(
            "manual", "人工",
            "rule", "规则");

    private static final Map<String, String> STATUS_LABELS = Map.of(
            "open", "待处理",
            "acknowledged", "已确认",
            "closed", "已关闭");

    private static final Map<Integer, String> SEVERITY_LABELS = Map.of(
            1, "提示",
            2, "关注",
            3, "严重");

    private final JdbcTemplate jdbc;
    private final BurstSimulateService burstSimulateService;
    private final ObjectMapper objectMapper;

    // ============== 查询 ==============

    public Map<String, Object> page(String pipeNo, String status, int page, int size) {
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size));
        String pn = pipeNo == null ? "" : pipeNo.trim();
        String st = status == null ? "" : status.trim();

        String where = " WHERE (? = '' OR e.pipe_no = ?) AND (? = '' OR e.status = ?)";
        String base = " FROM pipe_event e LEFT JOIN risk_pipe r ON r.pipe_no = e.pipe_no" + where;
        Long total = jdbc.queryForObject("SELECT count(*)" + base, Long.class, pn, pn, st, st);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT e.*, r.road" + base + " ORDER BY e.occurred_at DESC, e.created_at DESC LIMIT ? OFFSET ?",
                pn, pn, st, st, s, (p - 1) * s);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", total == null ? 0 : total);
        data.put("page", p);
        data.put("size", s);
        data.put("items", rows.stream().map(PipeEventService::decorate).toList());
        return data;
    }

    // ============== 手工标注 ==============

    @Transactional
    public Map<String, Object> create(PipeEventCreateRequest request) {
        String pipeNo = request.getPipeNo() == null ? "" : request.getPipeNo().trim();
        if (pipeNo.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "pipe_no 不能为空");
        }
        Long exists = jdbc.queryForObject("SELECT count(*) FROM risk_pipe WHERE pipe_no = ?", Long.class, pipeNo);
        if (exists == null || exists == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "管段不存在: " + pipeNo);
        }

        String type = StringUtils.hasText(request.getEventType()) ? request.getEventType() : "manual";
        if (!TYPE_LABELS.containsKey(type)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "不支持的事件类型: " + type);
        }
        int severity = request.getSeverity() == null ? 2 : Math.max(1, Math.min(3, request.getSeverity()));
        String title = StringUtils.hasText(request.getTitle())
                ? request.getTitle().trim()
                : TYPE_LABELS.get(type) + "事件";
        LocalDateTime occurredAt = request.getOccurredAt() == null ? LocalDateTime.now() : request.getOccurredAt();

        UUID eventId = UUID.randomUUID();
        jdbc.update("INSERT INTO pipe_event (event_id, pipe_no, event_type, source, severity, title, description, "
                        + "status, occurred_at, created_by) VALUES (?, ?, ?, 'manual', ?, ?, ?, 'open', ?, ?)",
                eventId, pipeNo, type, severity, title, request.getDescription(), Timestamp.valueOf(occurredAt),
                com.waternet.backend.auth.security.SecurityUtils.currentUser().getUsername());

        return get(eventId);
    }

    // ============== 规则触发 ==============

    /**
     * 扫描当前目标年快照中的高风险管段，按规则生成事件；同一规则同一管段 30 天内不重复建单。
     */
    @Transactional
    public Map<String, Object> scan(int year) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.pipe_no, s.level, s.score, s.prob, r.road, r.material, r.pressure_mpa, "
                        + "r.historical_accidents, r.burst_2024_count "
                        + "FROM risk_snapshot s JOIN risk_pipe r ON r.pipe_no = s.pipe_no "
                        + "WHERE s.batch_id = (SELECT batch_id FROM risk_snapshot WHERE year = ? "
                        + "ORDER BY scored_at DESC LIMIT 1) AND s.level IN ('高风险', '较高风险') "
                        + "ORDER BY s.rank_no LIMIT 500", year);

        Map<String, Integer> createdByRule = new LinkedHashMap<>();
        createdByRule.put("RULE-REPEAT-BURST", 0);
        createdByRule.put("RULE-BRITTLE-CASTIRON", 0);
        createdByRule.put("RULE-OVERPRESSURE", 0);
        int skipped = 0;

        for (Map<String, Object> row : rows) {
            String pipeNo = String.valueOf(row.get("pipe_no"));
            int accidents = intOf(row.get("historical_accidents"));
            int burst2024 = intOf(row.get("burst_2024_count"));
            String material = row.get("material") == null ? "" : String.valueOf(row.get("material"));
            String level = String.valueOf(row.get("level"));
            double score = doubleOf(row.get("score"));
            double pressure = doubleOf(row.get("pressure_mpa"));

            if (accidents >= 3 || burst2024 >= 2) {
                String rule = "RULE-REPEAT-BURST";
                String title = String.format("重复爆管风险：历史事故 %d 次，2024 年爆管 %d 次", accidents, burst2024);
                if (insertRuleEvent(pipeNo, "burst", 3, title, rule,
                        String.format("规则 %s 命中：历史事故≥3 或 2024 年爆管≥2；规则分 %.1f，等级 %s", rule, score, level))) {
                    createdByRule.merge(rule, 1, Integer::sum);
                } else {
                    skipped++;
                }
            }
            if (material.contains("铸铁") && "高风险".equals(level)) {
                String rule = "RULE-BRITTLE-CASTIRON";
                String title = String.format("灰口铸铁高风险管段（规则分 %.1f）", score);
                if (insertRuleEvent(pipeNo, "degradation", 3, title, rule,
                        String.format("规则 %s 命中：脆性管材 + 高风险；材质 %s", rule, material))) {
                    createdByRule.merge(rule, 1, Integer::sum);
                } else {
                    skipped++;
                }
            }
            if (pressure >= 0.55) {
                String rule = "RULE-OVERPRESSURE";
                String title = String.format("运行压力偏高：%.2f MPa", pressure);
                if (insertRuleEvent(pipeNo, "pressure", 2, title, rule,
                        String.format("规则 %s 命中：运行压力≥0.55 MPa；等级 %s", rule, level))) {
                    createdByRule.merge(rule, 1, Integer::sum);
                } else {
                    skipped++;
                }
            }
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("year", year);
        data.put("scanned", rows.size());
        data.put("created", createdByRule.values().stream().mapToInt(Integer::intValue).sum());
        data.put("skipped", skipped);
        data.put("created_by_rule", createdByRule);
        return data;
    }

    // ============== 影响分析 ==============

    /** 按管段做关阀 / 停水范围推演；拓扑中无该管段时返回 available=false。 */
    public Map<String, Object> impact(String pipeNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pipe_no, zone_id, node_start, node_end, pipe_diameter FROM pipe_topology WHERE pipe_no = ? LIMIT 1",
                pipeNo);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pipe_no", pipeNo);
        if (rows.isEmpty()) {
            data.put("available", false);
            data.put("reason", "该管段不在应急推演拓扑中（演示拓扑仅含 P-* 管段），无法推演关阀与停水范围");
            return data;
        }
        Map<String, Object> t = rows.get(0);
        BurstPipeDto burst = new BurstPipeDto();
        burst.setFromNode(String.valueOf(t.get("node_start")));
        burst.setToNode(String.valueOf(t.get("node_end")));
        burst.setDiameterMm(t.get("pipe_diameter") == null ? null : intOf(t.get("pipe_diameter")));

        BurstSimulateRequest request = new BurstSimulateRequest();
        request.setZoneId(t.get("zone_id") == null ? null : intOf(t.get("zone_id")));
        request.setBurstPipes(List.of(burst));
        request.setScenarioNote("风险事件影响分析：" + pipeNo);

        BurstSimulateResponse response = burstSimulateService.simulate(request);
        data.put("available", true);
        data.put("topology_pipe_no", t.get("pipe_no"));
        data.put("zone_id", t.get("zone_id"));
        data.put("valve_close_count", response.getValveCloseCount());
        data.put("affected_pipe_count", response.getAffectedPipeCount());
        data.put("affected_device_count", response.getAffectedDeviceCount());
        data.put("unserved_device_count", response.getUnservedDeviceCount());
        data.put("closed_valve_labels", response.getClosedValveLabels());
        data.put("affected_segments", response.getAffectedSegments());
        data.put("affected_devices", response.getAffectedDevices());
        data.put("outage_scopes", response.getOutageScopes());
        data.put("remark", response.getRemark());
        return data;
    }

    /** 影响分析结果写回事件快照，供事后复盘。 */
    @Transactional
    public Map<String, Object> persistImpact(UUID eventId) {
        Map<String, Object> event = get(eventId);
        Map<String, Object> impact = impact(String.valueOf(event.get("pipe_no")));
        int updated = jdbc.update("UPDATE pipe_event SET impact_summary = ?::jsonb, updated_at = now() "
                + "WHERE event_id = ?", writeJson(impact), eventId);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "事件不存在");
        }
        event.put("impact_summary", impact);
        return event;
    }

    // ============== 内部 ==============

    private Map<String, Object> get(UUID eventId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT e.*, r.road FROM pipe_event e LEFT JOIN risk_pipe r ON r.pipe_no = e.pipe_no "
                        + "WHERE e.event_id = ?", eventId);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "事件不存在");
        }
        return decorate(rows.get(0));
    }

    private boolean insertRuleEvent(String pipeNo, String type, int severity, String title,
                                    String rule, String description) {
        Long dup = jdbc.queryForObject("SELECT count(*) FROM pipe_event WHERE pipe_no = ? AND trigger_rule = ? "
                + "AND status <> 'closed' AND created_at > now() - interval '30 days'", Long.class, pipeNo, rule);
        if (dup != null && dup > 0) {
            return false;
        }
        jdbc.update("INSERT INTO pipe_event (event_id, pipe_no, event_type, source, severity, title, description, "
                        + "status, trigger_rule, created_by) VALUES (?, ?, ?, 'rule', ?, ?, ?, 'open', ?, 'risk-scan')",
                UUID.randomUUID(), pipeNo, type, severity, title, description, rule);
        return true;
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            log.warn("[pipe-event] 影响分析结果序列化失败: {}", e.getMessage());
            return "{}";
        }
    }

    private static Map<String, Object> decorate(Map<String, Object> row) {
        Map<String, Object> item = new LinkedHashMap<>(row);
        String type = String.valueOf(row.get("event_type"));
        String source = String.valueOf(row.get("source"));
        String status = String.valueOf(row.get("status"));
        int severity = intOf(row.get("severity"));
        item.put("event_type_label", TYPE_LABELS.getOrDefault(type, type));
        item.put("source_label", SOURCE_LABELS.getOrDefault(source, source));
        item.put("status_label", STATUS_LABELS.getOrDefault(status, status));
        item.put("severity_label", SEVERITY_LABELS.getOrDefault(severity, "关注"));
        return item;
    }

    private static int intOf(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    private static double doubleOf(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0d;
    }

    /** 供前端下拉使用的事件类型字典。 */
    public List<Map<String, Object>> typeOptions() {
        List<Map<String, Object>> options = new ArrayList<>();
        TYPE_LABELS.forEach((code, label) -> options.add(Map.of("code", code, "label", label)));
        return options;
    }
}