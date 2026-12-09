package com.waternet.backend.risk.attributes;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.auth.security.SecurityUtils;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.risk.RiskBulkScoringService;
import com.waternet.backend.risk.attributes.dto.PipeAttrRevisionRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L1 管段属性修订（改进设计 D6 / 路线图 P1-5）。
 *
 * <p>流程：白名单校验 → 原因必填 → 计算字段级 diff → 更新 source_attributes 与镜像列
 * → 调用 {@link RiskBulkScoringService#rescorePipe} 自动重算 → 写 {@code pipe_attr_revision} 审计。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PipeAttributeRevisionService {

    private static final int REASON_MAX_LENGTH = 200;
    private static final int HISTORY_LIMIT = 30;
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final RiskBulkScoringService bulkScoring;

    /** 单管属性表单：当前有效值 + 可修订字段 + 修订历史。 */
    public Map<String, Object> attributes(long pipeId, Integer year) {
        PipeRow row = loadPipe(pipeId);
        int referenceYear = normalizeYear(year);
        Map<String, Object> json = parseJson(row.sourceAttributes());

        List<Map<String, Object>> fields = new ArrayList<>();
        for (PipeAttributeSchema.FieldDef def : PipeAttributeSchema.fields()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("field", def.field());
            item.put("label", def.label());
            item.put("group", def.group());
            item.put("type", def.type());
            item.put("unit", def.unit());
            item.put("min", def.min());
            item.put("max", def.max());
            item.put("value", PipeAttributeSchema.currentValue(def, json, row.installYear()));
            fields.add(item);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pipeId", row.pipeId());
        data.put("pipeNo", row.pipeNo());
        data.put("year", referenceYear);
        data.put("ageNote", "管龄由建成年份动态计算，不单独修订");
        data.put("fields", fields);
        data.put("revisions", history(row.pipeNo()));
        return data;
    }

    /** 提交修订：只改真正变化的字段，全部写审计并触发单管重算。 */
    @Transactional
    public Map<String, Object> revise(long pipeId, PipeAttrRevisionRequest request) {
        if (request == null || request.getChanges() == null || request.getChanges().isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请至少修订一个属性");
        }
        String reason = request.getReason() == null ? "" : request.getReason().trim();
        if (reason.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "修订原因不能为空");
        }
        if (reason.length() > REASON_MAX_LENGTH) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "修订原因不能超过 " + REASON_MAX_LENGTH + " 个字符");
        }

        PipeRow row = loadPipe(pipeId);
        Map<String, Object> json = parseJson(row.sourceAttributes());
        int referenceYear = normalizeYear(request.getYear());

        List<Change> changes = new ArrayList<>();
        for (Map.Entry<String, Object> entry : request.getChanges().entrySet()) {
            String field = entry.getKey();
            PipeAttributeSchema.FieldDef def = PipeAttributeSchema.find(field);
            if (def == null) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "不支持修订的属性：" + field);
            }
            Object newValue = PipeAttributeSchema.normalize(def, entry.getValue());
            Object oldValue = PipeAttributeSchema.currentValue(def, json, row.installYear());
            if (PipeAttributeSchema.sameValue(oldValue, newValue)) {
                continue;
            }
            changes.add(new Change(def, oldValue, newValue));
        }
        if (changes.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "未检测到属性变化");
        }

        // 1) 写回管段档案：JSON 为评分真源，镜像列保证列表/详情展示一致
        StringBuilder sql = new StringBuilder("UPDATE risk_pipe SET source_attributes = ?::jsonb");
        List<Object> args = new ArrayList<>();
        for (Change change : changes) {
            if (change.newValue() == null) {
                json.remove(change.def().sourceKey());
            } else {
                json.put(change.def().sourceKey(), change.newValue());
            }
        }
        args.add(writeJson(json));
        for (Change change : changes) {
            if (change.def().column() != null) {
                sql.append(", ").append(change.def().column()).append(" = ?");
                args.add(change.newValue());
            }
        }
        sql.append(" WHERE pipe_id = ?");
        args.add(pipeId);
        jdbc.update(sql.toString(), args.toArray());

        // 2) 自动重算并回写该年度快照
        Map<String, Object> rescore = bulkScoring.rescorePipe(row.pipeNo(), referenceYear);
        Double scoreAfter = numberOrNull(rescore.get("score"));
        String levelAfter = rescore.get("level") == null ? null : String.valueOf(rescore.get("level"));
        Double scoreBefore = numberOrNull(rescore.get("previous_score"));
        String levelBefore = rescore.get("previous_level") == null ? null : String.valueOf(rescore.get("previous_level"));
        if (scoreBefore == null) {
            scoreBefore = row.ruleScore();
            levelBefore = row.riskLevel();
        }
        if (scoreAfter != null) {
            refreshScoreColumns(row.pipeId(), scoreAfter, levelAfter, rescore.get("components"));
        }

        // 3) 字段级审计
        String operator = currentOperator();
        for (Change change : changes) {
            jdbc.update("INSERT INTO pipe_attr_revision (pipe_id, pipe_no, field, field_label, old_value, new_value, "
                            + "reason, operator, reference_year, score_before, score_after, level_before, level_after) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    row.pipeId(), row.pipeNo(), change.def().field(), change.def().label(),
                    PipeAttributeSchema.display(change.oldValue()), PipeAttributeSchema.display(change.newValue()),
                    reason, operator, referenceYear, scoreBefore, scoreAfter, levelBefore, levelAfter);
        }
        log.info("[risk-attr] {} 修订 {} 项（{}），规则分 {} → {}，操作人 {}",
                row.pipeNo(), changes.size(),
                changes.stream().map(c -> c.def().field()).toList(), scoreBefore, scoreAfter, operator);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pipeId", row.pipeId());
        data.put("pipeNo", row.pipeNo());
        data.put("referenceYear", referenceYear);
        data.put("changed", changes.size());
        data.put("scoreBefore", scoreBefore);
        data.put("scoreAfter", scoreAfter);
        data.put("levelBefore", levelBefore);
        data.put("levelAfter", levelAfter);
        data.put("rescored", Boolean.TRUE.equals(rescore.get("rescored")));
        data.put("rescoreReason", rescore.get("reason"));
        data.put("batchId", rescore.get("batch_id"));
        data.put("revisions", history(row.pipeNo()));
        return data;
    }

    private void refreshScoreColumns(long pipeId, Double score, String level, Object components) {
        jdbc.update("UPDATE risk_pipe SET rule_score = ?, risk_level = ?, base_score = ?, hydraulic_score = ?, "
                        + "maintenance_score = ?, environment_score = ? WHERE pipe_id = ?",
                score, level,
                componentScore(components, "basic"), componentScore(components, "hydraulic"),
                componentScore(components, "operations"), componentScore(components, "environment"),
                pipeId);
    }

    private static Double componentScore(Object components, String key) {
        if (!(components instanceof Map<?, ?> all)) {
            return null;
        }
        if (!(all.get(key) instanceof Map<?, ?> group)) {
            return null;
        }
        return numberOrNull(group.get("score"));
    }

    private List<Map<String, Object>> history(String pipeNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, field, field_label, old_value, new_value, reason, operator, reference_year, "
                        + "score_before, score_after, level_before, level_after, revised_at "
                        + "FROM pipe_attr_revision WHERE pipe_no = ? ORDER BY revised_at DESC, id DESC LIMIT " + HISTORY_LIMIT,
                pipeNo);
        List<Map<String, Object>> result = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>(row);
            Object revisedAt = row.get("revised_at");
            if (revisedAt instanceof Timestamp ts) {
                item.put("revised_at", ts.toLocalDateTime().format(TIME_FORMAT));
            } else {
                item.put("revised_at", revisedAt == null ? null : String.valueOf(revisedAt));
            }
            result.add(item);
        }
        return result;
    }

    private PipeRow loadPipe(long pipeId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pipe_id, pipe_no, install_year, source_attributes::text AS source_attributes, "
                        + "rule_score, risk_level FROM risk_pipe WHERE pipe_id = ? LIMIT 1", pipeId);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "管段不存在：" + pipeId);
        }
        Map<String, Object> row = rows.get(0);
        return new PipeRow(
                ((Number) row.get("pipe_id")).longValue(),
                String.valueOf(row.get("pipe_no")),
                row.get("install_year"),
                row.get("source_attributes") == null ? null : String.valueOf(row.get("source_attributes")),
                numberOrNull(row.get("rule_score")),
                row.get("risk_level") == null ? null : String.valueOf(row.get("risk_level")));
    }

    private Map<String, Object> parseJson(String text) {
        if (text == null || text.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(text, new TypeReference<Map<String, Object>>() {});
            return parsed == null ? new LinkedHashMap<>() : parsed;
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "管段属性数据格式无效，暂不支持修订");
        }
    }

    private String writeJson(Map<String, Object> json) {
        try {
            return objectMapper.writeValueAsString(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("管段属性序列化失败", e);
        }
    }

    private static String currentOperator() {
        String username = SecurityUtils.currentUser().getUsername();
        return username == null || username.isBlank() ? "system" : username;
    }

    private static int normalizeYear(Integer year) {
        int current = Year.now().getValue();
        if (year == null || year < 2000 || year > 2100) {
            return current;
        }
        return year;
    }

    private static Double numberOrNull(Object value) {
        return value instanceof Number number ? number.doubleValue() : null;
    }

    private record PipeRow(long pipeId, String pipeNo, Object installYear, String sourceAttributes,
                           Double ruleScore, String riskLevel) {
    }

    private record Change(PipeAttributeSchema.FieldDef def, Object oldValue, Object newValue) {
    }
}