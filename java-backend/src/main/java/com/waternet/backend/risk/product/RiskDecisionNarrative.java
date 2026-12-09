package com.waternet.backend.risk.product;

import java.util.*;
import java.util.stream.Collectors;

/** Narratives use observed values and signed evidence, never random wording or causal claims. */
final class RiskDecisionNarrative {
  private RiskDecisionNarrative() {}

  static String number(Object value) {
    if (!(value instanceof Number n)) return value == null ? "未知" : value.toString();
    return java.math.BigDecimal.valueOf(n.doubleValue()).stripTrailingZeros().toPlainString();
  }

  static String facts(Object material, Object diameter, Object age) {
    return (material == null ? "材质未知" : material)
        + " · DN"
        + number(diameter)
        + " · 管龄"
        + number(age)
        + "年";
  }

  static List<Map<String, Object>> knownRules(List<Map<String, Object>> causes) {
    return causes.stream()
        .filter(c -> !"earthquake".equals(c.get("key")))
        .filter(
            c -> {
              String note = String.valueOf(c.get("note"));
              return !note.contains("缺失") && !note.contains("未提供");
            })
        .filter(
            c ->
                c.get("score") instanceof Number
                    && c.get("max") instanceof Number
                    && ((Number) c.get("max")).doubleValue() > 0
                    && ((Number) c.get("score")).doubleValue()
                            / ((Number) c.get("max")).doubleValue()
                        >= 0.6)
        .sorted(
            Comparator.comparingDouble(
                    (Map<String, Object> c) -> ((Number) c.get("score")).doubleValue())
                .reversed())
        .toList();
  }

  static List<Map<String, Object>> dominantRules(List<Map<String, Object>> causes) {
    return knownRules(causes).stream().limit(2).toList();
  }

  static String inspectionAction(String key) {
    return switch (key) {
      case "age", "material" -> "检查管壁腐蚀与结构状态，必要时安排壁厚或结构检测";
      case "joint" -> "对接口开展听漏与渗漏检查，核对连接状态";
      case "diameter" -> "核对实际管径与关键供水用户，复核故障影响范围";
      case "install" -> "核对敷设方式、埋深和管道保护设施";
      case "pressure", "operation", "velocity", "flow" -> "复核压力、流量记录及启停日志，安排现场测压；静态评分不能作为实时超压证据";
      case "accidents", "repairs" -> "复查历史故障点及修复部位，开展定点听漏并核对维修质量";
      case "renovation" -> "核对改造年份、范围及实际更换材料，检查未更新管段状态";
      case "inspections" -> "核对巡检台账与漏检记录，补充现场巡检";
      case "geo", "groundwater" -> "核查地面沉降、管基及地下水影响，必要时开展现场勘查";
      case "traffic", "road" -> "排查重载交通和近期道路施工扰动，核实施工保护与交通疏解条件";
      case "density" -> "核查周边施工、建筑及重要用户影响，协调现场排查条件";
      default -> "先核实该因子定义与原始记录，再由业务人员确定专项检查动作";
    };
  }

  static List<String> steps(
      String pipeNo,
      Object road,
      Object material,
      Object diameter,
      Object age,
      boolean urgent,
      List<Map<String, Object>> causes) {
    List<String> steps = new ArrayList<>();
    steps.add(
        "到场核对 "
            + pipeNo
            + "（"
            + facts(material, diameter, age)
            + " · "
            + (road == null ? "道路待核对" : road)
            + "），记录到场照片及周边重要设施");
    steps.add(urgent ? "优先安排听漏或相关仪检测，确认是否存在活动漏损；发现异常立即报告调度" : "完成例行听漏与外观检查，记录检测方法及结论");
    var points = knownRules(causes).stream().limit(3).toList();
    for (var c : points)
      steps.add(
          c.get("item")
              + "（"
              + number(c.get("score"))
              + "/"
              + number(c.get("max"))
              + "分）："
              + inspectionAction(String.valueOf(c.get("key"))));
    if (points.isEmpty()) steps.add("暂无足够已知高贡献项；先核实缺失属性与原始记录，完成例行核验后再评估");
    steps.add("记录实际原因与处置措施，上传完工照片，由业务人员复核后关闭工单");
    return List.copyOf(steps);
  }

  static String ruleReason(List<Map<String, Object>> causes) {
    var main = dominantRules(causes);
    if (main.isEmpty()) return "无足够已知高贡献规则项，先补齐属性并例行核验";
    return main.stream()
        .map(c -> c.get("item") + " " + number(c.get("score")) + "/" + number(c.get("max")) + "分")
        .collect(Collectors.joining("；"));
  }

  @SuppressWarnings("unchecked")
  static String modelReason(Map<String, Object> explanation) {
    var factors = (List<Map<String, Object>>) explanation.get("factors");
    if (factors == null || factors.isEmpty()) return "模型" + explanation.get("model") + "：无可用特征贡献";
    // Strongest absolute contribution: retain its sign, including when all shown factors lower
    // output.
    var f =
        factors.stream()
            .max(
                Comparator.comparingDouble(
                    v -> Math.abs(((Number) v.get("contributionLogOdds")).doubleValue())))
            .orElseThrow();
    double contribution = ((Number) f.get("contributionLogOdds")).doubleValue();
    String sign = contribution > 0 ? "↑" : contribution < 0 ? "↓" : "持平 ";
    String value = f.get("value") == null ? "未知" : String.valueOf(f.get("value"));
    if ("PIPEAGE".equals(f.get("key")) && !"未知".equals(value)) value += "年";
    if ("GJ".equals(f.get("key")) && !"未知".equals(value)) value += "mm";
    return "模型"
        + explanation.get("model")
        + "："
        + f.get("label")
        + "="
        + value
        + " "
        + sign
        + String.format(Locale.ROOT, "%.2f", Math.abs(contribution));
  }

  static String recommendation(
      Object material, Object diameter, Object age, int hours, List<Map<String, Object>> causes) {
    var main = dominantRules(causes);
    var actions = new LinkedHashSet<String>();
    for (var c : main) {
      actions.add(
          switch (String.valueOf(c.get("key"))) {
            case "age", "material", "renovation" -> "检查管壁腐蚀与结构状态";
            case "joint" -> "对接口开展听漏与渗漏检查";
            case "pressure", "operation", "velocity", "flow" -> "复核压力曲线及启停日志，安排现场测压";
            case "accidents", "repairs" -> "复查历史故障点及修复部位，开展定点听漏";
            case "traffic", "road" -> "排查重载交通和近期道路施工扰动";
            case "geo", "groundwater" -> "核查地面沉降、管基及地下水影响";
            case "inspections" -> "补充现场巡检并核对漏检记录";
            case "density" -> "核查周边施工及重要用户影响";
            default -> "现场核验";
          });
    }
    if (actions.isEmpty()) actions.add("核对缺失属性并开展例行听漏");
    return facts(material, diameter, age)
        + "。建议"
        + hours
        + "小时内"
        + String.join("；", actions)
        + "。依据："
        + ruleReason(causes)
        + "；现场确认后评审修复或更新方案。";
  }
}
