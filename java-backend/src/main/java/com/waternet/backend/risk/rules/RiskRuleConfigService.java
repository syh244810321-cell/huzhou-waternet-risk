package com.waternet.backend.risk.rules;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.risk.FactorRegistry;
import com.waternet.backend.risk.LevelRules;
import com.waternet.backend.risk.RiskScoringService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.Year;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * L2 规则配置（改进设计 D6 / 路线图 P1-6）。
 *
 * <p>范围：因子权重（满分）与三条等级线入库，版本号单调递增；
 * 发布前可做"变更影响预演"（全量试算，不落库）；任一期版本可回滚，
 * 回滚会生成一个新版本而不是删除历史，保证审计链完整。
 * 单机环境不做双人审批与灰度，只保留 publisher 留痕。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RiskRuleConfigService {

    private static final Map<String, String> DIMENSION_LABELS = Map.of(
            FactorRegistry.BASIC, "基础属性",
            FactorRegistry.HYDRAULIC, "水力工况",
            FactorRegistry.OPERATIONS, "运维历史",
            FactorRegistry.ENVIRONMENT, "环境因素");

    /** 配置页维度展示顺序（四维满分 30/25/25/20）。 */
    private static final List<String> DIMENSION_ORDER = List.of(
            FactorRegistry.BASIC, FactorRegistry.HYDRAULIC,
            FactorRegistry.OPERATIONS, FactorRegistry.ENVIRONMENT);

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final RiskScoringService scoring;

    private volatile RiskRuleConfig current;

    @PostConstruct
    public void init() {
        try {
            if (latestPublished() == null) {
                seedInitialVersion();
            }
            current = loadCurrent();
            log.info("[risk-rules] 当前规则配置版本 v{}（{}）", current.version(), current.status());
        } catch (Exception e) {
            log.warn("[risk-rules] 规则配置表不可用，暂用内置默认权重: {}", e.getMessage());
            current = RiskRuleConfig.defaults();
        }
    }

    public RiskRuleConfig current() {
        RiskRuleConfig config = current;
        if (config == null) {
            config = RiskRuleConfig.defaults();
            current = config;
        }
        return config;
    }

    // ============== 查询 ==============

    /** 当前生效配置 + 因子元数据（展示名/维度/默认满分/计算式），供配置页渲染。 */
    public Map<String, Object> catalogue() {
        RiskRuleConfig config = current();
        List<Map<String, Object>> factors = FactorRegistry.all().stream().map(def -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", def.key());
            item.put("dimension", def.dimension());
            item.put("dimensionLabel", DIMENSION_LABELS.getOrDefault(def.dimension(), def.dimension()));
            item.put("label", def.label());
            item.put("maxScore", round(config.maxScore(def.key())));
            item.put("defaultMaxScore", def.maxScore());
            item.put("missingScore", def.missingScore());
            item.put("formula", def.formula());
            item.put("ruleCode", def.ruleCode());
            item.put("sourceDoc", def.sourceDoc());
            return item;
        }).toList();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("current", config);
        data.put("factors", factors);
        data.put("dimensions", DIMENSION_ORDER.stream().map(key -> Map.of(
                "key", key,
                "label", DIMENSION_LABELS.getOrDefault(key, key),
                "maxScore", round(config.dimensionMax(key))
        )).toList());
        data.put("totalMax", round(config.totalMax()));
        return data;
    }

    public List<Map<String, Object>> versions() {
        return jdbc.queryForList(
                "SELECT id, version, status, note, publisher, published_at, created_at "
                        + "FROM risk_rule_config ORDER BY version DESC");
    }

    public Map<String, Object> detail(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, version, status, note, publisher, published_at, config::text AS config "
                        + "FROM risk_rule_config WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "规则配置版本不存在");
        }
        Map<String, Object> row = rows.get(0);
        Map<String, Object> data = new LinkedHashMap<>(row);
        data.remove("config");
        data.put("config", parse(row));
        return data;
    }

    // ============== 预演 / 发布 / 回滚 ==============

    /**
     * 变更影响预演：用候选配置对全量管段试算，与当前生效快照逐条比对，不写库。
     */
    public Map<String, Object> preview(RuleConfigRequest request, Integer yearParam) {
        RiskRuleConfig candidate = validate(request);
        int year = yearParam == null || yearParam <= 0 ? Year.now().getValue() : yearParam;
        RiskRuleConfig before = current();

        String batchId = jdbc.query("SELECT batch_id FROM risk_snapshot WHERE year = ? "
                        + "ORDER BY scored_at DESC LIMIT 1",
                rs -> rs.next() ? rs.getString(1) : null, year);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        if (batchId != null) {
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT pipe_no, score, level FROM risk_snapshot WHERE batch_id = ?", batchId)) {
                snapshot.put(String.valueOf(row.get("pipe_no")), row);
            }
        }

        Map<String, Integer> recent = recentRepairs(90);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pipe_no, road, install_year, source_attributes::text AS source_attributes FROM risk_pipe");

        int changed = 0, upgraded = 0, downgraded = 0, levelChanged = 0, scored = 0;
        double deltaSum = 0;
        Map<String, Integer> beforeDist = zeroDistribution();
        Map<String, Integer> afterDist = zeroDistribution();
        List<Map<String, Object>> samples = new ArrayList<>();

        for (Map<String, Object> row : rows) {
            String pipeNo = String.valueOf(row.get("pipe_no"));
            try {
                Map<String, Object> values = readValues(row);
                int repairs = recent.getOrDefault(pipeNo, 0);
                Map<String, Object> after = scoring.calculate(values, year, repairs, candidate);
                Map<String, Object> beforeRow = (Map<String, Object>) snapshot.get(pipeNo);
                double beforeScore;
                String beforeLevel;
                if (beforeRow != null) {
                    beforeScore = ((Number) beforeRow.get("score")).doubleValue();
                    beforeLevel = String.valueOf(beforeRow.get("level"));
                } else {
                    Map<String, Object> beforeResult = scoring.calculate(values, year, repairs, before);
                    beforeScore = ((Number) beforeResult.get("totalScore")).doubleValue();
                    beforeLevel = String.valueOf(beforeResult.get("level"));
                }
                double afterScore = ((Number) after.get("totalScore")).doubleValue();
                String afterLevel = String.valueOf(after.get("level"));
                beforeDist.merge(beforeLevel, 1, Integer::sum);
                afterDist.merge(afterLevel, 1, Integer::sum);
                double delta = round(afterScore - beforeScore);
                deltaSum += delta;
                scored++;
                if (Math.abs(delta) >= 0.01) {
                    changed++;
                }
                int rankChange = levelRank(afterLevel) - levelRank(beforeLevel);
                if (rankChange < 0) {
                    upgraded++;
                } else if (rankChange > 0) {
                    downgraded++;
                }
                if (!beforeLevel.equals(afterLevel)) {
                    levelChanged++;
                }
                Map<String, Object> sample = new LinkedHashMap<>();
                sample.put("pipeNo", pipeNo);
                sample.put("road", row.get("road"));
                sample.put("beforeScore", round(beforeScore));
                sample.put("afterScore", round(afterScore));
                sample.put("delta", delta);
                sample.put("beforeLevel", beforeLevel);
                sample.put("afterLevel", afterLevel);
                samples.add(sample);
            } catch (Exception e) {
                log.warn("[risk-rules] 预演跳过管段 {}: {}", pipeNo, e.getMessage());
            }
        }
        samples.sort(Comparator.comparingDouble(
                (Map<String, Object> s) -> Math.abs(((Number) s.get("delta")).doubleValue())).reversed());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("year", year);
        data.put("version", "当前 v" + before.version() + " → 候选");
        data.put("scored", scored);
        data.put("changed", changed);
        data.put("upgraded", upgraded);
        data.put("downgraded", downgraded);
        data.put("levelChanged", levelChanged);
        data.put("avgDelta", scored == 0 ? 0 : round(deltaSum / scored));
        data.put("beforeDistribution", beforeDist);
        data.put("afterDistribution", afterDist);
        data.put("samples", samples.stream().limit(10).toList());
        return data;
    }

    /** 发布新版本：校验 → 归档旧版本 → 写入新版本（版本号 = max + 1）。 */
    public synchronized RiskRuleConfig publish(RuleConfigRequest request, String publisher) {
        RiskRuleConfig candidate = validate(request);
        int next = nextVersion();
        jdbc.update("UPDATE risk_rule_config SET status = 'archived' WHERE status = 'published'");
        String note = request.note() == null || request.note().isBlank()
                ? "发布 v" + next : request.note().trim();
        jdbc.update("INSERT INTO risk_rule_config (version, config, status, note, publisher, published_at) "
                        + "VALUES (?, ?::jsonb, 'published', ?, ?, now())",
                next, toJson(candidate), note, publisher);
        current = loadCurrent();
        log.info("[risk-rules] 发布 v{} by {}：{}", next, publisher, note);
        return current;
    }

    /** 回滚：复制历史版本的配置生成新版本（不删历史，保证审计链）。 */
    public synchronized RiskRuleConfig rollback(long id, String publisher) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT version FROM risk_rule_config WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "规则配置版本不存在");
        }
        int sourceVersion = ((Number) rows.get(0).get("version")).intValue();
        int next = nextVersion();
        jdbc.update("UPDATE risk_rule_config SET status = 'archived' WHERE status = 'published'");
        int inserted = jdbc.update("INSERT INTO risk_rule_config "
                        + "(version, config, status, note, publisher, published_at) "
                        + "SELECT ?, config, 'published', ?, ?, now() FROM risk_rule_config WHERE id = ?",
                next, "回滚自 v" + sourceVersion, publisher, id);
        if (inserted == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "规则配置版本不存在");
        }
        current = loadCurrent();
        log.info("[risk-rules] 回滚到 v{}，生成新版本 v{} by {}", sourceVersion, next, publisher);
        return current;
    }

    // ============== 校验 ==============

    /**
     * 校验并归一化候选配置。权重合计必须 = 100（评分是对外 0–100 口径），
     * 等级线必须满足 0 &lt; 中 &lt; 较高 &lt; 高 ≤ 100。
     */
    public RiskRuleConfig validate(RuleConfigRequest request) {
        if (request == null || request.factors() == null || request.factors().isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "因子权重不能为空");
        }
        Map<String, Double> maxScores = new LinkedHashMap<>();
        Set<String> known = FactorRegistry.all().stream().map(FactorRegistry.FactorDefinition::key)
                .collect(Collectors.toSet());
        for (FactorWeight item : request.factors()) {
            if (item == null || item.key() == null || item.key().isBlank()) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "因子 key 不能为空");
            }
            String key = item.key().trim();
            FactorRegistry.FactorDefinition def = FactorRegistry.find(key)
                    .orElseThrow(() -> new BusinessException(ErrorCode.BAD_REQUEST, "未知因子：" + key));
            if (maxScores.containsKey(key)) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "因子重复配置：" + def.label());
            }
            double value = item.maxScore() == null ? def.maxScore() : item.maxScore();
            if (value < 0 || value > 100) {
                throw new BusinessException(ErrorCode.BAD_REQUEST,
                        "因子「" + def.label() + "」满分需在 0~100 之间");
            }
            maxScores.put(key, round(value));
        }
        List<String> missing = known.stream().filter(key -> !maxScores.containsKey(key)).toList();
        if (!missing.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "缺少因子配置：" + missing.stream().map(key -> FactorRegistry.get(key).label())
                            .collect(Collectors.joining("、")));
        }
        double total = maxScores.values().stream().mapToDouble(Double::doubleValue).sum();
        if (Math.abs(total - 100) > 0.001) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "因子满分合计必须为 100（当前 " + round(total) + "）");
        }

        RuleLevels levels = request.levels() == null ? new RuleLevels(null, null, null) : request.levels();
        double high = levels.high() == null ? LevelRules.HIGH_THRESHOLD : levels.high();
        double mediumHigh = levels.mediumHigh() == null ? LevelRules.MEDIUM_HIGH_THRESHOLD : levels.mediumHigh();
        double medium = levels.medium() == null ? LevelRules.MEDIUM_THRESHOLD : levels.medium();
        if (!(medium > 0 && medium < mediumHigh && mediumHigh < high && high <= 100)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "等级线需满足：0 < 中风险 < 较高风险 < 高风险 ≤ 100");
        }
        return new RiskRuleConfig(null, 0, "draft",
                request.note() == null ? null : request.note().trim(), null, null,
                maxScores, round(high), round(mediumHigh), round(medium));
    }

    // ============== 内部 ==============

    private void seedInitialVersion() {
        RiskRuleConfig defaults = RiskRuleConfig.defaults();
        jdbc.update("INSERT INTO risk_rule_config (version, config, status, note, publisher, published_at) "
                        + "VALUES (1, ?::jsonb, 'published', '初始版本（内置默认权重）', 'system', now())",
                toJson(defaults));
        log.info("[risk-rules] 已写入初始规则配置 v1");
    }

    private int nextVersion() {
        Integer next = jdbc.queryForObject(
                "SELECT COALESCE(max(version), 0) + 1 FROM risk_rule_config", Integer.class);
        return next == null ? 1 : next;
    }

    private Map<String, Object> latestPublished() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, version, status, note, publisher, published_at, config::text AS config "
                        + "FROM risk_rule_config WHERE status = 'published' ORDER BY version DESC LIMIT 1");
        return rows.isEmpty() ? null : rows.get(0);
    }

    private RiskRuleConfig loadCurrent() {
        Map<String, Object> row = latestPublished();
        if (row == null) {
            return RiskRuleConfig.defaults();
        }
        try {
            return parse(row);
        } catch (Exception e) {
            log.error("[risk-rules] 解析生效配置失败，回退内置默认权重: {}", e.getMessage());
            return RiskRuleConfig.defaults();
        }
    }

    @SuppressWarnings("unchecked")
    private RiskRuleConfig parse(Map<String, Object> row) {
        try {
            Map<String, Object> config = objectMapper.readValue(
                    String.valueOf(row.get("config")), new TypeReference<>() {
                    });
            Map<String, Double> maxScores = new LinkedHashMap<>();
            Object factors = config.get("factors");
            if (factors instanceof List<?> list) {
                for (Object item : list) {
                    Map<String, Object> factor = (Map<String, Object>) item;
                    maxScores.put(String.valueOf(factor.get("key")),
                            ((Number) factor.get("maxScore")).doubleValue());
                }
            }
            Map<String, Object> levels = (Map<String, Object>) config.get("levels");
            double high = numberOrDefault(levels, "high", LevelRules.HIGH_THRESHOLD);
            double mediumHigh = numberOrDefault(levels, "mediumHigh", LevelRules.MEDIUM_HIGH_THRESHOLD);
            double medium = numberOrDefault(levels, "medium", LevelRules.MEDIUM_THRESHOLD);
            Object publishedAt = row.get("published_at");
            LocalDateTime time = publishedAt instanceof java.sql.Timestamp ts
                    ? ts.toLocalDateTime() : (LocalDateTime) publishedAt;
            return new RiskRuleConfig(
                    ((Number) row.get("id")).longValue(),
                    ((Number) row.get("version")).intValue(),
                    String.valueOf(row.get("status")),
                    row.get("note") == null ? null : String.valueOf(row.get("note")),
                    row.get("publisher") == null ? null : String.valueOf(row.get("publisher")),
                    time, maxScores, high, mediumHigh, medium);
        } catch (Exception e) {
            throw new IllegalStateException("规则配置 JSON 解析失败", e);
        }
    }

    private static double numberOrDefault(Map<String, Object> map, String key, double fallback) {
        if (map == null) {
            return fallback;
        }
        Object value = map.get(key);
        return value instanceof Number number ? number.doubleValue() : fallback;
    }

    private String toJson(RiskRuleConfig config) {
        try {
            return objectMapper.writeValueAsString(config.toJsonMap());
        } catch (Exception e) {
            throw new IllegalStateException("规则配置序列化失败", e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readValues(Map<String, Object> row) throws Exception {
        Map<String, Object> values = objectMapper.readValue(
                String.valueOf(row.get("source_attributes")), new TypeReference<>() {
                });
        Object installYear = row.get("install_year");
        if (installYear != null) {
            values.put("installYear", installYear);
        }
        return values;
    }

    private Map<String, Integer> recentRepairs(int days) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        jdbc.query("SELECT pipe_no, count(*) AS cnt FROM repair_order "
                        + "WHERE is_delete = FALSE AND order_status = 2 AND pipe_no IS NOT NULL "
                        + "AND finish_time IS NOT NULL AND finish_time >= now() - make_interval(days => ?) "
                        + "GROUP BY pipe_no",
                rs -> {
                    counts.put(rs.getString("pipe_no"), rs.getInt("cnt"));
                }, days);
        return counts;
    }

    private static Map<String, Integer> zeroDistribution() {
        Map<String, Integer> dist = new LinkedHashMap<>();
        for (String level : List.of(LevelRules.HIGH, LevelRules.MEDIUM_HIGH, LevelRules.MEDIUM, LevelRules.LOW)) {
            dist.put(level, 0);
        }
        return dist;
    }

    private static int levelRank(String level) {
        return switch (level) {
            case LevelRules.HIGH -> 0;
            case LevelRules.MEDIUM_HIGH -> 1;
            case LevelRules.MEDIUM -> 2;
            default -> 3;
        };
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    // ============== 请求体 ==============

    public record RuleConfigRequest(List<FactorWeight> factors, RuleLevels levels, String note) {
    }

    public record FactorWeight(String key, Double maxScore) {
    }

    public record RuleLevels(Double high, Double mediumHigh, Double medium) {
    }
}