package com.waternet.backend.risk.kb;

import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 知识库 v0（P1-7）：kb_source 与 kb_rule 的读写、发布、停用与匹配。
 *
 * <p>定稿口径（改进设计 D9）：
 * <ul>
 *   <li>规则为结构化列，不使用自由 JSON；</li>
 *   <li>v0 为 4 材 × 3 阶段 = 12 条；同一 material+stage 允许多条，由 status 控制生效版本；</li>
 *   <li>命中多条时按 level_hint → cost_level → window_hours 字典序取首选，其余列备选，不做冲突消解；</li>
 *   <li>evidence 必须回填 rule_id；source_id 允许为空，但页面提示「来源待补」。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbRuleService {

    public static final List<String> MATERIALS = List.of("灰口铸铁", "球墨铸铁", "钢管", "PE");

    public static final Map<Integer, String> STAGES = new LinkedHashMap<>() {{
        put(1, "早期（新建/稳定期）");
        put(2, "中期（劣化期）");
        put(3, "后期（更新期）");
    }};

    /** 动作码白名单：建议校验层只接受这里列出的动作。 */
    public static final Map<String, String> ACTIONS = new LinkedHashMap<>() {{
        put("INSPECT_ROUTINE", "常规巡检");
        put("INSPECT_INTENSIVE", "加密巡检");
        put("CCTV_INSPECTION", "CCTV/内窥检测");
        put("PRESSURE_TEST", "压力试验");
        put("LEAK_REPAIR", "漏点修复");
        put("VALVE_MAINTENANCE", "阀门维护");
        put("CATHODIC_PROTECTION", "防腐/阴极保护");
        put("MONITORING", "在线监测");
        put("PARTIAL_REPLACE", "局部更换");
        put("FULL_REPLACE", "整段改造");
        put("DISPATCH_REPAIR", "派单抢修");
        put("EMERGENCY_ISOLATION", "紧急隔离");
    }};

    private static final List<String> LEVELS = List.of("P0", "P1", "P2", "P3");

    private static final String RULE_COLUMNS =
            "r.rule_id, r.material, r.age_from, r.age_to, r.stage, r.action_code, r.action_label, " +
            "r.level_hint, r.window_hours, r.review_days, r.owner_role, r.cost_level, r.shutdown, " +
            "r.evidence_tpl, r.source_id, s.title AS source_title, r.version, r.status, " +
            "r.effective_from, r.updated_at ";

    private static final String RULE_FROM = "FROM kb_rule r LEFT JOIN kb_source s ON s.source_id = r.source_id ";

    private final JdbcTemplate jdbc;

    // ── 规则读取 ────────────────────────────────────────────────

    public List<KbRule> listRules(String material, String status) {
        StringBuilder sql = new StringBuilder("SELECT ").append(RULE_COLUMNS).append(RULE_FROM).append("WHERE 1 = 1 ");
        List<Object> args = new ArrayList<>();
        if (material != null && !material.isBlank()) {
            sql.append("AND r.material = ? ");
            args.add(material.trim());
        }
        if (status != null && !status.isBlank()) {
            sql.append("AND r.status = ? ");
            args.add(status.trim());
        }
        sql.append("ORDER BY r.material, r.age_from, r.rule_id");
        return jdbc.query(sql.toString(), (rs, i) -> mapRule(rs), args.toArray());
    }

    public KbRule get(String ruleId) {
        List<KbRule> rows = jdbc.query(
                "SELECT " + RULE_COLUMNS + RULE_FROM + "WHERE r.rule_id = ?", (rs, i) -> mapRule(rs), ruleId);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "规则不存在：" + ruleId);
        }
        return rows.get(0);
    }

    /**
     * 按管材 + 管龄匹配已生效规则，按 level_hint → cost_level → window_hours 排序。
     * 第一条为首选，其余为备选（不合并、不推导新动作）。
     */
    public List<KbRule> matchPublished(String material, Double age) {
        if (material == null || material.isBlank() || age == null) {
            return List.of();
        }
        return jdbc.query(
                "SELECT " + RULE_COLUMNS + RULE_FROM +
                        "WHERE r.status = 'published' AND r.material = ? " +
                        "AND ? >= r.age_from AND (r.age_to IS NULL OR ? <= r.age_to) " +
                        "ORDER BY r.level_hint NULLS LAST, r.cost_level NULLS LAST, r.window_hours NULLS LAST, r.rule_id",
                (rs, i) -> mapRule(rs), material.trim(), age, age);
    }

    /** 知识库版本：当前所有规则版本号的最大值，写入建议快照。 */
    public int kbVersion() {
        Integer v = jdbc.queryForObject("SELECT COALESCE(MAX(version), 0) FROM kb_rule", Integer.class);
        return v == null ? 0 : v;
    }

    // ── 规则写入 ────────────────────────────────────────────────

    @Transactional
    public KbRule createRule(KbRuleRequest req) {
        Validated v = validate(req);
        String ruleId = nextRuleId(v.material);
        jdbc.update("INSERT INTO kb_rule (rule_id, material, age_from, age_to, stage, action_code, action_label, " +
                        "level_hint, window_hours, review_days, owner_role, cost_level, shutdown, evidence_tpl, " +
                        "source_id, version, status, effective_from) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 'draft', ?)",
                ruleId, v.material, v.ageFrom, v.ageTo, v.stage, v.actionCode, v.actionLabel,
                v.levelHint, v.windowHours, v.reviewDays, v.ownerRole, v.costLevel, v.shutdown,
                v.evidenceTpl, v.sourceId, v.effectiveFrom);
        log.info("知识库新建规则 {}：{} {}–{} 年 → {}", ruleId, v.material, v.ageFrom,
                v.ageTo == null ? "∞" : v.ageTo, v.actionCode);
        return get(ruleId);
    }

    @Transactional
    public KbRule updateRule(String ruleId, KbRuleRequest req) {
        KbRule existing = get(ruleId);
        if ("disabled".equals(existing.status())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "已停用的规则不可编辑，请新建规则");
        }
        Validated v = validate(req);
        jdbc.update("UPDATE kb_rule SET material = ?, age_from = ?, age_to = ?, stage = ?, action_code = ?, " +
                        "action_label = ?, level_hint = ?, window_hours = ?, review_days = ?, owner_role = ?, " +
                        "cost_level = ?, shutdown = ?, evidence_tpl = ?, source_id = ?, effective_from = ?, " +
                        "version = version + 1, status = 'draft', updated_at = now() WHERE rule_id = ?",
                v.material, v.ageFrom, v.ageTo, v.stage, v.actionCode, v.actionLabel, v.levelHint,
                v.windowHours, v.reviewDays, v.ownerRole, v.costLevel, v.shutdown, v.evidenceTpl,
                v.sourceId, v.effectiveFrom, ruleId);
        return get(ruleId);
    }

    /** 发布：校验引用完整性 → 停用同材质同阶段的旧版本 → 本规则置为 published。 */
    @Transactional
    public KbRule publish(String ruleId) {
        KbRule rule = get(ruleId);
        if ("published".equals(rule.status())) {
            return rule;
        }
        checkSource(rule.sourceId());
        jdbc.update("UPDATE kb_rule SET status = 'disabled', updated_at = now() " +
                        "WHERE material = ? AND stage = ? AND status = 'published' AND rule_id <> ?",
                rule.material(), rule.stage(), ruleId);
        jdbc.update("UPDATE kb_rule SET status = 'published', " +
                        "effective_from = COALESCE(effective_from, ?), updated_at = now() WHERE rule_id = ?",
                rule.effectiveFrom() == null ? LocalDate.now() : rule.effectiveFrom(), ruleId);
        return get(ruleId);
    }

    @Transactional
    public KbRule disable(String ruleId) {
        KbRule rule = get(ruleId);
        if ("disabled".equals(rule.status())) {
            return rule;
        }
        jdbc.update("UPDATE kb_rule SET status = 'disabled', updated_at = now() WHERE rule_id = ?", ruleId);
        return get(ruleId);
    }

    // ── 标准来源 ────────────────────────────────────────────────

    public List<Map<String, Object>> listSources() {
        return jdbc.query("SELECT source_id, title, issuer, doc_no, version, publish_date, status, note, updated_at " +
                "FROM kb_source ORDER BY source_id", (rs, i) -> sourceMap(rs));
    }

    @Transactional
    public Map<String, Object> createSource(KbSourceRequest req) {
        if (req == null || req.title() == null || req.title().isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "来源名称不能为空");
        }
        String sourceId = req.sourceId() == null || req.sourceId().isBlank()
                ? "SRC-" + System.currentTimeMillis()
                : req.sourceId().trim();
        jdbc.update("INSERT INTO kb_source (source_id, title, issuer, doc_no, version, publish_date, status, note) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                sourceId, req.title().trim(), req.issuer(), req.docNo(), req.version(),
                req.publishDate(), blankTo(req.status(), "active"), req.note());
        return getSource(sourceId);
    }

    @Transactional
    public Map<String, Object> updateSource(String sourceId, KbSourceRequest req) {
        getSource(sourceId);
        if (req == null || req.title() == null || req.title().isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "来源名称不能为空");
        }
        jdbc.update("UPDATE kb_source SET title = ?, issuer = ?, doc_no = ?, version = ?, publish_date = ?, " +
                        "status = ?, note = ?, updated_at = now() WHERE source_id = ?",
                req.title().trim(), req.issuer(), req.docNo(), req.version(), req.publishDate(),
                blankTo(req.status(), "active"), req.note(), sourceId);
        return getSource(sourceId);
    }

    private Map<String, Object> getSource(String sourceId) {
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT source_id, title, issuer, doc_no, version, publish_date, status, note, updated_at " +
                        "FROM kb_source WHERE source_id = ?", (rs, i) -> sourceMap(rs), sourceId);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "来源不存在：" + sourceId);
        }
        return rows.get(0);
    }

    // ── 元数据 ──────────────────────────────────────────────────

    public Map<String, Object> catalogue() {
        List<Map<String, Object>> stages = new ArrayList<>();
        STAGES.forEach((value, label) -> stages.add(new LinkedHashMap<>(Map.of("value", value, "label", label))));
        List<Map<String, Object>> actions = new ArrayList<>();
        ACTIONS.forEach((code, label) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", code);
            item.put("label", label);
            actions.add(item);
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("materials", MATERIALS);
        out.put("stages", stages);
        out.put("actions", actions);
        out.put("sources", listSources());
        return out;
    }

    // ── 内部 ────────────────────────────────────────────────────

    private record Validated(String material, int ageFrom, Integer ageTo, int stage, String actionCode,
                             String actionLabel, String levelHint, Integer windowHours, Integer reviewDays,
                             String ownerRole, Integer costLevel, boolean shutdown, String evidenceTpl,
                             String sourceId, LocalDate effectiveFrom) {
    }

    private Validated validate(KbRuleRequest req) {
        if (req == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请求体不能为空");
        }
        String material = req.material() == null ? "" : req.material().trim();
        if (!MATERIALS.contains(material)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "管材必须是 " + String.join("/", MATERIALS) + " 之一");
        }
        if (req.ageFrom() == null || req.ageFrom() < 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "管龄下界不能为空且不得小于 0");
        }
        if (req.ageTo() != null && req.ageTo() < req.ageFrom()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "管龄上界不能小于下界");
        }
        if (req.stage() == null || !STAGES.containsKey(req.stage())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "阶段必须是 1/2/3");
        }
        String actionCode = req.actionCode() == null ? "" : req.actionCode().trim();
        if (!ACTIONS.containsKey(actionCode)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "动作码不在白名单内：" + actionCode);
        }
        String levelHint = req.levelHint() == null ? null : req.levelHint().trim().toUpperCase(Locale.ROOT);
        if (levelHint != null && !levelHint.isEmpty() && !LEVELS.contains(levelHint)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "优先级必须是 P0/P1/P2/P3");
        }
        if (req.costLevel() != null && (req.costLevel() < 1 || req.costLevel() > 5)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "成本等级必须在 1~5 之间");
        }
        if (req.windowHours() != null && req.windowHours() < 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "处置窗口不能为负数");
        }
        if (req.reviewDays() != null && req.reviewDays() < 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "复查天数不能为负数");
        }
        checkSource(req.sourceId());
        String actionLabel = req.actionLabel() == null || req.actionLabel().isBlank()
                ? ACTIONS.get(actionCode) : req.actionLabel().trim();
        return new Validated(material, req.ageFrom(), req.ageTo(), req.stage(), actionCode, actionLabel,
                levelHint == null || levelHint.isEmpty() ? null : levelHint, req.windowHours(), req.reviewDays(),
                req.ownerRole(), req.costLevel(), Boolean.TRUE.equals(req.shutdown()), req.evidenceTpl(),
                req.sourceId() == null || req.sourceId().isBlank() ? null : req.sourceId().trim(),
                req.effectiveFrom());
    }

    /** 引用完整性：来源必须存在且为 active；为空允许（页面提示「来源待补」）。 */
    private void checkSource(String sourceId) {
        if (sourceId == null || sourceId.isBlank()) {
            return;
        }
        List<String> status = jdbc.queryForList(
                "SELECT status FROM kb_source WHERE source_id = ?", String.class, sourceId.trim());
        if (status.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "引用来源不存在：" + sourceId);
        }
        if (!"active".equals(status.get(0))) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "引用来源已停用：" + sourceId);
        }
    }

    private String nextRuleId(String material) {
        String prefix = "KB-" + materialCode(material) + "-";
        List<String> ids = jdbc.queryForList(
                "SELECT rule_id FROM kb_rule WHERE rule_id LIKE ?", String.class, prefix + "%");
        int max = 0;
        for (String id : ids) {
            try {
                max = Math.max(max, Integer.parseInt(id.substring(id.lastIndexOf('-') + 1)));
            } catch (NumberFormatException ignored) {
                // 非数字后缀，忽略
            }
        }
        return prefix + String.format("%02d", max + 1);
    }

    private static String materialCode(String material) {
        return switch (material) {
            case "灰口铸铁" -> "GCI";
            case "球墨铸铁" -> "DCI";
            case "钢管" -> "ST";
            default -> "PE";
        };
    }

    private static KbRule mapRule(ResultSet rs) throws SQLException {
        int ageTo = rs.getInt("age_to");
        Integer ageToValue = rs.wasNull() ? null : ageTo;
        int window = rs.getInt("window_hours");
        Integer windowValue = rs.wasNull() ? null : window;
        int review = rs.getInt("review_days");
        Integer reviewValue = rs.wasNull() ? null : review;
        int cost = rs.getInt("cost_level");
        Integer costValue = rs.wasNull() ? null : cost;
        Timestamp updated = rs.getTimestamp("updated_at");
        return new KbRule(
                rs.getString("rule_id"), rs.getString("material"), rs.getInt("age_from"), ageToValue,
                rs.getInt("stage"), rs.getString("action_code"), rs.getString("action_label"),
                rs.getString("level_hint"), windowValue, reviewValue, rs.getString("owner_role"), costValue,
                rs.getBoolean("shutdown"), rs.getString("evidence_tpl"), rs.getString("source_id"),
                rs.getString("source_title"), rs.getInt("version"), rs.getString("status"),
                rs.getDate("effective_from") == null ? null : rs.getDate("effective_from").toLocalDate(),
                updated == null ? null : updated.toLocalDateTime());
    }

    private static Map<String, Object> sourceMap(ResultSet rs) throws SQLException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("sourceId", rs.getString("source_id"));
        item.put("title", rs.getString("title"));
        item.put("issuer", rs.getString("issuer"));
        item.put("docNo", rs.getString("doc_no"));
        item.put("version", rs.getString("version"));
        item.put("publishDate", rs.getDate("publish_date") == null ? null : rs.getDate("publish_date").toLocalDate());
        item.put("status", rs.getString("status"));
        item.put("note", rs.getString("note"));
        Timestamp updated = rs.getTimestamp("updated_at");
        item.put("updatedAt", updated == null ? null : updated.toLocalDateTime());
        return item;
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    // ── DTO ─────────────────────────────────────────────────────

    public record KbRuleRequest(String material, Integer ageFrom, Integer ageTo, Integer stage,
                                String actionCode, String actionLabel, String levelHint,
                                Integer windowHours, Integer reviewDays, String ownerRole,
                                Integer costLevel, Boolean shutdown, String evidenceTpl,
                                String sourceId, LocalDate effectiveFrom) {
    }

    public record KbSourceRequest(String sourceId, String title, String issuer, String docNo,
                                  String version, LocalDate publishDate, String status, String note) {
    }
}