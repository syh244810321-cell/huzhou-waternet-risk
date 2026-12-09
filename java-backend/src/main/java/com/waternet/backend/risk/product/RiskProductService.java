package com.waternet.backend.risk.product;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.common.*;
import com.waternet.backend.risk.*;
import com.waternet.backend.risk.disposition.RiskDispositionService;
import com.waternet.backend.risk.plans.PipePlanService;
import com.waternet.backend.risk.rules.RiskRuleConfigService;
import java.time.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class RiskProductService {
  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;
  private final ProductModelClient model;
  private final RiskBulkScoringService bulk;
  private final RiskScoringService scoring;
  private final RiskAnalysisService analysis;
  private final RiskRuleConfigService rules;
  private final PipePlanService plans;
  private final RiskDispositionService disposition;

  // Cache only batch-bound explanations; freshness is checked before every use.
  private final Map<String, Map<String, Object>> reasonCache =
      Collections.synchronizedMap(
          new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Map<String, Object>> entry) {
              return size() > 2000;
            }
          });

  public record Scope(
      int year,
      int minDiameter,
      String material,
      String road,
      Integer minAge,
      Integer maxAge,
      String level,
      String q,
      String sort) {
    public Scope {
      if (year < 2024
          || year > 2100
          || minDiameter < 0
          || minDiameter > 5000
          || minAge != null && minAge < 0
          || maxAge != null && maxAge < 0
          || minAge != null && maxAge != null && minAge > maxAge)
        throw new BusinessException(ErrorCode.BAD_REQUEST, "年份、管径或管龄区间无效");
      material = clean(material);
      road = clean(road);
      level = clean(level);
      q = clean(q);
      sort = "score".equals(sort) ? "score" : "prob";
    }

    private static String clean(String s) {
      return s == null ? "" : s.trim().substring(0, Math.min(80, s.trim().length()));
    }
  }

  public Map<String, Object> validation() {
    return model.call("/validation", Map.of());
  }

  public String revision() {
    return jdbc.queryForObject(
        "SELECT md5(coalesce((SELECT"
            + " string_agg(jsonb_build_array(pipe_no,install_year,source_attributes)::text,E'\\n"
            + "' ORDER BY pipe_no) FROM risk_pipe),'') || coalesce((SELECT"
            + " string_agg(jsonb_build_array(order_id,pipe_no,finish_time)::text,E'\\n"
            + "' ORDER BY order_id) FROM repair_order WHERE is_delete=FALSE AND order_status=2 AND"
            + " (order_type IS NULL OR order_type<>'planned')),''))",
        String.class);
  }

  @SuppressWarnings("unchecked")
  private List<Map<String, Object>> inputs(List<Map<String, Object>> rows) {
    return rows.stream()
        .map(
            r -> {
              Map<String, Object> m = new LinkedHashMap<>();
              m.put("pipeNo", r.get("pipe_no"));
              m.put("pipeId", r.get("pipe_id"));
              m.put("installYear", r.get("install_year"));
              try {
                m.put(
                    "attributes",
                    mapper.readValue(String.valueOf(r.get("source_attributes")), Map.class));
              } catch (Exception e) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "源属性格式错误");
              }
              return m;
            })
        .toList();
  }

  @Transactional
  public synchronized Map<String, Object> publish(int year) {
    new Scope(year, 300, "", "", null, null, "", "", "prob");
    jdbc.execute("SELECT pg_advisory_xact_lock(20261130)");
    jdbc.execute("LOCK TABLE risk_pipe IN SHARE MODE");
    String source = revision();
    var rows =
        jdbc.queryForList(
            "SELECT pipe_id,pipe_no,install_year,source_attributes::text AS source_attributes FROM"
                + " risk_pipe ORDER BY pipe_no");
    var payload = Map.of("year", year, "rows", inputs(rows));
    String inputSnapshot;
    String inputSha;
    try {
      inputSnapshot = new String(model.encode(payload), java.nio.charset.StandardCharsets.UTF_8);
      inputSha =
          java.util.HexFormat.of()
              .formatHex(
                  java.security.MessageDigest.getInstance("SHA-256")
                      .digest(inputSnapshot.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new BusinessException(ErrorCode.INTERNAL_ERROR, "评估输入留存失败，本次未发布");
    }
    var response = model.call("/predict", payload);
    response.put("inputSnapshotSha256", inputSha);
    String prediction = "model-" + year + "-" + UUID.randomUUID();
    List<?> values = (List<?>) response.remove("items");
    if (values == null || values.size() != rows.size())
      throw new BusinessException(ErrorCode.BAD_REQUEST, "模型结果数量不一致");
    Set<String> expected = new HashSet<>();
    rows.forEach(r -> expected.add(String.valueOf(r.get("pipe_no"))));
    Set<String> seen = new HashSet<>();
    Map<String, Double> predictionScores = new HashMap<>();
    for (Object o : values) {
      var m = (Map<?, ?>) o;
      String no = String.valueOf(m.get("pipeNo"));
      double rank = ((Number) m.get("rankScore")).doubleValue();
      if (!expected.contains(no) || !seen.add(no) || !Double.isFinite(rank) || rank < 0 || rank > 1)
        throw new BusinessException(ErrorCode.BAD_REQUEST, "模型结果无效");
      predictionScores.put(no, rank);
      jdbc.update(
          "INSERT INTO"
              + " risk_prediction(batch_id,pipe_no,year,prob,model_version,calibrated_probability)"
              + " VALUES(?,?,?,?,?,?)",
          prediction,
          no,
          year,
          rank,
          response.get("modelVersion"),
          m.get("calibratedProbability"));
    }
    var scoringConfig = rules.current();
    var snapshot = bulk.refreshWithPredictions(year, predictionScores, scoringConfig);
    if (((Number) snapshot.get("failed")).intValue() != 0)
      throw new BusinessException(ErrorCode.BAD_REQUEST, "存在评分失败管段，本次模型与快照发布已回滚");
    String batch = String.valueOf(snapshot.get("batch_id"));
    try {
      jdbc.update(
          "INSERT INTO"
              + " risk_product_batch(batch_id,prediction_batch,year,source_revision,rule_version,model_metadata,input_snapshot)"
              + " VALUES(?,?,?,?,?,?::jsonb,?)",
          batch,
          prediction,
          year,
          source,
          scoringConfig.version(),
          mapper.writeValueAsString(response),
          inputSnapshot);
    } catch (Exception e) {
      throw new BusinessException(ErrorCode.INTERNAL_ERROR, "批次溯源保存失败，本次已回滚");
    }
    snapshot.put("model", response);
    snapshot.put("source_revision", source);
    return snapshot;
  }

  public Map<String, Object> metadata(int year) {
    var rows =
        jdbc.queryForList(
            "SELECT batch_id FROM risk_snapshot WHERE year=? ORDER BY scored_at DESC,batch_id DESC"
                + " LIMIT 1",
            year);
    if (rows.isEmpty()) throw new BusinessException(ErrorCode.NOT_FOUND, "该年尚无评估，请由规则管理员发布评估批次");
    String batch = String.valueOf(rows.get(0).get("batch_id"));
    var m =
        jdbc.queryForList(
            "SELECT"
                + " batch_id,prediction_batch,year,source_revision,rule_version,model_metadata,created_at,(input_snapshot"
                + " IS NOT NULL) AS reproducible FROM risk_product_batch WHERE batch_id=?",
            batch);
    var out = m.isEmpty() ? new LinkedHashMap<String, Object>() : new LinkedHashMap<>(m.get(0));
    boolean stale =
        m.isEmpty()
            || !Boolean.TRUE.equals(out.get("reproducible"))
            || !revision().equals(out.get("source_revision"))
            || ((Number) out.get("rule_version")).intValue() != rules.current().version();
    out.put("batch_id", batch);
    out.put("stale", stale);
    out.put("year", year);
    out.put("data_scope", "2024 构造样例；其他年份仅按管龄递增试算");
    if (out.get("model_metadata") != null)
      try {
        out.put(
            "model_metadata", mapper.readValue(out.get("model_metadata").toString(), Map.class));
      } catch (Exception ignored) {
      }
    return out;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String, Object> workspace(Scope s) {
    var meta = metadata(s.year());
    String batch = String.valueOf(meta.get("batch_id"));
    String where =
        " FROM risk_snapshot s JOIN risk_pipe p ON p.pipe_no=s.pipe_no WHERE s.batch_id=? AND"
            + " p.diameter_mm>=? AND (?='' OR p.material=?) AND (?='' OR p.road ILIKE ?) AND"
            + " (?::int IS NULL OR (? - COALESCE(p.install_year,2024-p.age_years))>=?) AND (?::int IS NULL OR (? -"
            + " COALESCE(p.install_year,2024-p.age_years))<=?) AND (?='' OR s.level=?) AND (?='' OR p.pipe_no ILIKE ? OR"
            + " p.road ILIKE ?)";
    Object[] args = {
      batch,
      s.minDiameter(),
      s.material(),
      s.material(),
      s.road(),
      "%" + s.road() + "%",
      s.minAge(),
      s.year(),
      s.minAge(),
      s.maxAge(),
      s.year(),
      s.maxAge(),
      s.level(),
      s.level(),
      s.q(),
      "%" + s.q() + "%",
      "%" + s.q() + "%"
    };
    var rows =
        jdbc.queryForList(
            "SELECT s.*,p.diameter_mm,p.material,(? - COALESCE(p.install_year,2024-p.age_years)) AS age_years"
                + where
                + " ORDER BY "
                + ("score".equals(s.sort())
                    ? "s.score DESC"
                    : "s.prob DESC NULLS LAST,s.score DESC")
                + ",s.pipe_no",
            prepend(s.year(), args));
    var states =
        disposition.latestByPipeNos(
            rows.stream().map(r -> String.valueOf(r.get("pipe_no"))).toList());
    Map<String, Integer> levels = new LinkedHashMap<>();
    RiskBulkScoringService.LEVEL_ORDER.forEach(l -> levels.put(l, 0));
    boolean stale = Boolean.TRUE.equals(meta.get("stale"));
    int withModel = 0;
    List<Map<String, Object>> items = new ArrayList<>();
    for (var r : rows) {
      String lv = String.valueOf(r.get("level"));
      levels.merge(lv, 1, Integer::sum);
      var i = new LinkedHashMap<String, Object>();
      i.put("ID", r.get("pipe_id"));
      i.put("BH", r.get("pipe_no"));
      i.put("road", r.get("road"));
      i.put("total", r.get("score"));
      i.put("level", lv);
      i.put("levelColor", LevelRules.colorOf(lv));
      i.put("priority", LevelRules.priorityOf(lv));
      i.put("rank_no", items.size() + 1);
      i.put("global_rank", r.get("rank_no"));
      i.put("prob", stale ? null : r.get("prob"));
      if (i.get("prob") != null) withModel++;
      i.put("sort_source", i.get("prob") == null ? "rule_fallback" : "model");
      i.put(
          "rank_reason",
          stale
              ? "快照已过期，请重新发布后决策"
              : RiskDecisionNarrative.facts(
                      r.get("material"), r.get("diameter_mm"), r.get("age_years"))
                  + "；规则"
                  + RiskDecisionNarrative.number(r.get("score"))
                  + "分（"
                  + lv
                  + "）");
      i.put("disposition", states.get(String.valueOf(r.get("pipe_no"))));
      i.put("diameter_mm", r.get("diameter_mm"));
      i.put("material", r.get("material"));
      i.put("age_years", r.get("age_years"));
      items.add(i);
    }
    if (stale)
      items.sort(
          Comparator.comparingDouble(
                  (Map<String, Object> i) -> ((Number) i.get("total")).doubleValue())
              .reversed()
              .thenComparing(i -> String.valueOf(i.get("BH"))));
    for (int n = 0; n < items.size(); n++) items.get(n).put("rank_no", n + 1);
    var summary = new LinkedHashMap<String, Object>();
    summary.put("year", s.year());
    summary.put("batch_id", batch);
    summary.put("total", items.size());
    summary.put("pipes_count", items.size());
    summary.put("by_level", levels);
    summary.put(
        "levels",
        levels.entrySet().stream()
            .map(
                e ->
                    Map.of(
                        "level",
                        e.getKey(),
                        "count",
                        e.getValue(),
                        "levelColor",
                        LevelRules.colorOf(e.getKey())))
            .toList());
    summary.put("with_prob", withModel);
    summary.put("sort_source", withModel > 0 ? "model" : "rule_fallback");
    summary.put(
        "high_ratio",
        items.isEmpty() ? 0 : (levels.get("高风险") + levels.get("较高风险")) / (double) items.size());
    summary.put("urgent_action", stale ? "快照已过期，暂停决策和批量派单" : "按本次筛选与名额生成巡检建议");
    summary.put("resource_plan", "巡检名额由可用班组与排班确定；系统不按管段数推算人数");
    summary.put("strategy", "先现场核验，再评审工程方案；同批筛选同步地图、列表和导出");
    return Map.of(
        "summary",
        summary,
        "items",
        items,
        "metadata",
        meta,
        "scope",
        s,
        "materials",
        jdbc.queryForList(
            "SELECT DISTINCT material FROM risk_pipe WHERE diameter_mm>=? AND material IS NOT NULL"
                + " ORDER BY material",
            String.class,
            s.minDiameter()));
  }

  @SuppressWarnings("unchecked")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String, Object> rankReasons(int year, String batchId, List<String> pipeNos) {
    if (pipeNos == null
        || pipeNos.isEmpty()
        || pipeNos.size() > 50
        || pipeNos.stream().anyMatch(n -> n == null || n.isBlank() || n.length() > 100)
        || new HashSet<>(pipeNos).size() != pipeNos.size())
      throw new BusinessException(ErrorCode.BAD_REQUEST, "单次需提供1至50个不重复的管号");
    var meta = metadata(year);
    if (Boolean.TRUE.equals(meta.get("stale")) || !Objects.equals(batchId, meta.get("batch_id")))
      throw new BusinessException(ErrorCode.BAD_REQUEST, "榜单批次已变化或过期，请刷新后查看依据");
    List<Map<String, Object>> result = new ArrayList<>();
    List<String> missing = new ArrayList<>();
    for (String no : pipeNos) {
      var cached = reasonCache.get(batchId + ":" + no);
      if (cached == null) missing.add(no);
      else result.add(cached);
    }
    if (!missing.isEmpty()) {
      String marks = String.join(",", Collections.nCopies(missing.size(), "?"));
      List<Object> args = new ArrayList<>();
      args.add(batchId);
      args.addAll(missing);
      var archived =
          jdbc.queryForList(
              "SELECT item::text AS input FROM risk_product_batch b CROSS JOIN LATERAL"
                  + " jsonb_array_elements(b.input_snapshot::jsonb->'rows') AS item WHERE"
                  + " b.batch_id=? AND item->>'pipeNo' IN ("
                  + marks
                  + ")",
              args.toArray());
      if (archived.size() != missing.size())
        throw new BusinessException(ErrorCode.NOT_FOUND, "管段不在所选评估批次中");
      List<Map<String, Object>> inputs = new ArrayList<>();
      try {
        for (var r : archived) inputs.add(mapper.readValue(r.get("input").toString(), Map.class));
      } catch (Exception e) {
        throw new BusinessException(ErrorCode.INTERNAL_ERROR, "评估归档输入无法解析");
      }
      var config = rules.current();
      var asOf = ((java.sql.Timestamp) meta.get("created_at")).toLocalDateTime();
      Map<String, List<Map<String, Object>>> byNo = new HashMap<>();
      String unavailable = null;
      try {
        var explanation = model.call("/explain", Map.of("year", year, "rows", inputs));
        for (var e : (List<Map<String, Object>>) explanation.get("explanations"))
          byNo.computeIfAbsent(String.valueOf(e.get("pipeNo")), n -> new ArrayList<>()).add(e);
      } catch (BusinessException e) {
        unavailable = e.getMessage();
      }
      for (var input : inputs) {
        String no = String.valueOf(input.get("pipeNo"));
        String attrs;
        try {
          attrs = mapper.writeValueAsString(input.get("attributes"));
        } catch (Exception e) {
          throw new BusinessException(ErrorCode.INTERNAL_ERROR, "规则输入无法解析");
        }
        var score =
            scoring.calculateSourceJson(
                attrs,
                input.get("installYear"),
                year,
                bulk.recentRepairCountAt(no, 90, asOf),
                config);
        var causes = analysis.riskRootCauses(score);
        var item = new LinkedHashMap<String, Object>();
        item.put("pipeNo", no);
        item.put("batchId", batchId);
        item.put("ruleReason", RiskDecisionNarrative.ruleReason(causes));
        item.put("ruleEvidence", causes);
        var evidence =
            byNo.getOrDefault(no, List.of()).stream()
                .sorted(Comparator.comparing(e -> String.valueOf(e.get("model"))))
                .toList();
        item.put("modelEvidence", evidence);
        item.put(
            "modelReason",
            evidence.isEmpty()
                ? "模型解释暂不可用"
                : evidence.stream()
                    .map(RiskDecisionNarrative::modelReason)
                    .collect(java.util.stream.Collectors.joining("；")));
        item.put("explanationAvailable", unavailable == null && evidence.size() == 2);
        if (unavailable != null) item.put("explanationUnavailable", unavailable);
        // Do not cache failures: the next refresh can retry a temporarily unavailable model.
        if (Boolean.TRUE.equals(item.get("explanationAvailable")))
          reasonCache.put(batchId + ":" + no, item);
        result.add(item);
      }
    }
    var order = new HashMap<String, Integer>();
    for (int n = 0; n < pipeNos.size(); n++) order.put(pipeNos.get(n), n);
    result.sort(Comparator.comparingInt(i -> order.get(String.valueOf(i.get("pipeNo")))));
    return Map.of(
        "batchId",
        batchId,
        "items",
        result,
        "caveat",
        "箭头与数值为A/B各自最大绝对SHAP贡献（对数几率），不是融合排序分的可加解释或因果结论；规则项为经验评分依据。");
  }

  private static Object[] prepend(Object first, Object[] args) {
    Object[] out = new Object[args.length + 1];
    out[0] = first;
    System.arraycopy(args, 0, out, 1, args.length);
    return out;
  }

  @SuppressWarnings("unchecked")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String, Object> decision(String pipeNo, int year, boolean explain) {
    var meta = metadata(year);
    if (Boolean.TRUE.equals(meta.get("stale")))
      throw new BusinessException(ErrorCode.BAD_REQUEST, "属性或规则已变更，请发布新评估后生成决策；旧批次不可派单");
    var rows =
        jdbc.queryForList(
            "SELECT p.*,p.source_attributes::text AS"
                + " source_attributes,s.score,s.level,s.rank_no,s.prob,r.calibrated_probability"
                + " FROM risk_pipe p JOIN risk_snapshot s ON s.pipe_no=p.pipe_no AND s.batch_id=?"
                + " LEFT JOIN risk_product_batch b ON b.batch_id=s.batch_id LEFT JOIN"
                + " risk_prediction r ON r.batch_id=b.prediction_batch AND r.pipe_no=p.pipe_no"
                + " WHERE p.pipe_no=?",
            meta.get("batch_id"),
            pipeNo);
    if (rows.isEmpty()) throw new BusinessException(ErrorCode.NOT_FOUND, "管段不在本批评估中");
    var p = rows.get(0);
    String src = String.valueOf(p.get("source_attributes"));
    var asOf = ((java.sql.Timestamp) meta.get("created_at")).toLocalDateTime();
    var score =
        scoring.calculateSourceJson(
            src,
            p.get("install_year"),
            year,
            bulk.recentRepairCountAt(pipeNo, 90, asOf),
            rules.current());
    var advice = analysis.decisionAdviceFromSourceJson(src, score);
    var causes = analysis.riskRootCauses(score);
    String level = String.valueOf(p.get("level"));
    boolean urgent = level.equals("高风险") || level.equals("较高风险");
    int hours = level.equals("高风险") ? 48 : level.equals("较高风险") ? 168 : 720;
    var out = new LinkedHashMap<String, Object>();
    out.put("pipeNo", pipeNo);
    out.put("year", year);
    out.put("batchId", meta.get("batch_id"));
    out.put("sourceRevision", meta.get("source_revision"));
    out.put("decisionVersion", "huzhou-decision-20261201-v2.2");
    out.put("ruleVersion", rules.current().version());
    out.put("engine", "CatBoost 模型＋已发布知识规则＋约束检查");
    out.put("generatedAt", LocalDateTime.now().toString());
    out.put("evaluatedAt", asOf.toString());
    out.put("road", p.get("road"));
    out.put("material", p.get("material"));
    out.put("diameter", p.get("diameter_mm"));
    out.put(
        "age",
        p.get("install_year") instanceof Number installed
            ? year - installed.intValue()
            : score.get("ageYears"));
    out.put("ruleScore", p.get("score"));
    out.put("level", level);
    out.put("modelRankScore", p.get("prob"));
    out.put("calibratedProbability", p.get("calibrated_probability"));
    out.put("modelMetadata", meta.get("model_metadata"));
    out.put("priority", LevelRules.priorityOf(level));
    out.put("ownerRole", "管网巡检班组（调度协调）");
    out.put("engineeringOwnerRole", advice.get("ownerRole"));
    out.put("windowHours", hours);
    out.put("dueAt", LocalDateTime.now().plusHours(hours).toString());
    out.put(
        "recommendation",
        RiskDecisionNarrative.recommendation(
            p.get("material"), p.get("diameter_mm"), out.get("age"), hours, causes));
    out.put("engineeringAdvice", advice.get("summary"));
    out.put("knowledgeActions", advice.get("actionItems"));
    out.put("mechanism", advice.get("mechanism"));
    out.put("knowledgeVersion", advice.get("kbVersion"));
    out.put("ruleEvidence", causes);
    out.put("alternatives", plans.compareWithScore(pipeNo, year, score));
    out.put("currentDisposition", disposition.latest(pipeNo));
    out.put(
        "steps",
        RiskDecisionNarrative.steps(
            pipeNo,
            p.get("road"),
            p.get("material"),
            p.get("diameter_mm"),
            out.get("age"),
            urgent,
            causes));
    out.put(
        "acceptance",
        List.of(
            "到场与完工照片齐全，记录实际原因和采取措施", "无活动漏损须写明检测方法与结论；不能只填写已处理", "工单完成后复算规则风险；结构老化因素须由实际属性修订消除"));
    out.put(
        "constraints",
        List.of(
            "排查时限为项目默认排班建议，可由负责人调整，不是法规强制时限",
            "静态风险不等于当前爆管；未结合实时 SCADA 与水力隔离计算",
            "工程方案、停水范围、成本和工期需勘查与调度确认；问答助手不执行关阀",
            "概率只经 2024 构造样例内部校准，尚无 2025 独立年度标签验证"));
    if (explain) {
      try {
        out.put(
            "modelExplanation", model.call("/explain", Map.of("year", year, "rows", inputs(rows))));
      } catch (BusinessException e) {
        out.put("explanationUnavailable", e.getMessage());
      }
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String, Object> inspectionPlan(Scope scope, int quota) {
    if (quota < 1 || quota > 50) throw new BusinessException(ErrorCode.BAD_REQUEST, "巡检名额为 1–50");
    var ws = workspace(scope);
    var metadata = (Map<String, Object>) ws.get("metadata");
    if (Boolean.TRUE.equals(metadata.get("stale")))
      throw new BusinessException(ErrorCode.BAD_REQUEST, "评估已过期，请先发布新批次");
    List<Map<String, Object>> rows = (List<Map<String, Object>>) ws.get("items");
    List<Map<String, Object>> eligible =
        rows.stream()
            .filter(
                r -> {
                  var d = (Map<String, Object>) r.get("disposition");
                  return d == null
                      || !List.of("dispatched", "handling")
                          .contains(String.valueOf(d.get("status")));
                })
            .toList();
    List<Map<String, Object>> selected =
        eligible.stream()
            .limit(quota)
            .map(r -> decision(String.valueOf(r.get("BH")), scope.year(), false))
            .toList();
    return Map.of(
        "batchId",
        metadata.get("batch_id"),
        "year",
        scope.year(),
        "quota",
        quota,
        "eligible",
        eligible.size(),
        "excludedActive",
        rows.size() - eligible.size(),
        "items",
        selected,
        "policy",
        "按当前筛选和排序取前 K 条，跳过进行中派单；不是自动优化的全市施工方案");
  }
}
