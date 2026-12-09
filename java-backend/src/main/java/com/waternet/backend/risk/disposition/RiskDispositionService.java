package com.waternet.backend.risk.disposition;

import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.entity.RepairOrder;
import com.waternet.backend.entity.SysUser;
import com.waternet.backend.mapper.RepairOrderMapper;
import com.waternet.backend.mapper.SysUserMapper;
import com.waternet.backend.risk.RiskAnalysisService;
import com.waternet.backend.risk.disposition.dto.DispositionActionRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 风险处置台账（改进设计 D4 / 实施路线图 P1-3）。
 *
 * <p>四个行内动作都写一条 {@code risk_disposition}，同一 {@code pipe_no} 取
 * {@code updated_at} 最新一条为当前态；台账只表达“风险是否已处置”，
 * 工单流转继续由 {@code repair_order.order_status} 表达，两者用 {@code order_id} 关联。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RiskDispositionService {

    /** 台账状态及中文名（顺序即展示顺序） */
    private static final Map<String, String> STATUS_LABELS = new LinkedHashMap<>();

    /** 已终结状态：参与“未处置”与超期判定时排除 */
    private static final List<String> CLOSED_STATUSES = List.of("verified", "resolved", "closed");

    private static final DateTimeFormatter SPACE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String DEFAULT_TEAM = "管网维护班组";

    static {
        STATUS_LABELS.put("pending", "待处置");
        STATUS_LABELS.put("dispatched", "已派单");
        STATUS_LABELS.put("handling", "处置中");
        STATUS_LABELS.put("observing", "观察中");
        STATUS_LABELS.put("resolved", "已处置");
        STATUS_LABELS.put("verified", "已核实无风险");
        STATUS_LABELS.put("closed", "已关闭");
    }

    private final JdbcTemplate jdbc;
    private final RepairOrderMapper repairOrderMapper;
    private final SysUserMapper sysUserMapper;
    private final RiskAnalysisService riskAnalysisService;

    // ============== 查询 ==============

    /** 单管段当前处置态；无记录返回 {@code null}。 */
    public Map<String, Object> latest(String pipeNo) {
        String normalized = normalizePipeNo(pipeNo);
        List<Map<String, Object>> rows = jdbc.queryForList(latestSql() + " LIMIT 1", normalized);
        return rows.isEmpty() ? null : decorate(rows.get(0));
    }

    /** 单管段处置历史（最新在前）。 */
    public List<Map<String, Object>> history(String pipeNo) {
        String normalized = normalizePipeNo(pipeNo);
        return jdbc.queryForList(latestSql() + " LIMIT 20", normalized)
                .stream().map(RiskDispositionService::decorate).toList();
    }

    /**
     * 批量取当前处置态，供风险优先级列表拼接。
     *
     * @return key 为 pipe_no；无台账的管段不出现
     */
    public Map<String, Map<String, Object>> latestByPipeNos(Collection<String> pipeNos) {
        if (pipeNos == null || pipeNos.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", pipeNos.stream().map(p -> "?").toList());
        String sql = "SELECT * FROM ("
                + "SELECT DISTINCT ON (d.pipe_no) " + SELECT_COLUMNS
                + " WHERE d.pipe_no IN (" + placeholders + ")"
                + " ORDER BY d.pipe_no, d.updated_at DESC, d.id DESC) t";
        List<Map<String, Object>> rows = jdbc.queryForList(sql, pipeNos.toArray());
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            out.put(String.valueOf(row.get("pipe_no")), decorate(row));
        }
        return out;
    }

    /**
     * 台账列表：每个管段取最新一条，支持按状态与超期筛选。
     */
    public Map<String, Object> page(String status, boolean overdue, int page, int size) {
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(200, size));
        String lv = status == null ? "" : status.trim();

        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(" WHERE (? = '' OR status = ?)");
        args.add(lv);
        args.add(lv);
        if (overdue) {
            where.append(" AND due_at IS NOT NULL AND due_at < now() AND status NOT IN ('verified','resolved','closed')");
        }
        String base = " FROM (SELECT DISTINCT ON (pipe_no) * FROM risk_disposition ORDER BY pipe_no, updated_at DESC, id DESC) t"
                + where;

        Integer total = jdbc.queryForObject("SELECT count(*)" + base, Integer.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add((p - 1) * s);
        List<Map<String, Object>> items = jdbc.queryForList(
                "SELECT *" + base + " ORDER BY updated_at DESC LIMIT ? OFFSET ?", pageArgs.toArray())
                .stream().map(RiskDispositionService::decorate).toList();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("count", total == null ? 0 : total);
        data.put("page", p);
        data.put("size", s);
        data.put("items", items);
        return data;
    }

    // ============== 四个动作 ==============

    /**
     * 派单：生成一张计划性工单（{@code order_type = planned}）并写台账。
     * <p>工单写入 {@code pipe_no}（来源 manual），工单详情可反查管段。</p>
     */
    @Transactional
    public Map<String, Object> dispatch(String pipeNo, DispositionActionRequest request) {
        String normalized = normalizePipeNo(pipeNo);
        requirePipe(normalized);
        // Same-pipe concurrent requests serialize; repeat clicks reuse the open planned order.
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtext(?)) IS NULL", Boolean.class, normalized);
        var active = jdbc.queryForList("SELECT order_id FROM repair_order WHERE pipe_no=? AND order_type='planned' AND is_delete=FALSE AND order_status IN (0,1) ORDER BY create_time DESC LIMIT 1", normalized);
        if (!active.isEmpty()) return Map.of("order_id", active.get(0).get("order_id"), "order_type", "planned", "reused", true);

        if (request.getAssignUserId() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请选择派单处理人");
        }
        SysUser assignee = loadActiveUser(request.getAssignUserId());
        PipeTopology topology = resolveTopology(normalized);
        LocalDateTime dueAt = parseDueAt(request.getDueAt());
        String road = loadRoad(normalized);

        RepairOrder order = new RepairOrder();
        order.setOrderId(UUID.randomUUID());
        order.setDeviceId(topology.deviceId());
        order.setLeakLevel(resolveLeakLevel(normalized));
        order.setLeakLocation(trimToNull(road) == null
                ? normalized + " 计划性维修"
                : road + "（" + normalized + "）计划性维修");
        order.setOrderStatus((short) 0);
        order.setAssignUserId(assignee.getUserId());
        order.setCreateTime(LocalDateTime.now());
        order.setZoneId(topology.zoneId());
        order.setEventType("UNKNOWN");
        order.setPipeNo(normalized);
        order.setPipeNoSource("manual");
        order.setOrderType("planned");
        order.setIsDelete(false);
        // P1-9：派单同样落建议快照，台账与工单详情共用同一份口径
        riskAnalysisService.applyAdviceSnapshot(order);
        repairOrderMapper.insert(order);

        insertDisposition(normalized, "dispatched",
                request.getFocusLevel() == null ? 1 : request.getFocusLevel(),
                trimToNull(request.getFocusReason()),
                defaultTeam(request.getOwnerTeam()),
                assignee.getUserName(),
                dueAt, null, order.getOrderId(), trimToNull(request.getRemark()));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("order_id", order.getOrderId());
        data.put("order_type", "planned");
        data.put("disposition", latest(normalized));
        log.info("[risk-disposition] 派单成功: pipeNo={}, orderId={}, assignUserId={}",
                normalized, order.getOrderId(), assignee.getUserId());
        return data;
    }

    /** 核实无风险：必须填写核实结论。 */
    @Transactional
    public Map<String, Object> verify(String pipeNo, DispositionActionRequest request) {
        String normalized = normalizePipeNo(pipeNo);
        requirePipe(normalized);
        String conclusion = trimToNull(request.getConclusion());
        if (conclusion == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请填写核实结论");
        }
        insertDisposition(normalized, "verified", 0, null,
                defaultTeam(request.getOwnerTeam()), null, null,
                conclusion, null, trimToNull(request.getRemark()));
        return latest(normalized);
    }

    /** 纳入改造计划：记录关注态与计划说明，不生成工单。 */
    @Transactional
    public Map<String, Object> plan(String pipeNo, DispositionActionRequest request) {
        String normalized = normalizePipeNo(pipeNo);
        requirePipe(normalized);
        String remark = trimToNull(request.getRemark());
        if (remark == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请填写改造计划说明");
        }
        insertDisposition(normalized, "observing",
                request.getFocusLevel() == null ? 2 : request.getFocusLevel(),
                trimToNull(request.getFocusReason()) == null ? "construction" : request.getFocusReason(),
                defaultTeam(request.getOwnerTeam()), null,
                parseDueAtOrNull(request.getDueAt()), null, null, remark);
        return latest(normalized);
    }

    /** 忽略并说明：原因必填。 */
    @Transactional
    public Map<String, Object> ignore(String pipeNo, DispositionActionRequest request) {
        String normalized = normalizePipeNo(pipeNo);
        requirePipe(normalized);
        String remark = trimToNull(request.getRemark());
        if (remark == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "忽略风险必须填写原因");
        }
        insertDisposition(normalized, "closed", 0, null,
                defaultTeam(request.getOwnerTeam()), null, null, null, null, remark);
        return latest(normalized);
    }

    /**
     * 工单完工回写（P1-4）：派单台账随之流转为“已处置”。
     * <p>只处理关联该工单、且尚未终结的台账记录；不复制工单状态。</p>
     */
    @Transactional
    public void resolveByOrder(UUID orderId, String conclusion) {
        if (orderId == null) {
            return;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pipe_no, status, focus_level, focus_reason, owner_team, owner_user "
                        + "FROM risk_disposition WHERE order_id = ? ORDER BY updated_at DESC, id DESC LIMIT 1",
                orderId);
        if (rows.isEmpty()) {
            return;
        }
        Map<String, Object> row = rows.get(0);
        if (CLOSED_STATUSES.contains(String.valueOf(row.get("status")))) {
            return;
        }
        Object focusLevel = row.get("focus_level");
        insertDisposition(String.valueOf(row.get("pipe_no")), "resolved",
                focusLevel == null ? null : ((Number) focusLevel).intValue(),
                (String) row.get("focus_reason"), (String) row.get("owner_team"), (String) row.get("owner_user"),
                null, trimToNull(conclusion), orderId, "工单完工自动回写");
        log.info("[risk-disposition] 工单完工回写: pipeNo={}, orderId={}", row.get("pipe_no"), orderId);
    }

    // ============== 内部实现 ==============

    private static final String SELECT_COLUMNS =
            "d.id, d.pipe_no, d.status, d.focus_level, d.focus_reason, d.owner_team, d.owner_user, d.due_at, "
                    + "d.verify_conclusion, d.order_id, d.remark, d.created_at, d.updated_at, "
                    + "(SELECT count(*) FROM risk_disposition h WHERE h.pipe_no = d.pipe_no) AS history_count "
                    + "FROM risk_disposition d";

    private String latestSql() {
        return "SELECT " + SELECT_COLUMNS + " WHERE d.pipe_no = ? ORDER BY d.updated_at DESC, d.id DESC";
    }

    private void insertDisposition(String pipeNo, String status, Integer focusLevel, String focusReason,
                                   String ownerTeam, String ownerUser, LocalDateTime dueAt,
                                   String verifyConclusion, UUID orderId, String remark) {
        jdbc.update("INSERT INTO risk_disposition "
                        + "(pipe_no, status, focus_level, focus_reason, owner_team, owner_user, due_at, "
                        + "verify_conclusion, order_id, remark, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now(), now())",
                pipeNo, status, focusLevel, focusReason, ownerTeam, ownerUser, dueAt,
                verifyConclusion, orderId, remark);
    }

    private static Map<String, Object> decorate(Map<String, Object> row) {
        Map<String, Object> data = new LinkedHashMap<>(row);
        String status = String.valueOf(row.get("status"));
        data.put("status_label", STATUS_LABELS.getOrDefault(status, status));
        data.put("overdue", isOverdue(row));
        return data;
    }

    private static boolean isOverdue(Map<String, Object> row) {
        Object dueAt = row.get("due_at");
        String status = String.valueOf(row.get("status"));
        if (dueAt == null || CLOSED_STATUSES.contains(status)) {
            return false;
        }
        LocalDateTime due = dueAt instanceof LocalDateTime dt ? dt
                : ((java.sql.Timestamp) dueAt).toLocalDateTime();
        return due.isBefore(LocalDateTime.now());
    }

    private String normalizePipeNo(String pipeNo) {
        if (!StringUtils.hasText(pipeNo)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "管段编号不能为空");
        }
        return pipeNo.trim();
    }

    private void requirePipe(String pipeNo) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM risk_pipe WHERE pipe_no = ?", Integer.class, pipeNo);
        if (count == null || count == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "管段不存在：" + pipeNo);
        }
    }

    private String loadRoad(String pipeNo) {
        try {
            return jdbc.queryForObject(
                    "SELECT road FROM risk_pipe WHERE pipe_no = ? LIMIT 1", String.class, pipeNo);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    /**
     * 从拓扑尝试补充设备与分区；导入管段不在演示拓扑中时允许为空。
     * <p>计划性工单按 {@code pipe_no} 下达，{@code device_id} 允许为空（迁移已放开 NOT NULL）。</p>
     */
    private PipeTopology resolveTopology(String pipeNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT zone_id, COALESCE(NULLIF(node_start, ''), NULLIF(node_end, '')) AS device_id "
                        + "FROM pipe_topology WHERE pipe_no = ? LIMIT 1", pipeNo);
        if (rows.isEmpty()) {
            return new PipeTopology(null, null);
        }
        Map<String, Object> row = rows.get(0);
        Integer zoneId = (Integer) row.get("zone_id");
        String deviceId = (String) row.get("device_id");
        if (deviceId == null && zoneId != null) {
            List<Map<String, Object>> devices = jdbc.queryForList(
                    "SELECT device_id FROM pipe_device WHERE zone_id = ? LIMIT 1", zoneId);
            deviceId = devices.isEmpty() ? null : String.valueOf(devices.get(0).get("device_id"));
        }
        return new PipeTopology(zoneId, deviceId);
    }

    /** 计划性工单的漏损等级由当前风险等级折算，仅用于工单展示与排序。 */
    private short resolveLeakLevel(String pipeNo) {
        try {
            String level = jdbc.queryForObject(
                    "SELECT level FROM risk_snapshot WHERE pipe_no = ? ORDER BY scored_at DESC LIMIT 1",
                    String.class, pipeNo);
            if ("高风险".equals(level)) return 3;
            if ("较高风险".equals(level)) return 2;
            return 1;
        } catch (EmptyResultDataAccessException e) {
            return 1;
        }
    }

    private SysUser loadActiveUser(Integer userId) {
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null || Boolean.TRUE.equals(user.getIsDelete())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "派单用户不存在");
        }
        if (!Boolean.TRUE.equals(user.getUserStatus())) {
            throw new BusinessException(ErrorCode.USER_DISABLED, "派单用户已禁用");
        }
        return user;
    }

    /** 派单缺省 7 天；显式传入则按传入值。 */
    private LocalDateTime parseDueAt(String raw) {
        LocalDateTime parsed = parseDueAtOrNull(raw);
        return parsed == null ? LocalDateTime.now().plusDays(7) : parsed;
    }

    private LocalDateTime parseDueAtOrNull(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String value = raw.trim();
        try {
            return LocalDateTime.parse(value);
        } catch (DateTimeParseException ignored) {
            // 继续尝试其他格式
        }
        try {
            return LocalDateTime.parse(value, SPACE_TIME);
        } catch (DateTimeParseException ignored) {
            // 继续尝试日期
        }
        try {
            return LocalDate.parse(value).atTime(23, 59);
        } catch (DateTimeParseException ignored) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "完成时间格式不正确");
        }
    }

    private static String defaultTeam(String ownerTeam) {
        String team = trimToNull(ownerTeam);
        return team == null ? DEFAULT_TEAM : team;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private record PipeTopology(Integer zoneId, String deviceId) {
    }
}