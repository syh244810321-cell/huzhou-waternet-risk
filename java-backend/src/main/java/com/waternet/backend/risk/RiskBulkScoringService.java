package com.waternet.backend.risk;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.risk.disposition.RiskDispositionService;
import com.waternet.backend.risk.rules.RiskRuleConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;

import java.time.LocalDateTime;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 整表批量评分 + 排查优先级（改进设计 D2 / P0-2 / P0-8）。
 *
 * <p>数据流：
 * <ol>
 *   <li>从 {@code risk_pipe} 读取源属性，逐条调用 {@link RiskScoringService}；</li>
 *   <li>把结果连同 {@code risk_prediction} 的模型排序分（未校准）写入 {@code risk_snapshot}（一个年度保留一个批次）；</li>
 *   <li>{@code /api/risk/summary} 与 {@code /api/risk/overview/*} 统一读同一批快照，等级分布不再两套口径；</li>
 *   <li>排序键：{@code prob DESC NULLS LAST, score DESC, pipe_no}，无概率时返回 {@code rule_fallback}。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RiskBulkScoringService {

    private final JdbcTemplate jdbc;
    private final RiskScoringService scoring;
    private final ObjectMapper objectMapper;
    private final RiskDispositionService disposition;
    private final RiskRuleConfigService ruleConfig;

    /** 等级顺序（前端展示一致）。 */
    public static final List<String> LEVEL_ORDER = List.of("高风险", "较高风险", "中风险", "低风险");

    private static final DateTimeFormatter BATCH_TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    public record CalcOutcome(List<Map<String, Object>> items, int scored, int failed, long elapsedMs) {
    }

    // ============== 整表评分 ==============

    public CalcOutcome calcAllPipes() {
        return calcAllPipes(currentYear());
    }

    /**
     * 按指定基准年整表评分：比赛用 2025 年数据检测时，管龄/改造年份折算都以 2025 为基准。
     */
    public CalcOutcome calcAllPipes(int referenceYear) {return calcAllPipes(referenceYear,ruleConfig.current());}
    private CalcOutcome calcAllPipes(int referenceYear,com.waternet.backend.risk.rules.RiskRuleConfig config) {
        long start = System.currentTimeMillis();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pipe_id, pipe_no, road, install_year, source_attributes::text AS source_attributes FROM risk_pipe");
        Map<String, Integer> recentRepairs = recentRepairCounts(90);
        int scored = 0;
        int failed = 0;
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            try {
                Map<String, Object> values = readValues(row);
                String pipeNo = String.valueOf(row.get("pipe_no"));
                int recentRepairsCount = recentRepairs.getOrDefault(pipeNo, 0);
                values.put("recentRepairs90d", recentRepairsCount);
                Map<String, Object> result = scoring.calculate(values, referenceYear, recentRepairsCount, config);
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("pipe_id", row.get("pipe_id"));
                entry.put("pipe_no", row.get("pipe_no"));
                entry.put("road", row.get("road"));
                entry.put("total", ((Number) result.get("totalScore")).doubleValue());
                entry.put("level", String.valueOf(result.get("level")));
                entry.put("components", result.get("components"));
                out.add(entry);
                scored++;
            } catch (Exception e) {
                failed++;
                log.warn("[risk-bulk] pipe {} 评分失败: {}", row.get("pipe_id"), e.getMessage());
            }
        }
        long elapsed = System.currentTimeMillis() - start;
        log.info("[risk-bulk] 全量评分完成: 成功 {} 条, 失败 {} 条, 耗时 {} ms", scored, failed, elapsed);
        return new CalcOutcome(out, scored, failed, elapsed);
    }

    private Map<String, Object> readValues(Map<String, Object> row) {
        String json = String.valueOf(row.get("source_attributes"));
        try {
            Map<String, Object> values = objectMapper.readValue(json, new TypeReference<>() {
            });
            Object installYear = row.get("install_year");
            if (installYear != null) {
                values.put("installYear", installYear);
            }
            return values;
        } catch (Exception e) {
            throw new IllegalArgumentException("管段属性数据格式无效", e);
        }
    }

    // ============== 工单闭环回灌（P1-4） ==============

    /** 近 N 天已完工工单按管段计数，供整表评分与单管重算共用。 */
    private Map<String, Integer> recentRepairCounts(int days) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        jdbc.query("SELECT pipe_no, count(*) AS cnt FROM repair_order "
                        + "WHERE is_delete = FALSE AND order_status = 2 AND (order_type IS NULL OR order_type <> 'planned') AND pipe_no IS NOT NULL AND finish_time IS NOT NULL "
                        + "AND finish_time >= now() - make_interval(days => ?) GROUP BY pipe_no",
                rs -> {
                    counts.put(rs.getString("pipe_no"), rs.getInt("cnt"));
                }, days);
        return counts;
    }

    public int recentRepairCount(String pipeNo, int days) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM repair_order WHERE is_delete = FALSE AND order_status = 2 AND (order_type IS NULL OR order_type <> 'planned') "
                        + "AND pipe_no = ? AND finish_time IS NOT NULL "
                        + "AND finish_time >= now() - make_interval(days => ?)",
                Integer.class, pipeNo, days);
        return count == null ? 0 : count;
    }

    /**
     * 工单完工后的单管重算：把近 90 天维修次数计入历史事故因子，
     * 并回写该年度最新快照的分数与等级；存在快照时同步重排名次。
     */
    public Map<String, Object> rescorePipe(String pipeNo, int year) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pipe_no", pipeNo);
        data.put("reference_year", year);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pipe_id, pipe_no, road, install_year, source_attributes::text AS source_attributes "
                        + "FROM risk_pipe WHERE pipe_no = ? LIMIT 1", pipeNo);
        if (rows.isEmpty()) {
            data.put("rescored", false);
            data.put("reason", "管段不存在：" + pipeNo);
            return data;
        }

        int recentRepairs = recentRepairCount(pipeNo, 90);
        Map<String, Object> values = readValues(rows.get(0));
        values.put("recentRepairs90d", recentRepairs);
        Map<String, Object> result = scoring.calculate(values, year, recentRepairs, ruleConfig.current());
        double score = ((Number) result.get("totalScore")).doubleValue();
        String level = String.valueOf(result.get("level"));
        data.put("score", round2(score));
        data.put("level", level);
        data.put("components", result.get("components"));
        data.put("recent_repairs_90d", recentRepairs);

        String batchId = jdbc.query(
                "SELECT batch_id FROM risk_snapshot WHERE year = ? ORDER BY scored_at DESC LIMIT 1",
                rs -> rs.next() ? rs.getString(1) : null, year);
        data.put("batch_id", batchId);
        if (batchId == null) {
            data.put("rescored", false);
            data.put("reason", "该年度尚无快照，仅完成单管试算");
            return data;
        }

        List<Map<String, Object>> previous = jdbc.queryForList(
                "SELECT score, level FROM risk_snapshot WHERE batch_id = ? AND pipe_no = ? LIMIT 1", batchId, pipeNo);
        if (previous.isEmpty()) {
            data.put("rescored", false);
            data.put("reason", "该管段不在当前快照批次内");
            return data;
        }
        data.put("previous_score", ((Number) previous.get(0).get("score")).doubleValue());
        data.put("previous_level", String.valueOf(previous.get(0).get("level")));

        // Published assessment batches stay reproducible; attribute edits/completions are trials until republished.
        data.put("rescored", false);
        data.put("reason", "已完成当前规则试算；原评估批次保留，请发布新评估后使用更新结果");
        return data;
    }

    /** 单管重算后按同一排序键重排名次，避免快照内名次与排序不一致。 */
    private void renumber(String batchId) {
        jdbc.update("WITH ordered AS ("
                        + "SELECT pipe_no, row_number() OVER (ORDER BY prob DESC NULLS LAST, score DESC, pipe_no) AS rn "
                        + "FROM risk_snapshot WHERE batch_id = ?) "
                        + "UPDATE risk_snapshot s SET rank_no = o.rn, "
                        + "rank_delta = CASE WHEN s.prev_rank IS NULL THEN NULL ELSE s.prev_rank - o.rn END "
                        + "FROM ordered o WHERE s.batch_id = ? AND s.pipe_no = o.pipe_no",
                batchId, batchId);
        jdbc.update("UPDATE risk_rank_snapshot r SET rank_no = s.rank_no, score = s.score "
                        + "FROM risk_snapshot s WHERE s.batch_id = ? AND r.batch_id = s.batch_id "
                        + "AND r.pipe_no = s.pipe_no",
                batchId);
    }

    public int recentRepairCountAt(String pipeNo,int days,java.time.LocalDateTime asOf){
        Integer count=jdbc.queryForObject("SELECT count(*) FROM repair_order WHERE is_delete=FALSE AND order_status=2 AND (order_type IS NULL OR order_type<>'planned') AND pipe_no=? AND finish_time>=?::timestamp-make_interval(days=>?) AND finish_time<=?::timestamp",Integer.class,pipeNo,asOf,days,asOf);
        return count==null?0:count;
    }

    // ============== 快照 ==============

    /**
     * 全量重算并写入快照。P0-7 的成败统计在这里返回，P0-8 的双接口同源也由这里保证。
     */
    @Transactional
    public synchronized Map<String, Object> refresh(int year) {return refreshWithPredictions(year,loadProbabilities(year),ruleConfig.current());}
    @Transactional
    public synchronized Map<String,Object> refreshWithPredictions(int year,Map<String,Double> probs,com.waternet.backend.risk.rules.RiskRuleConfig config) {
        CalcOutcome outcome=calcAllPipes(year,config);
        String sortSource = probs.isEmpty() ? "rule_fallback" : "model";
        String batchId = "snap-" + year + "-" + LocalDateTime.now().format(BATCH_TIME) + "-" + UUID.randomUUID().toString().substring(0, 8);

        List<Map<String, Object>> sorted = new ArrayList<>(outcome.items());
        sorted.sort(Comparator
                .comparingDouble((Map<String, Object> item) -> {
                    Double prob = probs.get(String.valueOf(item.get("pipe_no")));
                    return prob == null ? -1.0 : prob;
                }).reversed()
                .thenComparing(Comparator.comparingDouble(
                        (Map<String, Object> item) -> ((Number) item.get("total")).doubleValue()).reversed())
                .thenComparing(item -> String.valueOf(item.get("pipe_no"))));

        // P2-2 相对排名：重建前先留上一批次名次，用于算 rank_delta（正数=较上期上升）
        Map<String, Integer> prevRanks = previousRanks(year);
        String prevBatchId = jdbc.query(
                "SELECT batch_id FROM risk_snapshot WHERE year = ? ORDER BY scored_at DESC LIMIT 1",
                rs -> rs.next() ? rs.getString(1) : null, year);

        // Preserve prior batches for evidence and comparisons; new batch is committed atomically.

        List<Object[]> args = new ArrayList<>(sorted.size());
        List<Object[]> rankArgs = new ArrayList<>(sorted.size());
        int rank = 1;
        for (Map<String, Object> item : sorted) {
            String pipeNo = String.valueOf(item.get("pipe_no"));
            Integer prevRank = prevRanks.get(pipeNo);
            Integer rankDelta = prevRank == null ? null : prevRank - rank;
            args.add(new Object[]{
                    batchId, pipeNo, item.get("pipe_id"), item.get("road"), year,
                    item.get("total"), item.get("level"),
                    probs.get(pipeNo), sortSource, rank, prevRank, rankDelta
            });
            rankArgs.add(new Object[]{
                    batchId, pipeNo, year, rank, item.get("total"), probs.get(pipeNo)
            });
            rank++;
        }
        for (int from = 0; from < args.size(); from += 1000) {
            int to = Math.min(from + 1000, args.size());
            jdbc.batchUpdate(
                    "INSERT INTO risk_snapshot (batch_id, pipe_no, pipe_id, road, year, score, level, prob, sort_source, " +
                            "rank_no, prev_rank, rank_delta) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    args.subList(from, to));
            jdbc.batchUpdate(
                    "INSERT INTO risk_rank_snapshot (batch_id, pipe_no, year, rank_no, score, prob) " +
                            "VALUES (?, ?, ?, ?, ?, ?)", rankArgs.subList(from, to));
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("year", year);
        data.put("score_kind", "rank_score");
        data.put("probability_calibrated", false);
        data.put("batch_id", batchId);
        data.put("scored", outcome.scored());
        data.put("failed", outcome.failed());
        data.put("elapsed_ms", outcome.elapsedMs());
        data.put("sort_source", sortSource);
        data.put("with_prob", probs.size());
        data.put("count", sorted.size());
        log.info("[risk-bulk] 快照 {} 完成: {}, {} 条, 概率 {} 条, 耗时 {} ms",
                batchId, sortSource, sorted.size(), probs.size(), outcome.elapsedMs());
        data.put("prev_batch_id", prevBatchId);
        return data;
    }

    /** 上一批次的名次表（同一目标年），用于相对排名 P2-2。 */
    private Map<String, Integer> previousRanks(int year) {
        Map<String, Integer> ranks = new LinkedHashMap<>();
        try {
            jdbc.query("SELECT pipe_no, rank_no FROM risk_snapshot WHERE batch_id = ("
                            + "SELECT batch_id FROM risk_snapshot WHERE year = ? ORDER BY scored_at DESC LIMIT 1)",
                    rs -> {
                        ranks.put(rs.getString("pipe_no"), rs.getInt("rank_no"));
                    }, year);
        } catch (Exception e) {
            log.warn("[risk-bulk] 读取上期名次失败，rank_delta 置空: {}", e.getMessage());
        }
        return ranks;
    }

    private Map<String, Double> loadProbabilities(int year) {
        Map<String, Double> probs = new LinkedHashMap<>();
        try {
            jdbc.query(
                    "SELECT pipe_no, prob FROM risk_prediction WHERE year = ? " +
                            "AND batch_id = (SELECT batch_id FROM risk_prediction WHERE year = ? " +
                            "ORDER BY scored_at DESC LIMIT 1)",
                    rs -> {
                        probs.put(rs.getString("pipe_no"), rs.getDouble("prob"));
                    }, (short) year, (short) year);
        } catch (Exception e) {
            log.warn("[risk-bulk] 读取 risk_prediction 失败，按规则分兜底: {}", e.getMessage());
        }
        return probs;
    }

    private String ensureSnapshot(int year) {
        String batchId = jdbc.query(
                "SELECT batch_id FROM risk_snapshot WHERE year = ? ORDER BY scored_at DESC LIMIT 1",
                rs -> rs.next() ? rs.getString(1) : null, year);
        if (batchId == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "该年度尚无评估快照，请由规则管理员执行全量重算；查看数据不会自动写库");
        }
        return batchId;
    }

    // ============== 总览 ==============

    public Map<String, Object> summary(int year) {
        String batchId = ensureSnapshot(year);
        Map<String, Integer> byLevel = new LinkedHashMap<>();
        for (String lv : LEVEL_ORDER) byLevel.put(lv, 0);
        jdbc.query("SELECT level, count(*) AS count FROM risk_snapshot WHERE batch_id = ? GROUP BY level",
                rs -> {
                    byLevel.put(rs.getString("level"), rs.getInt("count"));
                }, batchId);

        Map<String, Object> counts = jdbc.queryForMap(
                "SELECT count(*) AS total, count(prob) AS with_prob, count(rank_delta) AS compared, "
                        + "count(*) FILTER (WHERE rank_delta > 0) AS moved_up, "
                        + "count(*) FILTER (WHERE rank_delta < 0) AS moved_down "
                        + "FROM risk_snapshot WHERE batch_id = ?", batchId);
        int total = ((Number) counts.get("total")).intValue();
        int withProb = ((Number) counts.get("with_prob")).intValue();
        int hi = byLevel.getOrDefault(LevelRules.HIGH, 0);
        int midHi = byLevel.getOrDefault(LevelRules.MEDIUM_HIGH, 0);
        double highRatio = total == 0 ? 0.0 : (double) (hi + midHi) / total;

        String urgent;
        String resource;
        if (hi > 0) {
            urgent = hi + " 根高风险管段需在 48 小时内派单";
            resource = "建议立即调配 ≥ " + hi + " 高级维修员 +1 名现场监督";
        } else if (midHi > 0) {
            urgent = midHi + " 根较高风险管段需本周派单";
            resource = "建议本周调配 ≥ " + midHi + " 名中级维修员";
        } else {
            urgent = "无高/较高风险管段，按计划检修即可";
            resource = "维持现有人力配置";
        }

        String strategy;
        if (highRatio >= 0.3) strategy = "项目整体风险偏高：建议启动专项排查 + 阶段性大修预算评审";
        else if (highRatio >= 0.1) strategy = "风险可控：按高/较高优先级分批派单，月度复盘";
        else strategy = "风险整体可控：维持现有巡检 + 例行检修";

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("year", year);
        data.put("score_kind", "rank_score");
        data.put("probability_calibrated", false);
        data.put("batch_id", batchId);
        data.put("total", total);
        data.put("pipes_count", total);
        data.put("by_level", byLevel);
        data.put("urgent_action", urgent);
        data.put("resource_plan", resource);
        data.put("strategy", strategy);
        data.put("high_ratio", Math.round(highRatio * 100.0) / 100.0);
        data.put("sort_source", withProb > 0 ? "model" : "rule_fallback");
        data.put("with_prob", withProb);

        // P2-2 相对排名摘要：与上一批次比，上升/下降各多少，以及上升最快的 5 条
        Map<String, Object> rankChange = new LinkedHashMap<>();
        rankChange.put("compared", ((Number) counts.get("compared")).intValue());
        rankChange.put("moved_up", ((Number) counts.get("moved_up")).intValue());
        rankChange.put("moved_down", ((Number) counts.get("moved_down")).intValue());
        data.put("rank_change", rankChange);
        data.put("rank_movers", jdbc.queryForList(
                "SELECT pipe_no, road, rank_no, prev_rank, rank_delta FROM risk_snapshot "
                        + "WHERE batch_id = ? AND rank_delta IS NOT NULL ORDER BY rank_delta DESC, pipe_no LIMIT 5",
                batchId));

        List<Map<String, Object>> levelsList = new ArrayList<>();
        for (String lv : LEVEL_ORDER) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("level", lv);
            e.put("count", byLevel.getOrDefault(lv, 0));
            e.put("levelColor", LevelRules.colorOf(lv));
            levelsList.add(e);
        }
        data.put("levels", levelsList);
        return data;
    }

    // ============== 排查优先级（真分页） ==============

    public Map<String, Object> page(int year, int page, int size, String level, String keyword, String sort) {
        String batchId = ensureSnapshot(year);
        page = Math.max(1, page);
        size = Math.max(1, Math.min(200, size));
        String q = keyword == null ? "" : keyword.trim();
        if (q.length() > 80) q = q.substring(0, 80);
        String lv = level == null ? "" : level.trim();
        boolean byScore = "score".equalsIgnoreCase(sort);

        Object[] params = {batchId, lv, lv, q, "%" + q + "%", "%" + q + "%"};
        String where = " WHERE batch_id = ? AND (? = '' OR level = ?) " +
                "AND (? = '' OR pipe_no ILIKE ? OR road ILIKE ?)";
        Integer total = jdbc.queryForObject(
                "SELECT count(*) FROM risk_snapshot" + where, Integer.class, params);

        String order = byScore
                ? " ORDER BY score DESC, pipe_no"
                : " ORDER BY prob DESC NULLS LAST, score DESC, pipe_no";
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pipe_id, pipe_no, road, score, level, prob, sort_source, rank_no, prev_rank, rank_delta " +
                        "FROM risk_snapshot" + where + order + " LIMIT ? OFFSET ?",
                batchId, lv, lv, q, "%" + q + "%", "%" + q + "%", size, (page - 1) * size);

        String sortSource = rows.isEmpty() ? (byScore ? "rule_fallback" : "rule_fallback")
                : String.valueOf(rows.get(0).get("sort_source"));
        List<Map<String, Object>> items = rows.stream().map(RiskBulkScoringService::toItem).toList();

        // 拼当前处置态（P1-3 台账），便于列表直接展示状态与超期
        Map<String, Map<String, Object>> dispositions = disposition.latestByPipeNos(
                items.stream().map(item -> String.valueOf(item.get("BH"))).toList());
        items.forEach(item -> item.put("disposition", dispositions.get(String.valueOf(item.get("BH")))));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("year", year);
        data.put("score_kind", "rank_score");
        data.put("probability_calibrated", false);
        data.put("batch_id", batchId);
        data.put("count", total == null ? 0 : total);
        data.put("page", page);
        data.put("size", size);
        data.put("items", items);
        data.put("sort_source", sortSource);
        return data;
    }

    /** 导出用：不分页，排序与页面一致。 */
    public List<Map<String, Object>> exportRows(int year, String level, String keyword, String sort) {
        String batchId = ensureSnapshot(year);
        String q = keyword == null ? "" : keyword.trim();
        String lv = level == null ? "" : level.trim();
        String order = "score".equalsIgnoreCase(sort)
                ? " ORDER BY score DESC, pipe_no"
                : " ORDER BY prob DESC NULLS LAST, score DESC, pipe_no";
        String where = " WHERE batch_id = ? AND (? = '' OR level = ?) " +
                "AND (? = '' OR pipe_no ILIKE ? OR road ILIKE ?)";
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pipe_id, pipe_no, road, score, level, prob, sort_source, rank_no, prev_rank, rank_delta " +
                        "FROM risk_snapshot" + where + order,
                batchId, lv, lv, q, "%" + q + "%", "%" + q + "%");
        return rows.stream().map(RiskBulkScoringService::toItem).toList();
    }

    private static Map<String, Object> toItem(Map<String, Object> row) {
        double score = ((Number) row.get("score")).doubleValue();
        String level = String.valueOf(row.get("level"));
        Object prob = row.get("prob");
        String sortSource = String.valueOf(row.get("sort_source"));
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("ID", row.get("pipe_id"));
        item.put("BH", row.get("pipe_no"));
        item.put("road", row.get("road"));
        item.put("total", round2(score));
        item.put("prob", prob);
        item.put("level", level);
        item.put("levelColor", LevelRules.colorOf(level));
        item.put("priority", LevelRules.priorityOf(level));
        item.put("rank_no", row.get("rank_no"));
        item.put("prev_rank", row.get("prev_rank"));
        item.put("rank_delta", row.get("rank_delta"));
        item.put("sort_source", sortSource);
        item.put("rank_reason", prob == null
                ? String.format("规则分 %.2f（模型未加载，按规则分兜底）", score)
                : String.format("模型排序分（未校准） %s，规则分 %.2f（模型排序）", prob, score));
        return item;
    }

    private static double round2(double d) {
        return Math.round(d * 100.0) / 100.0;
    }

    public static int currentYear() {
        return Year.now().getValue();
    }
}