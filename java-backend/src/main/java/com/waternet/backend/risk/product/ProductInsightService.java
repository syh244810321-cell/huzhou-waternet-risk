package com.waternet.backend.risk.product;

import com.waternet.backend.common.*;
import java.time.LocalDateTime;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
@RequiredArgsConstructor
public class ProductInsightService {
  private final JdbcTemplate jdbc;
  private final RiskProductService product;
  private static final String BASE =
      " FROM risk_pipe p LEFT JOIN (SELECT pipe_id,count(*) AS events FROM risk_burst_event WHERE"
          + " burst_date >= DATE '2024-01-01' AND burst_date < DATE '2025-01-01' GROUP BY pipe_id)"
          + " e ON e.pipe_id=p.pipe_id WHERE p.diameter_mm>=?";

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Map<String, Object> insight(int minDiameter) {
    if (minDiameter != 0 && minDiameter != 300)
      throw new BusinessException(ErrorCode.BAD_REQUEST, "仅支持全部或DN300以上范围");
    var total =
        jdbc.queryForMap(
            "SELECT count(*) AS n,count(*) FILTER(WHERE coalesce(e.events,0)>0) AS"
                + " hits,coalesce(sum(e.events),0) AS events"
                + BASE,
            minDiameter);
    double n = num(total.get("n")),
        hits = num(total.get("hits")),
        events = num(total.get("events"));
    double rate = n == 0 ? 0 : hits / n * 100;
    Map<String, String> attrs = new LinkedHashMap<>();
    attrs.put("管材", "coalesce(p.material,'未知')");
    attrs.put(
        "管龄",
        "CASE WHEN p.install_year IS NULL THEN '未知' WHEN 2024-p.install_year<=10 THEN '≤10年' WHEN"
            + " 2024-p.install_year<=20 THEN '10–20年' WHEN 2024-p.install_year<=30 THEN '20–30年'"
            + " ELSE '>30年' END");
    attrs.put(
        "管径",
        "CASE WHEN p.diameter_mm<=300 THEN '≤300mm' WHEN p.diameter_mm<=500 THEN '300–500mm' WHEN"
            + " p.diameter_mm<=800 THEN '500–800mm' ELSE '>800mm' END");
    attrs.put("接口", "coalesce(p.joint_type,'未知')");
    attrs.put("地质", "coalesce(p.geo_condition,'未知')");
    attrs.put("道路类型", "coalesce(p.road_type,'未知')");
    attrs.put("交通", "coalesce(p.traffic,'未知')");
    List<Map<String, Object>> single = new ArrayList<>(), combos = new ArrayList<>();
    for (var attr : attrs.entrySet())
      single.addAll(groups(attr.getKey(), attr.getValue(), minDiameter, rate, events, false));
    combos.addAll(
        groups(
            "管材 × 管龄",
            attrs.get("管材") + " || ' × ' || (" + attrs.get("管龄") + ")",
            minDiameter,
            rate,
            events,
            true));
    combos.sort(
        Comparator.comparingDouble((Map<String, Object> v) -> num(v.get("rate"))).reversed());
    List<String> notes = new ArrayList<>();
    single.stream()
        .filter(v -> Boolean.TRUE.equals(v.get("significant")))
        .sorted(
            Comparator.comparingDouble((Map<String, Object> v) -> num(v.get("lift"))).reversed())
        .limit(3)
        .forEach(
            v ->
                notes.add(
                    v.get("attr")
                        + "="
                        + v.get("value")
                        + "，样本 "
                        + v.get("n")
                        + " 段，2024样例故障率 "
                        + v.get("rate")
                        + "%，相对总体 "
                        + v.get("lift")
                        + " 倍；仅为相关性，未控制混杂因素。"));
    var cases =
        jdbc.queryForList(
            "SELECT e.burst_date::text AS date,e.burst_time::text AS"
                + " time,p.pipe_no,p.road,p.material,p.diameter_mm AS diameter,2024-p.install_year"
                + " AS age,p.joint_type AS joint,p.geo_condition AS geo FROM risk_burst_event e"
                + " JOIN risk_pipe p ON p.pipe_id=e.pipe_id WHERE e.burst_date>=DATE '2024-01-01'"
                + " AND e.burst_date<DATE '2025-01-01' AND p.diameter_mm>=? ORDER BY"
                + " e.burst_date,e.event_no LIMIT 20",
            minDiameter);
    var out = new LinkedHashMap<String, Object>();
    out.put("generated_at", LocalDateTime.now().toString());
    out.put("source_revision", product.revision());
    out.put(
        "dataset",
        Map.of(
            "pipes",
            (int) n,
            "events",
            (int) events,
            "event_pipes",
            (int) hits,
            "overall_rate",
            round(rate),
            "min_sample",
            100,
            "min_hits",
            10,
            "min_diameter",
            minDiameter));
    out.put("single", single);
    out.put("combos", combos.stream().limit(10).toList());
    out.put("cases", cases);
    out.put("road_top", List.of());
    out.put("insights", notes);
    out.put(
        "attributes",
        List.of(
            Map.of(
                "name",
                "统计边界",
                "text",
                "从当前台账与2024构造事件记录只读计算。管龄区间右闭合，样本阈值只做展示筛选，不代表通过显著性检验。FLOW为m³/h属性快照；不推断因果或施工收益。")));
    return out;
  }

  private List<Map<String, Object>> groups(
      String attr,
      String expression,
      int diameter,
      double overall,
      double eventTotal,
      boolean combo) {
    var rows =
        jdbc.queryForList(
            "SELECT "
                + expression
                + " AS value,count(*) AS n,count(*) FILTER(WHERE coalesce(e.events,0)>0) AS"
                + " hits,coalesce(sum(e.events),0) AS events"
                + BASE
                + " GROUP BY 1 ORDER BY 1",
            diameter);
    List<Map<String, Object>> out = new ArrayList<>();
    for (var row : rows) {
      double n = num(row.get("n")), hits = num(row.get("hits"));
      if (combo && n < 100) continue;
      double rate = hits / n * 100, lift = overall == 0 ? 0 : rate / overall;
      boolean sufficient = n >= 100 && hits >= 10;
      row.put(combo ? "dims" : "attr", attr);
      row.put("rate", round(rate));
      row.put("lift", round(lift));
      row.put(
          "event_share", eventTotal == 0 ? 0 : round(num(row.get("events")) / eventTotal * 100));
      row.put("significant", sufficient);
      row.put(
          "conclusion", sufficient ? (lift > 1 ? "样例发生率高于总体；需控制混杂因素" : "样例发生率不高于总体") : "样本偏少，不下结论");
      out.add(row);
    }
    return out;
  }

  private static double num(Object o) {
    return o instanceof Number n ? n.doubleValue() : 0;
  }

  private static double round(double n) {
    return Math.round(n * 100) / 100d;
  }
}
