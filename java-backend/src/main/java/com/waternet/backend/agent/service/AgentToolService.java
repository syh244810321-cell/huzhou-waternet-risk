package com.waternet.backend.agent.service;

import com.waternet.backend.agent.config.AgentProperties;
import com.waternet.backend.risk.kb.KbRule;
import com.waternet.backend.risk.kb.KbRuleService;
import com.waternet.backend.zeromq.service.RealtimeDashboardService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 智能问答只读工具集。
 *
 * <p>所有查询都只读、都带条数/时间窗上限，模型只能拿到这里裁剪后的结果，
 * 不接触裸 SQL 与敏感字段。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentToolService {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_SERIES_POINTS = 720;

    private final JdbcTemplate jdbc;
    private final AgentProperties properties;
    private final KbRuleService kbRuleService;
    private final RealtimeDashboardService dashboardService;

    /** 告警/工单事实：优先按 orderId，其次 alarmId（UUID），最后按设备取最近几条。 */
    public Map<String, Object> getAlarm(String alarmId, String orderId, String deviceId, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT o.order_id::text AS order_id, o.device_id, o.leak_level, o.leak_location,
                       o.order_status, o.create_time, o.zone_id, o.event_type, o.confidence,
                       o.evidence_type, o.model_version, o.candidate_pipes::text AS candidate_pipes,
                       d.device_name
                FROM repair_order o
                LEFT JOIN pipe_device d ON d.device_id = o.device_id
                WHERE o.is_delete = FALSE
                """);
        List<Object> args = new ArrayList<>();
        String uuid = firstUuid(orderId, alarmId);
        if (uuid != null) {
            sql.append(" AND o.order_id = ?::uuid");
            args.add(uuid);
        }
        if (deviceId != null && !deviceId.isBlank()) {
            sql.append(" AND o.device_id = ?");
            args.add(deviceId.trim());
        }
        sql.append(" ORDER BY o.create_time DESC LIMIT ?");
        args.add(Math.max(1, Math.min(limit, 10)));

        List<Map<String, Object>> rows = jdbc.query(sql.toString(), (rs, rowNum) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("orderId", rs.getString("order_id"));
            item.put("deviceId", rs.getString("device_id"));
            item.put("deviceName", rs.getString("device_name"));
            item.put("leakLevel", rs.getObject("leak_level"));
            item.put("leakLocation", rs.getString("leak_location"));
            item.put("orderStatus", rs.getObject("order_status"));
            item.put("orderStatusName", statusName(rs.getObject("order_status")));
            Timestamp created = rs.getTimestamp("create_time");
            item.put("createTime", created == null ? null : created.toLocalDateTime().format(TIME_FMT));
            item.put("zoneId", rs.getObject("zone_id"));
            item.put("eventType", rs.getString("event_type"));
            item.put("confidence", rs.getObject("confidence"));
            item.put("evidenceType", rs.getString("evidence_type"));
            item.put("modelVersion", rs.getString("model_version"));
            item.put("candidatePipes", rs.getString("candidate_pipes"));
            return item;
        }, args.toArray());

        return Map.of(
                "tool", "get_alarm",
                "source", "repair_order",
                "found", !rows.isEmpty(),
                "asOf", LocalDateTime.now().format(TIME_FMT),
                "items", rows);
    }

    /**
     * 管段指标与风险：风险等级、管段属性、风险评估快照、绑定测点最新遥测。
     *
     * <p>risk_pipe.flow_lps / pressure_mpa 是管段属性快照（L/s、MPa），
     * 与 device_flow_press 的实时遥测（m³/h、MPa）口径不同，必须分开返回。</p>
     */
    public Map<String, Object> getPipe(String pipeNo) {
        String code = pipeNo == null ? "" : pipeNo.trim().toUpperCase(Locale.ROOT);

        List<Map<String, Object>> pipes = jdbc.query("""
                SELECT pipe_no, road, material, diameter_mm, age_years, depth_m, pressure_mpa,
                       flow_lps, velocity_ms, risk_level, rule_score, install_year, owner_name
                FROM risk_pipe
                WHERE UPPER(pipe_no) = ?
                LIMIT 1
                """, (rs, rowNum) -> {
            Map<String, Object> pipe = new LinkedHashMap<>();
            pipe.put("pipeNo", rs.getString("pipe_no"));
            pipe.put("road", rs.getString("road"));
            pipe.put("material", rs.getString("material"));
            pipe.put("diameterMm", pretty(rs.getObject("diameter_mm")));
            pipe.put("ageYears", pretty(rs.getObject("age_years")));
            pipe.put("depthM", pretty(rs.getObject("depth_m")));
            pipe.put("pressureMpa", pretty(rs.getObject("pressure_mpa")));
            pipe.put("flowLps", pretty(rs.getObject("flow_lps")));
            pipe.put("velocityMs", pretty(rs.getObject("velocity_ms")));
            pipe.put("riskLevel", rs.getString("risk_level"));
            pipe.put("ruleScore", pretty(rs.getObject("rule_score")));
            pipe.put("installYear", rs.getObject("install_year"));
            pipe.put("ownerName", rs.getString("owner_name"));
            return pipe;
        }, code);

        List<Map<String, Object>> snapshots = jdbc.query("""
                SELECT year, rank_no, score, prob, recorded_at
                FROM risk_rank_snapshot
                WHERE UPPER(pipe_no) = ?
                ORDER BY recorded_at DESC
                LIMIT 1
                """, (rs, rowNum) -> {
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("year", rs.getObject("year"));
            snapshot.put("rankNo", rs.getObject("rank_no"));
            snapshot.put("score", pretty(rs.getObject("score")));
            snapshot.put("prob", pretty(rs.getObject("prob")));
            Timestamp recorded = rs.getTimestamp("recorded_at");
            snapshot.put("recordedAt", recorded == null ? null : recorded.toLocalDateTime().format(TIME_FMT));
            return snapshot;
        }, code);

        List<Map<String, Object>> devices = jdbc.query("""
                SELECT device_id, device_name, zone_id
                FROM pipe_device
                WHERE UPPER(pipe_no) = ?
                ORDER BY device_id
                """, (rs, rowNum) -> {
            Map<String, Object> device = new LinkedHashMap<>();
            device.put("deviceId", rs.getString("device_id"));
            device.put("deviceName", rs.getString("device_name"));
            device.put("zoneId", rs.getObject("zone_id"));
            return device;
        }, code);

        Map<String, Object> telemetry = new LinkedHashMap<>();
        if (!devices.isEmpty()) {
            String deviceId = String.valueOf(devices.get(0).get("deviceId"));
            List<Map<String, Object>> latest = jdbc.query("""
                    SELECT collect_time, flow_value, press_value, data_source
                    FROM device_flow_press
                    WHERE device_id = ?
                    ORDER BY collect_time DESC
                    LIMIT 1
                    """, (rs, rowNum) -> {
                Map<String, Object> point = new LinkedHashMap<>();
                Timestamp collected = rs.getTimestamp("collect_time");
                point.put("collectTime", collected == null ? null : collected.toLocalDateTime().format(TIME_FMT));
                point.put("flowM3h", pretty(rs.getObject("flow_value")));
                point.put("pressMpa", pretty(rs.getObject("press_value")));
                point.put("dataSource", rs.getObject("data_source"));
                return point;
            }, deviceId);
            if (!latest.isEmpty()) {
                telemetry.putAll(latest.get(0));
            }
            telemetry.put("deviceId", deviceId);
            telemetry.put("deviceName", devices.get(0).get("deviceName"));
            telemetry.put("mode", properties.getTelemetryMode());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", "get_pipe_profile");
        result.put("source", "risk_pipe");
        result.put("pipeNo", code);
        result.put("found", !pipes.isEmpty());
        result.put("asOf", LocalDateTime.now().format(TIME_FMT));
        result.put("pipe", pipes.isEmpty() ? Map.of() : pipes.get(0));
        result.put("riskSnapshot", snapshots.isEmpty() ? Map.of() : snapshots.get(0));
        result.put("devices", devices);
        result.put("latestTelemetry", telemetry);
        return result;
    }

    /**
     * 管段清单检索：按道路、材质、管龄区间、管径区间筛选 risk_pipe 台账。
     *
     * <p>上游（DeepSeek 或本地规则）先把“大于/不小于/之间”统一换算成闭区间，
     * 这里只按非空字段拼 SQL，不再为每种问法维护独立分支。</p>
     *
     * <p>sort 是白名单排序键（age_desc/age_asc/diameter_desc/diameter_asc），
     * 用于“管龄最大的是哪年的”这类极值问法，不接受任意 SQL 片段。</p>
     *
     * <p>返回总数与裁剪后的前 N 条，避免把 7000 多条管段全部塞给模型。</p>
     */
    public Map<String, Object> searchPipes(String road, String material,
                                           Integer ageMin, Integer ageMax,
                                           Integer diameterMin, Integer diameterMax,
                                           String sort,
                                           int limit) {
        return searchPipes(road, material, null, null, ageMin, ageMax, diameterMin, diameterMax, sort, limit);
    }

    /**
     * 管段清单（S11/S13）：在原有条件上增加精确材质枚举与风险等级集合。
     */
    public Map<String, Object> searchPipes(String road, String material, String materialEnum,
                                           List<String> riskLevels,
                                           Integer ageMin, Integer ageMax,
                                           Integer diameterMin, Integer diameterMax,
                                           String sort,
                                           int limit) {
        PipeFilter filter = buildPipeFilter(road, material, materialEnum, riskLevels,
                ageMin, ageMax, diameterMin, diameterMax);
        return queryPipes(filter, sort, limit);
    }

    /**
     * 管段聚合（S13）：按道路/材质/风险等级/管径分组计数。
     */
    public Map<String, Object> aggregatePipes(String road, String material, String materialEnum,
                                              List<String> riskLevels,
                                              Integer ageMin, Integer ageMax,
                                              Integer diameterMin, Integer diameterMax,
                                              String groupBy, int topN) {
        PipeFilter filter = buildPipeFilter(road, material, materialEnum, riskLevels,
                ageMin, ageMax, diameterMin, diameterMax);
        String group = groupBy == null ? "risk_level" : groupBy.trim().toLowerCase(Locale.ROOT);
        String column;
        switch (group) {
            case "road" -> column = "COALESCE(NULLIF(TRIM(road), ''), '未标注')";
            case "material" -> column = "COALESCE(NULLIF(TRIM(material), ''), '未标注')";
            case "diameter", "diameter_mm" -> {
                group = "diameter_mm";
                column = "COALESCE(diameter_mm::text, '未知')";
            }
            default -> {
                group = "risk_level";
                column = "COALESCE(NULLIF(TRIM(risk_level), ''), '未标注')";
            }
        }
        int cap = Math.max(1, Math.min(topN, 50));
        List<Object> groupArgs = new ArrayList<>(filter.args);
        groupArgs.add(cap);
        List<Map<String, Object>> groups = new ArrayList<>(jdbc.query(
                "SELECT " + column + " AS k, COUNT(*) AS c FROM risk_pipe" + filter.where
                        + " GROUP BY 1 ORDER BY c DESC, k LIMIT ?",
                (rs, rowNum) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("key", rs.getString("k"));
                    item.put("count", rs.getInt("c"));
                    return item;
                }, groupArgs.toArray()));
        Integer total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM risk_pipe" + filter.where, Integer.class, filter.args.toArray());
        int totalValue = total == null ? 0 : total;
        Set<String> present = new HashSet<>();
        for (Map<String, Object> item : groups) {
            present.add(String.valueOf(item.get("key")));
        }
        List<String> canonical = switch (group) {
            case "material" -> List.of("球墨铸铁", "铸铁管", "钢管", "自应力管", "PE管", "UPVC管", "金属管");
            case "risk_level" -> List.of("低风险", "中风险", "较高风险", "高风险");
            default -> List.of();
        };
        for (String key : canonical) {
            if (!present.contains(key)) {
                Map<String, Object> zero = new LinkedHashMap<>();
                zero.put("key", key);
                zero.put("count", 0);
                groups.add(zero);
            }
        }
        if (!canonical.isEmpty()) {
            groups.sort((left, right) -> Integer.compare(
                    ((Number) right.get("count")).intValue(),
                    ((Number) left.get("count")).intValue()));
        }
        for (Map<String, Object> item : groups) {
            int count = ((Number) item.get("count")).intValue();
            item.put("ratio", totalValue == 0 ? 0.0 : Math.round(count * 10000.0 / totalValue) / 10000.0);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", "aggregate_pipes");
        result.put("source", "risk_pipe");
        result.put("asOf", LocalDateTime.now().format(TIME_FMT));
        result.put("groupBy", group);
        result.put("filters", filter.filters);
        result.put("total", totalValue);
        result.put("groupCount", groups.size());
        result.put("groups", groups);
        return result;
    }

    private static final class PipeFilter {
        private final StringBuilder where = new StringBuilder(" WHERE 1=1");
        private final List<Object> args = new ArrayList<>();
        private final Map<String, Object> filters = new LinkedHashMap<>();
    }

    private PipeFilter buildPipeFilter(String road, String material, String materialEnum,
                                       List<String> riskLevels,
                                       Integer ageMin, Integer ageMax,
                                       Integer diameterMin, Integer diameterMax) {
        PipeFilter filter = new PipeFilter();
        String roadText = road == null ? "" : road.trim();
        String materialText = material == null ? "" : material.trim();
        String enumText = normalizeMaterialEnum(materialEnum);
        if (!roadText.isEmpty()) {
            filter.where.append(" AND road ILIKE ?");
            filter.args.add("%" + roadText + "%");
            filter.filters.put("road", roadText);
        }
        if (!materialText.isEmpty()) {
            filter.where.append(" AND material ILIKE ?");
            filter.args.add("%" + materialText + "%");
            filter.filters.put("material", materialText);
        }
        if (!enumText.isEmpty()) {
            filter.where.append(" AND material = ?");
            filter.args.add(enumText);
            filter.filters.put("materialEnum", enumText);
        }
        List<String> levels = normalizeRiskLevels(riskLevels);
        if (!levels.isEmpty()) {
            filter.where.append(" AND risk_level IN (")
                    .append(String.join(",", java.util.Collections.nCopies(levels.size(), "?")))
                    .append(")");
            filter.args.addAll(levels);
            filter.filters.put("riskLevels", levels);
        }
        if (ageMin != null) {
            filter.where.append(" AND age_years >= ?");
            filter.args.add(ageMin);
            filter.filters.put("ageMin", ageMin);
        }
        if (ageMax != null) {
            filter.where.append(" AND age_years <= ?");
            filter.args.add(ageMax);
            filter.filters.put("ageMax", ageMax);
        }
        if (diameterMin != null) {
            filter.where.append(" AND diameter_mm >= ?");
            filter.args.add(diameterMin);
            filter.filters.put("diameterMin", diameterMin);
        }
        if (diameterMax != null) {
            filter.where.append(" AND diameter_mm <= ?");
            filter.args.add(diameterMax);
            filter.filters.put("diameterMax", diameterMax);
        }
        return filter;
    }

    private static String normalizeMaterialEnum(String materialEnum) {
        String text = materialEnum == null ? "" : materialEnum.trim();
        if (text.isEmpty()) {
            return "";
        }
        return switch (text.toUpperCase(Locale.ROOT)) {
            case "PE" -> "PE管";
            case "UPVC" -> "UPVC管";
            default -> text;
        };
    }

    private static List<String> normalizeRiskLevels(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> levels = new ArrayList<>();
        for (String value : raw) {
            if (value == null) {
                continue;
            }
            String text = value.trim();
            if (text.isEmpty()) {
                continue;
            }
            if (text.contains("中以上") || text.contains("中等以上")) {
                addLevel(levels, "中风险");
                addLevel(levels, "较高风险");
                addLevel(levels, "高风险");
                continue;
            }
            if (text.contains("较高以上") || text.contains("较高及以上")) {
                addLevel(levels, "较高风险");
                addLevel(levels, "高风险");
                continue;
            }
            if (text.contains("高以上")) {
                addLevel(levels, "高风险");
                continue;
            }
            switch (text.replace("风险", "").replace("等级", "")) {
                case "低" -> addLevel(levels, "低风险");
                case "中", "中等" -> addLevel(levels, "中风险");
                case "较高", "偏高" -> addLevel(levels, "较高风险");
                case "高" -> addLevel(levels, "高风险");
                default -> {
                    if (text.endsWith("风险")) {
                        addLevel(levels, text);
                    }
                }
            }
        }
        return levels;
    }

    private static void addLevel(List<String> levels, String level) {
        if (!levels.contains(level)) {
            levels.add(level);
        }
    }

    private Map<String, Object> queryPipes(PipeFilter filter, String sort, int limit) {
        Integer total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM risk_pipe" + filter.where, Integer.class, filter.args.toArray());
        int capped = Math.max(1, Math.min(limit, 50));
        String sortKey = sort == null ? "" : sort.trim().toLowerCase(Locale.ROOT);
        String orderBy = switch (sortKey) {
            case "age_desc" -> " ORDER BY age_years DESC NULLS LAST, pipe_no";
            case "age_asc" -> " ORDER BY age_years ASC NULLS LAST, pipe_no";
            case "diameter_desc" -> " ORDER BY diameter_mm DESC NULLS LAST, pipe_no";
            case "diameter_asc" -> " ORDER BY diameter_mm ASC NULLS LAST, pipe_no";
            default -> " ORDER BY pipe_no";
        };
        List<Object> rowArgs = new ArrayList<>(filter.args);
        rowArgs.add(capped);
        List<Map<String, Object>> items = jdbc.query("""
                SELECT pipe_no, road, material, diameter_mm, age_years, install_year,
                       risk_level, flow_lps, pressure_mpa
                FROM risk_pipe
                """ + filter.where + orderBy + " LIMIT ?", (rs, rowNum) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("pipeNo", rs.getString("pipe_no"));
            item.put("road", rs.getString("road"));
            item.put("material", rs.getString("material"));
            item.put("diameterMm", pretty(rs.getObject("diameter_mm")));
            item.put("ageYears", pretty(rs.getObject("age_years")));
            item.put("installYear", rs.getObject("install_year"));
            item.put("riskLevel", rs.getString("risk_level"));
            item.put("flowLps", pretty(rs.getObject("flow_lps")));
            item.put("pressureMpa", pretty(rs.getObject("pressure_mpa")));
            return item;
        }, rowArgs.toArray());
        filter.filters.put("sort", sortKey.isEmpty() ? null : sortKey);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", "search_pipes");
        result.put("source", "risk_pipe");
        result.put("asOf", LocalDateTime.now().format(TIME_FMT));
        result.put("filters", filter.filters);
        result.put("total", total == null ? 0 : total);
        result.put("returned", items.size());
        result.put("truncated", total != null && total > items.size());
        result.put("items", items);
        return result;
    }

    /**
     * 管段相邻关系：pipe_topology 中与本管段共享起止节点的管段。
     *
     * <p>只是拓扑表里的连接关系，不代表水力连通或可关断；若管段未纳入拓扑表，
     * 必须如实说明覆盖范围，不能凭台账属性猜测相邻管段。</p>
     */
    public Map<String, Object> getPipeNeighbors(String pipeNo) {
        String code = pipeNo == null ? "" : pipeNo.trim().toUpperCase(Locale.ROOT);
        List<Map<String, Object>> roots = jdbc.query("""
                SELECT pipe_no, zone_id, node_start, node_end
                FROM pipe_topology
                WHERE UPPER(pipe_no) = ?
                LIMIT 1
                """, (rs, rowNum) -> {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("pipeNo", rs.getString("pipe_no"));
            root.put("zoneId", rs.getObject("zone_id"));
            root.put("nodeStart", rs.getString("node_start"));
            root.put("nodeEnd", rs.getString("node_end"));
            return root;
        }, code);

        Integer topologyCount = jdbc.queryForObject("SELECT COUNT(*) FROM pipe_topology", Integer.class);
        Integer ledgerCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM risk_pipe WHERE UPPER(pipe_no) = ?", Integer.class, code);

        List<Map<String, Object>> neighbors = new ArrayList<>();
        if (!roots.isEmpty()) {
            Map<String, Object> root = roots.get(0);
            Object start = root.get("nodeStart");
            Object end = root.get("nodeEnd");
            neighbors = jdbc.query("""
                    SELECT t.pipe_no, t.zone_id,
                           COALESCE(r.material, t.pipe_material) AS material,
                           COALESCE(r.diameter_mm, t.pipe_diameter) AS diameter,
                           r.road, r.risk_level
                    FROM pipe_topology t
                    LEFT JOIN risk_pipe r ON r.pipe_no = t.pipe_no
                    WHERE UPPER(t.pipe_no) <> ?
                      AND (t.node_start IN (?, ?) OR t.node_end IN (?, ?))
                    ORDER BY t.pipe_no
                    """, (rs, rowNum) -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("pipeNo", rs.getString("pipe_no"));
                item.put("zoneId", rs.getObject("zone_id"));
                item.put("material", rs.getString("material"));
                item.put("diameterMm", pretty(rs.getObject("diameter")));
                item.put("road", rs.getString("road"));
                item.put("riskLevel", rs.getString("risk_level"));
                return item;
            }, code, start, end, start, end);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", "get_pipe_neighbors");
        result.put("source", "pipe_topology");
        result.put("pipeNo", code);
        result.put("found", !roots.isEmpty());
        result.put("inRiskLedger", ledgerCount != null && ledgerCount > 0);
        result.put("topologyPipeCount", topologyCount == null ? 0 : topologyCount);
        result.put("pipe", roots.isEmpty() ? Map.of() : roots.get(0));
        result.put("neighbors", neighbors);
        result.put("asOf", LocalDateTime.now().format(TIME_FMT));
        return result;
    }

    // ────────────────── 真实拓扑（S12，基于 risk_pipe.geom） ──────────────────

    private volatile TopologyIndex topologyIndex;

    private TopologyIndex topologyIndex() {
        TopologyIndex local = topologyIndex;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (topologyIndex == null) {
                topologyIndex = loadTopology();
            }
            return topologyIndex;
        }
    }

    private static final class TopologyIndex {
        private int pipeCount;
        private int validEdgeCount;
        private int nodeCount;
        private int componentCount;
        private int largestComponentPipes;
        private int isolatedPipeCount;
        private int insufficientNodeCount;
        private final List<String> insufficientPipes = new ArrayList<>();
        private final Map<String, List<String>> neighbors = new HashMap<>();
    }

    private TopologyIndex loadTopology() {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT pipe_no,
                       ST_AsText(ST_StartPoint(geom)) AS start_point,
                       ST_AsText(ST_EndPoint(geom)) AS end_point
                FROM risk_pipe
                WHERE geom IS NOT NULL
                ORDER BY pipe_no
                """, (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("pipeNo", rs.getString("pipe_no"));
            row.put("start", pointKey(rs.getString("start_point")));
            row.put("end", pointKey(rs.getString("end_point")));
            return row;
        });

        TopologyIndex index = new TopologyIndex();
        index.pipeCount = rows.size();
        Map<String, Set<String>> nodePipes = new HashMap<>();
        Map<String, String> parent = new HashMap<>();
        List<String[]> edges = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String pipeNo = String.valueOf(row.get("pipeNo"));
            String start = String.valueOf(row.get("start"));
            String end = String.valueOf(row.get("end"));
            if (start.equals(end)) {
                index.insufficientNodeCount++;
                index.insufficientPipes.add(pipeNo);
                continue;
            }
            index.validEdgeCount++;
            nodePipes.computeIfAbsent(start, key -> new LinkedHashSet<>()).add(pipeNo);
            nodePipes.computeIfAbsent(end, key -> new LinkedHashSet<>()).add(pipeNo);
            union(parent, start, end);
            edges.add(new String[]{pipeNo, start, end});
        }
        index.nodeCount = nodePipes.size();

        Map<String, Integer> componentPipes = new HashMap<>();
        for (String[] edge : edges) {
            String root = find(parent, edge[1]);
            componentPipes.merge(root, 1, Integer::sum);
        }
        index.componentCount = componentPipes.size();
        index.largestComponentPipes = componentPipes.values().stream()
                .mapToInt(Integer::intValue).max().orElse(0);

        for (Map<String, Object> row : rows) {
            String pipeNo = String.valueOf(row.get("pipeNo"));
            String start = String.valueOf(row.get("start"));
            String end = String.valueOf(row.get("end"));
            Set<String> around = new LinkedHashSet<>();
            around.addAll(nodePipes.getOrDefault(start, Set.of()));
            around.addAll(nodePipes.getOrDefault(end, Set.of()));
            around.remove(pipeNo);
            if (around.isEmpty()) {
                index.isolatedPipeCount++;
            } else {
                index.neighbors.put(pipeNo, new ArrayList<>(around));
            }
        }
        return index;
    }

    private static String find(Map<String, String> parent, String node) {
        parent.putIfAbsent(node, node);
        String root = node;
        while (!root.equals(parent.get(root))) {
            root = parent.get(root);
        }
        String current = node;
        while (!current.equals(root)) {
            String next = parent.get(current);
            parent.put(current, root);
            current = next;
        }
        return root;
    }

    private static void union(Map<String, String> parent, String left, String right) {
        String rootLeft = find(parent, left);
        String rootRight = find(parent, right);
        if (!rootLeft.equals(rootRight)) {
            parent.put(rootLeft, rootRight);
        }
    }

    private static String pointKey(String wkt) {
        if (wkt == null) {
            return "";
        }
        int open = wkt.indexOf('(');
        int close = wkt.indexOf(')');
        if (open < 0 || close <= open) {
            return wkt;
        }
        String[] parts = wkt.substring(open + 1, close).trim().split("\\s+");
        if (parts.length < 2) {
            return wkt;
        }
        try {
            return String.format(Locale.ROOT, "%.6f,%.6f",
                    Double.parseDouble(parts[0]), Double.parseDouble(parts[1]));
        } catch (NumberFormatException ex) {
            return wkt;
        }
    }

    public Map<String, Object> getPipeNeighborsV2(String pipeNo) {
        String code = pipeNo == null ? "" : pipeNo.trim().toUpperCase(Locale.ROOT);
        TopologyIndex index = topologyIndex();
        Map<String, Object> root = queryPipeBrief(code);
        List<String> neighborIds = index.neighbors.getOrDefault(code, List.of());
        List<Map<String, Object>> neighbors = new ArrayList<>();
        if (!neighborIds.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(neighborIds.size(), "?"));
            List<Object> args = new ArrayList<>(neighborIds);
            neighbors = jdbc.query(
                    "SELECT pipe_no, road, material, diameter_mm, age_years, risk_level, rule_score"
                            + " FROM risk_pipe WHERE pipe_no IN (" + placeholders + ") ORDER BY pipe_no",
                    (rs, rowNum) -> pipeBrief(rs), args.toArray());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", "get_pipe_neighbors_v2");
        result.put("source", "risk_pipe.geom");
        result.put("pipeNo", code);
        result.put("found", !root.isEmpty());
        result.put("inRiskLedger", !root.isEmpty());
        result.put("pipe", root);
        result.put("degree", neighbors.size());
        result.put("neighborCount", neighbors.size());
        result.put("neighbors", neighbors);
        result.put("topologyPipeCount", index.pipeCount);
        result.put("topologyNodeCount", index.nodeCount);
        result.put("asOf", LocalDateTime.now().format(TIME_FMT));
        return result;
    }

    public Map<String, Object> getTopologyStats() {
        TopologyIndex index = topologyIndex();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", "get_topology_stats");
        result.put("source", "risk_pipe.geom");
        result.put("includedPipeCount", index.pipeCount);
        result.put("validEdgeCount", index.validEdgeCount);
        result.put("nodeCount", index.nodeCount);
        result.put("componentCount", index.componentCount);
        result.put("largestComponentPipes", index.largestComponentPipes);
        result.put("isolatedPipeCount", index.isolatedPipeCount);
        result.put("insufficientNodeCount", index.insufficientNodeCount);
        result.put("insufficientPipes", index.insufficientPipes);
        result.put("asOf", LocalDateTime.now().format(TIME_FMT));
        return result;
    }

    private Map<String, Object> queryPipeBrief(String pipeNo) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT pipe_no, road, material, diameter_mm, age_years, risk_level, rule_score
                FROM risk_pipe WHERE UPPER(pipe_no) = ? LIMIT 1
                """, (rs, rowNum) -> pipeBrief(rs), pipeNo);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    private Map<String, Object> pipeBrief(ResultSet rs) throws SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("pipeNo", rs.getString("pipe_no"));
        item.put("road", rs.getString("road"));
        item.put("material", rs.getString("material"));
        item.put("diameterMm", pretty(rs.getObject("diameter_mm")));
        item.put("ageYears", pretty(rs.getObject("age_years")));
        item.put("riskLevel", rs.getString("risk_level"));
        item.put("ruleScore", pretty(rs.getObject("rule_score")));
        return item;
    }

    // ────────────────── 2024 历史工单（S14） ──────────────────

    private static final String HISTORY_CONDITION =
            " evidence_type = 'HISTORY_BACKFILL' AND is_delete = FALSE"
                    + " AND create_time >= TIMESTAMP '2024-01-01 00:00:00'"
                    + " AND create_time < TIMESTAMP '2025-01-01 00:00:00'";

    private static final String HISTORY_WHERE = " WHERE o.evidence_type = 'HISTORY_BACKFILL'"
            + " AND o.is_delete = FALSE"
            + " AND o.create_time >= TIMESTAMP '2024-01-01 00:00:00'"
            + " AND o.create_time < TIMESTAMP '2025-01-01 00:00:00'";

    private static final String REPAIR_ORDER_COLUMNS =
            "o.order_id, o.device_id, o.candidate_pipes, o.create_time, o.event_type,"
                    + " o.confidence, o.leak_level, o.order_status, o.finish_time, o.assign_user_id";

    private static final java.util.regex.Pattern CANDIDATE_PIPE_PATTERN =
            java.util.regex.Pattern.compile("\"pipeId\"\\s*:\\s*\"([^\"]+)\"");

    public Map<String, Object> queryRepairOrders(String keyword, Integer month,
                                                 Integer leakLevel, String road) {
        String key = keyword == null ? "" : keyword.trim();
        StringBuilder where = new StringBuilder(HISTORY_WHERE);
        List<Object> args = new ArrayList<>();
        String hitType = "none";
        if (!key.isEmpty()) {
            if (key.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
                where.append(" AND o.order_id = ?::uuid");
                args.add(key.toLowerCase(Locale.ROOT));
                hitType = "order_id";
            } else if (key.toUpperCase(Locale.ROOT).startsWith("HIST-")) {
                where.append(" AND UPPER(o.device_id) = ?");
                args.add(key.toUpperCase(Locale.ROOT));
                hitType = "device_id";
            } else if (key.toUpperCase(Locale.ROOT).matches("SGD\\d{8}")) {
                where.append(" AND UPPER(o.candidate_pipes->0->>'pipeId') = ?");
                args.add(key.toUpperCase(Locale.ROOT));
                hitType = "pipe_no";
            } else {
                Map<String, Object> invalid = new LinkedHashMap<>();
                invalid.put("tool", "query_repair_orders");
                invalid.put("source", "repair_order");
                invalid.put("found", false);
                invalid.put("hitType", "none");
                invalid.put("keyword", key);
                invalid.put("matchCount", 0);
                invalid.put("message", "无法识别编号格式，请提供工单号(UUID)、设备号(HIST-*)或管段号(SGD########)");
                invalid.put("asOf", LocalDateTime.now().format(TIME_FMT));
                return invalid;
            }
        }
        if (month != null) {
            where.append(" AND EXTRACT(MONTH FROM o.create_time) = ?");
            args.add(month);
        }
        if (leakLevel != null) {
            where.append(" AND o.leak_level = ?");
            args.add(leakLevel);
        }
        if (road != null && !road.isBlank()) {
            where.append(" AND o.candidate_pipes->0->>'pipeId' IN"
                    + " (SELECT pipe_no FROM risk_pipe WHERE road = ?)");
            args.add(road.trim());
        }

        Integer matchCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM repair_order o" + where, Integer.class, args.toArray());
        List<Object> itemArgs = new ArrayList<>(args);
        itemArgs.add(1);
        List<Map<String, Object>> items = jdbc.query(
                "SELECT " + REPAIR_ORDER_COLUMNS + " FROM repair_order o" + where
                        + " ORDER BY o.create_time DESC LIMIT ?",
                (rs, rowNum) -> mapRepairOrder(rs), itemArgs.toArray());
        Integer totalHistory = jdbc.queryForObject(
                "SELECT COUNT(*) FROM repair_order WHERE" + HISTORY_CONDITION, Integer.class);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", "query_repair_orders");
        result.put("source", "repair_order");
        result.put("keyword", key.isEmpty() ? null : key);
        result.put("hitType", hitType);
        result.put("found", !items.isEmpty());
        result.put("matchCount", matchCount == null ? 0 : matchCount);
        result.put("totalHistory", totalHistory == null ? 0 : totalHistory);
        result.put("item", items.isEmpty() ? Map.of() : items.get(0));
        result.put("items", items);
        result.put("asOf", LocalDateTime.now().format(TIME_FMT));
        return result;
    }

    public Map<String, Object> getRepairOrderStats(String groupBy, int topN,
                                                   Integer month, Integer leakLevel, String road) {
        String group = groupBy == null ? "month" : groupBy.trim().toLowerCase(Locale.ROOT);
        StringBuilder where = new StringBuilder(HISTORY_WHERE);
        List<Object> args = new ArrayList<>();
        if (month != null) {
            where.append(" AND EXTRACT(MONTH FROM o.create_time) = ?");
            args.add(month);
        }
        if (leakLevel != null) {
            where.append(" AND o.leak_level = ?");
            args.add(leakLevel);
        }
        if (road != null && !road.isBlank()) {
            where.append(" AND o.candidate_pipes->0->>'pipeId' IN"
                    + " (SELECT pipe_no FROM risk_pipe WHERE road = ?)");
            args.add(road.trim());
        }
        Integer total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM repair_order o" + where, Integer.class, args.toArray());
        int cap = Math.max(1, Math.min(topN, 50));
        List<Object> groupArgs = new ArrayList<>(args);
        groupArgs.add(cap);

        List<Map<String, Object>> groups = new ArrayList<>();
        int unmatchedRoadCount = 0;
        if ("road".equals(group)) {
            groups = jdbc.query(
                    "SELECT COALESCE(NULLIF(TRIM(r.road), ''), '未匹配') AS k, COUNT(*) AS c"
                            + " FROM repair_order o LEFT JOIN risk_pipe r"
                            + " ON r.pipe_no = o.candidate_pipes->0->>'pipeId'"
                            + where + " GROUP BY 1 ORDER BY c DESC, k LIMIT ?",
                    (rs, rowNum) -> countItem(rs.getString("k"), rs.getInt("c")), groupArgs.toArray());
            Integer miss = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM repair_order o LEFT JOIN risk_pipe r"
                            + " ON r.pipe_no = o.candidate_pipes->0->>'pipeId'"
                            + where + " AND r.pipe_no IS NULL", Integer.class, args.toArray());
            unmatchedRoadCount = miss == null ? 0 : miss;
            groups.removeIf(item -> "未匹配".equals(item.get("key")));
        } else if ("leak_level".equals(group)) {
            groups = jdbc.query(
                    "SELECT o.leak_level::text AS k, COUNT(*) AS c FROM repair_order o" + where
                            + " GROUP BY 1 ORDER BY 1",
                    (rs, rowNum) -> countItem(rs.getString("k"), rs.getInt("c")), args.toArray());
            fillGroups(groups, List.of("1", "2", "3"), true);
        } else if ("event_type".equals(group)) {
            groups = jdbc.query(
                    "SELECT COALESCE(NULLIF(TRIM(o.event_type), ''), '未知') AS k, COUNT(*) AS c"
                            + " FROM repair_order o" + where + " GROUP BY 1 ORDER BY c DESC, k LIMIT ?",
                    (rs, rowNum) -> countItem(rs.getString("k"), rs.getInt("c")), groupArgs.toArray());
        } else {
            group = "month";
            groups = jdbc.query(
                    "SELECT EXTRACT(MONTH FROM o.create_time)::int::text AS k, COUNT(*) AS c"
                            + " FROM repair_order o" + where + " GROUP BY 1 ORDER BY 1",
                    (rs, rowNum) -> countItem(rs.getString("k"), rs.getInt("c")), args.toArray());
            fillGroups(groups, List.of("1", "2", "3", "4", "5", "6",
                    "7", "8", "9", "10", "11", "12"), true);
        }

        int totalValue = total == null ? 0 : total;
        for (Map<String, Object> item : groups) {
            int count = ((Number) item.get("count")).intValue();
            item.put("ratio", totalValue == 0 ? 0.0 : Math.round(count * 10000.0 / totalValue) / 10000.0);
        }
        Map<String, Object> top = groups.isEmpty() ? Map.of() : groups.get(0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", "get_repair_order_stats");
        result.put("source", "repair_order");
        result.put("groupBy", group);
        result.put("total", totalValue);
        result.put("groupCount", groups.size());
        result.put("groups", groups);
        result.put("topKey", top.getOrDefault("key", null));
        result.put("topCount", top.getOrDefault("count", 0));
        if ("road".equals(group)) {
            result.put("candidatePipeRoadJoin", true);
            result.put("unmatchedRoadCount", unmatchedRoadCount);
        }
        result.put("asOf", LocalDateTime.now().format(TIME_FMT));
        return result;
    }

    private static Map<String, Object> countItem(String key, int count) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("key", key);
        item.put("count", count);
        return item;
    }

    private static void fillGroups(List<Map<String, Object>> groups, List<String> keys, boolean numericOrder) {
        Set<String> present = new HashSet<>();
        for (Map<String, Object> item : groups) {
            present.add(String.valueOf(item.get("key")));
        }
        for (String key : keys) {
            if (!present.contains(key)) {
                groups.add(countItem(key, 0));
            }
        }
        if (numericOrder) {
            groups.sort(Comparator.comparingInt(item -> {
                try {
                    return Integer.parseInt(String.valueOf(item.get("key")));
                } catch (NumberFormatException ex) {
                    return 0;
                }
            }));
        }
    }

    private Map<String, Object> mapRepairOrder(ResultSet rs) throws SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        String candidates = rs.getString("candidate_pipes");
        item.put("orderId", rs.getString("order_id"));
        item.put("deviceId", rs.getString("device_id"));
        item.put("candidatePipes", candidates);
        item.put("pipeId", firstCandidatePipe(candidates));
        Timestamp createTime = rs.getTimestamp("create_time");
        item.put("createTime", createTime == null ? null : createTime.toLocalDateTime().format(TIME_FMT));
        item.put("eventType", rs.getString("event_type"));
        item.put("confidence", pretty(rs.getObject("confidence")));
        item.put("leakLevel", rs.getObject("leak_level"));
        item.put("orderStatus", rs.getObject("order_status"));
        Timestamp finishTime = rs.getTimestamp("finish_time");
        item.put("finishTime", finishTime == null ? null : finishTime.toLocalDateTime().format(TIME_FMT));
        item.put("assignUserId", rs.getObject("assign_user_id"));
        item.put("evidenceType", "HISTORY_BACKFILL");
        return item;
    }

    private static String firstCandidatePipe(String candidates) {
        if (candidates == null || candidates.isBlank()) {
            return "";
        }
        java.util.regex.Matcher matcher = CANDIDATE_PIPE_PATTERN.matcher(candidates);
        return matcher.find() ? matcher.group(1) : "";
    }

    public Map<String, Object> getDashboard() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", "get_dashboard_snapshot");
        result.put("source", "realtime_dashboard");
        result.put("asOf", LocalDateTime.now().format(TIME_FMT));
        result.put("data", dashboardService.snapshot());
        return result;
    }

    public List<Map<String, Object>> getKbRules(String material, Integer age) {
        return kbRuleService.matchPublished(material, age == null ? null : age.doubleValue())
                .stream()
                .map(KbRule::toMap)
                .toList();
    }

    /**
     * 时序趋势工具：返回裁剪后的序列与统计摘要。
     *
     * @param metric flow / press
     */
    public Map<String, Object> getTrend(String deviceId, String metric, int minutes) {
        String column = "press".equalsIgnoreCase(metric) ? "press_value" : "flow_value";
        String normalizedMetric = "press".equalsIgnoreCase(metric) ? "press" : "flow";
        int window = Math.max(5, Math.min(minutes, 10_080));

        List<Map<String, Object>> points = jdbc.query(
                """
                SELECT collect_time, %s AS value, data_source
                FROM device_flow_press
                WHERE device_id = ?
                  AND collect_time >= NOW() - (? * INTERVAL '1 minute')
                  AND %s IS NOT NULL
                ORDER BY collect_time ASC
                """.formatted(column, column),
                (rs, rowNum) -> {
                    Map<String, Object> point = new LinkedHashMap<>();
                    point.put("t", rs.getTimestamp("collect_time").toLocalDateTime().format(TIME_FMT));
                    point.put("v", rs.getBigDecimal("value"));
                    point.put("src", rs.getObject("data_source"));
                    return point;
                },
                deviceId.trim(), window);

        Map<String, Object> deviceMeta = jdbc.query("""
                SELECT d.device_name, d.zone_id, z.zone_name, d.pipe_no
                FROM pipe_device d
                LEFT JOIN dma_zone z ON z.zone_id = d.zone_id
                WHERE d.device_id = ?
                """, rs -> {
            if (!rs.next()) {
                return new LinkedHashMap<>();
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("deviceName", rs.getString("device_name") == null ? "" : rs.getString("device_name"));
            meta.put("zoneId", rs.getObject("zone_id") == null ? 0 : rs.getObject("zone_id"));
            meta.put("zoneName", rs.getString("zone_name") == null ? "" : rs.getString("zone_name"));
            meta.put("pipeNo", rs.getString("pipe_no") == null ? "" : rs.getString("pipe_no"));
            return meta;
        }, deviceId.trim());

        String unit = "press".equals(normalizedMetric) ? "MPa" : "m³/h";

        if (points.isEmpty()) {
            // 窗口内无数据时补一条“最近一次采集”，便于回答“目前是多少”而不是只说没数据
            Map<String, Object> latestAvailable = jdbc.query(
                    """
                    SELECT collect_time, %s AS value
                    FROM device_flow_press
                    WHERE device_id = ?
                      AND %s IS NOT NULL
                    ORDER BY collect_time DESC
                    LIMIT 1
                    """.formatted(column, column),
                    rs -> {
                        if (!rs.next()) {
                            return new LinkedHashMap<>();
                        }
                        Map<String, Object> latest = new LinkedHashMap<>();
                        latest.put("t", rs.getTimestamp("collect_time").toLocalDateTime().format(TIME_FMT));
                        latest.put("v", round(rs.getBigDecimal("value").doubleValue()));
                        return latest;
                    },
                    deviceId.trim());

            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("tool", "get_trend");
            empty.put("metric", normalizedMetric);
            empty.put("deviceId", deviceId);
            empty.put("device", deviceMeta);
            empty.put("windowMinutes", window);
            empty.put("sampleCount", 0);
            empty.put("found", false);
            empty.put("dataSource", properties.getTelemetryMode());
            empty.put("unit", unit);
            empty.put("asOf", LocalDateTime.now().format(TIME_FMT));
            empty.put("series", List.of());
            empty.put("summary", Map.of());
            empty.put("latestAvailable", latestAvailable);
            return empty;
        }

        List<Map<String, Object>> series = downsample(points, MAX_SERIES_POINTS);
        Map<String, Object> summary = summarize(points);
        List<Integer> sources = points.stream()
                .map(point -> point.get("src") == null ? null : ((Number) point.get("src")).intValue())
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tool", "get_trend");
        result.put("metric", normalizedMetric);
        result.put("unit", unit);
        result.put("deviceId", deviceId);
        result.put("device", deviceMeta);
        result.put("windowMinutes", window);
        result.put("sampleCount", points.size());
        result.put("found", true);
        result.put("dataSource", properties.getTelemetryMode());
        result.put("rawDataSources", sources);
        result.put("asOf", LocalDateTime.now().format(TIME_FMT));
        result.put("series", series);
        result.put("summary", summary);
        return result;
    }

    private List<Map<String, Object>> downsample(List<Map<String, Object>> points, int maxPoints) {
        if (points.size() <= maxPoints) {
            return points;
        }
        int step = (int) Math.ceil(points.size() / (double) maxPoints);
        List<Map<String, Object>> result = new ArrayList<>();
        for (int i = 0; i < points.size(); i += step) {
            result.add(points.get(i));
        }
        return result;
    }

    private Map<String, Object> summarize(List<Map<String, Object>> points) {
        List<java.math.BigDecimal> values = points.stream()
                .map(point -> (java.math.BigDecimal) point.get("v"))
                .sorted()
                .toList();
        int size = values.size();
        double min = values.get(0).doubleValue();
        double max = values.get(size - 1).doubleValue();
        double mean = values.stream().mapToDouble(java.math.BigDecimal::doubleValue).average().orElse(0);
        double p95 = values.get(Math.min(size - 1, (int) Math.ceil(size * 0.95) - 1)).doubleValue();

        LocalDateTime firstTime = LocalDateTime.parse((String) points.get(0).get("t"), TIME_FMT);
        LocalDateTime lastTime = LocalDateTime.parse((String) points.get(size - 1).get("t"), TIME_FMT);
        long spanSeconds = Math.max(Duration.between(firstTime, lastTime).getSeconds(), 1);
        double missingRate = 0;
        if (points.size() > 2) {
            List<Long> gaps = new ArrayList<>();
            for (int i = 1; i < points.size(); i++) {
                LocalDateTime previous = LocalDateTime.parse((String) points.get(i - 1).get("t"), TIME_FMT);
                LocalDateTime current = LocalDateTime.parse((String) points.get(i).get("t"), TIME_FMT);
                gaps.add(Math.max(Duration.between(previous, current).getSeconds(), 1));
            }
            gaps.sort(Comparator.naturalOrder());
            long medianInterval = gaps.get(gaps.size() / 2);
            long expected = spanSeconds / Math.max(medianInterval, 1) + 1;
            missingRate = Math.max(0, Math.min(1, 1 - points.size() / (double) expected));
        }

        double slopePerHour = slopePerHour(points);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("firstValue", round(values.get(0).doubleValue()));
        summary.put("lastValue", round(values.get(size - 1).doubleValue()));
        summary.put("min", round(min));
        summary.put("max", round(max));
        summary.put("mean", round(mean));
        summary.put("p95", round(p95));
        summary.put("slopePerHour", round(slopePerHour));
        summary.put("missingRate", round(missingRate));
        summary.put("windowStart", points.get(0).get("t"));
        summary.put("windowEnd", points.get(size - 1).get("t"));
        return summary;
    }

    private double slopePerHour(List<Map<String, Object>> points) {
        int size = points.size();
        if (size < 2) {
            return 0;
        }
        LocalDateTime base = LocalDateTime.parse((String) points.get(0).get("t"), TIME_FMT);
        double sumX = 0;
        double sumY = 0;
        double sumXY = 0;
        double sumXX = 0;
        for (Map<String, Object> point : points) {
            LocalDateTime time = LocalDateTime.parse((String) point.get("t"), TIME_FMT);
            double x = Duration.between(base, time).getSeconds() / 3600.0;
            double y = ((java.math.BigDecimal) point.get("v")).doubleValue();
            sumX += x;
            sumY += y;
            sumXY += x * y;
            sumXX += x * x;
        }
        double denominator = size * sumXX - sumX * sumX;
        if (Math.abs(denominator) < 1e-9) {
            return 0;
        }
        return (size * sumXY - sumX * sumY) / denominator;
    }

    private static double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    /** 数值转成便于展示的形式：整数值输出整数（300 而不是 300.0），其余保留 3 位小数。 */
    private static Object pretty(Object value) {
        if (!(value instanceof Number number)) {
            return null;
        }
        double raw = number.doubleValue();
        if (Math.abs(raw - Math.rint(raw)) < 1e-9) {
            return (long) Math.rint(raw);
        }
        return round(raw);
    }

    private static String statusName(Object status) {
        if (status == null) {
            return "未知";
        }
        return switch (((Number) status).intValue()) {
            case 0 -> "待处理";
            case 1 -> "处理中";
            case 2 -> "已完成";
            default -> "未知";
        };
    }

    private static String firstUuid(String... values) {
        for (String value : values) {
            if (value != null && value.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
                return value.toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }
}