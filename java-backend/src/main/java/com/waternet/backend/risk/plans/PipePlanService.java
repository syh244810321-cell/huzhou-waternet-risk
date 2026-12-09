package com.waternet.backend.risk.plans;

import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.risk.RiskAnalysisService;
import com.waternet.backend.risk.RiskScoringService;
import com.waternet.backend.risk.RiskBulkScoringService;
import com.waternet.backend.risk.rules.RiskRuleConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 处置方案比选（实施路线图 P2-3）。
 *
 * <p>四个固定方案：开挖换管 / 非开挖修复 / 局部补漏 / 在线监测。
 * v0 只做<b>硬约束过滤</b>（不适用即剔除并给出原因），对可用方案按
 * 「成本档 → 是否停水 → 工期」字典序排列，不做多目标加权。</p>
 */
@Service
@RequiredArgsConstructor
public class PipePlanService {

    private static final String NOTE =
            "工期、成本档和服务年限均为项目参考值，未经现场勘查或工程报价验证；通过初筛不代表可直接施工。候选排序仅供比较，最终方案需业务人员复核。";

    private final JdbcTemplate jdbc;
    private final RiskScoringService scoring;
    private final RiskAnalysisService analysis;
    private final RiskRuleConfigService rules;

    public Map<String,Object> compare(String pipeNo,Integer year){return compareWithScore(pipeNo,year,null);}
    public Map<String, Object> compareWithScore(String pipeNo, Integer year,Map<String,Object> frozenScore) {
        int referenceYear = year == null ? RiskBulkScoringService.currentYear() : year;
        List<Map<String, Object>> pipes = jdbc.queryForList(
                "SELECT pipe_no, road, material, diameter_mm, age_years, depth_m, road_type, traffic, "
                        + "facility, install_type, install_year, source_attributes::text AS source_attributes, risk_level, rule_score FROM risk_pipe WHERE pipe_no = ? LIMIT 1",
                pipeNo);
        if (pipes.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "管段不存在: " + pipeNo);
        }
        Map<String, Object> pipe = pipes.get(0);

        String source = String.valueOf(pipe.get("source_attributes"));
        Map<String, Object> scored = frozenScore!=null ? frozenScore : scoring.calculateSourceJson(source, pipe.get("install_year"),
                referenceYear, null, rules.current());
        Map<String, Object> advice = analysis.decisionAdviceFromSourceJson(source, scored);
        String level = stringOf(scored.get("level"));
        double score = doubleOf(scored.get("totalScore"));
        Integer diameter = intOrNull(pipe.get("diameter_mm"));
        Double depth = doubleOrNull(pipe.get("depth_m"));
        Integer age = intOrNull(scored.get("ageYears"));
        String material = stringOf(pipe.get("material"));

        List<Map<String, Object>> options = new ArrayList<>();
        options.add(replacement(material, diameter, pipe.get("install_type")));
        options.add(trenchless(material, diameter, depth, pipe.get("install_type")));
        options.add(patch(level, diameter, age));
        options.add(monitor(level, diameter));

        List<Map<String, Object>> applicable = options.stream()
                .filter(o -> Boolean.TRUE.equals(o.get("applicable")))
                .sorted(Comparator
                        .comparingInt((Map<String, Object> o) -> intOf(o.get("cost_level")))
                        .thenComparing((Map<String, Object> o) -> Boolean.TRUE.equals(o.get("shutdown")))
                        .thenComparingInt(o -> intOf(o.get("duration_days")))
                        .thenComparing(Comparator.comparingInt(
                                (Map<String, Object> o) -> intOf(o.get("service_life_years"))).reversed()))
                .toList();
        List<Map<String, Object>> rejected = options.stream()
                .filter(o -> !Boolean.TRUE.equals(o.get("applicable")))
                .toList();

        String preferredAction = "";
        if (advice.get("actionItems") instanceof List<?> actions && !actions.isEmpty()
                && actions.get(0) instanceof Map<?, ?> first) {
            preferredAction = stringOf(first.get("actionCode"));
        }
        String preferredCode = switch (preferredAction) {
            case "FULL_REPLACE" -> "replace";
            case "LEAK_REPAIR" -> "patch";
            case "MONITORING" -> "monitor";
            default -> "";
        };
        String selectedCode = preferredCode;
        boolean matched = applicable.stream().anyMatch(o -> selectedCode.equals(o.get("code")));
        String decisionReason = matched
                ? "对应知识库建议：" + stringOf(advice.get("summary")) + "。具体施工工法仍需现场复核。"
                : "知识库建议未对应到通过初筛的工程方案；保留原建议，需专项复核，未按最低成本自动选择。";
        List<Map<String, Object>> ordered = new ArrayList<>();
        for (int i = 0; i < applicable.size(); i++) {
            Map<String, Object> option = applicable.get(i);
            option.put("recommended", matched && selectedCode.equals(option.get("code")));
            option.put("rank", i + 1);
            ordered.add(option);
        }
        rejected.forEach(o -> o.put("recommended", false));
        ordered.addAll(rejected);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pipe_no", pipeNo);
        data.put("road", pipe.get("road"));
        data.put("material", material);
        data.put("diameter_mm", diameter);
        data.put("age_years", age);
        data.put("depth_m", depth);
        data.put("install_type", pipe.get("install_type"));
        data.put("level", level);
        data.put("score", score);
        data.put("prob", null);
        data.put("year", referenceYear);
        data.put("recommended_code", matched ? preferredCode : null);
        data.put("decision_reason", decisionReason);
        data.put("options", ordered);
        data.put("note", NOTE);
        return data;
    }

    // ============== 四个方案及其硬约束 ==============

    private Map<String, Object> replacement(String material, Integer diameter, Object installType) {
        List<String> reasons = new ArrayList<>();
        if (diameter != null && diameter > 1200) {
            reasons.add("管径 DN" + diameter + " 超出现有开挖换管适用范围（≤DN1200）");
        }
        if (isBridge(installType)) {
            reasons.add("桥跨/架空管段需专项吊装与停水方案，不在 v0 换管比选范围");
        }
        return option("replace", "开挖换管", reasons,
                3, "高（管材 + 机械 + 路面恢复）", 7, true, 40,
                "用于改善结构性风险；实际效果须按设计与验收确认", "需完整停水窗口与交通疏解");
    }

    private Map<String, Object> trenchless(String material, Integer diameter, Double depth, Object installType) {
        List<String> reasons = new ArrayList<>();
        boolean metalLike = material.contains("铸铁") || material.contains("钢");
        if (!metalLike) {
            reasons.add("非开挖内衬仅适用于铸铁/钢管，" + (material.isEmpty() ? "该管材" : material) + " 需开挖更换");
        }
        if (diameter == null) {
            reasons.add("缺少管径数据，无法判定非开挖工艺适用性");
        } else if (diameter < 100 || diameter > 800) {
            reasons.add("管径 DN" + diameter + " 超出非开挖适用范围（DN100–DN800）");
        }
        if (depth != null && depth > 6.0) {
            reasons.add("埋深 " + depth + " m 超过非开挖适用上限（6 m）");
        }
        if (isBridge(installType)) {
            reasons.add("桥跨/架空管段不具备内衬作业条件");
        }
        return option("trenchless", "非开挖修复", reasons,
                2, "中高（内衬材料 + 专用设备）", 3, true, 25,
                "恢复管段结构强度，不破除路面、交通影响小", "需 CCTV 预检并确认过流断面");
    }

    private Map<String, Object> patch(String level, Integer diameter, Integer age) {
        List<String> reasons = new ArrayList<>();
        if ("高风险".equals(level)) {
            reasons.add("高风险管段不宜仅做局部补漏，应优先工程处置");
        }
        if (age != null && age >= 30) {
            reasons.add("管龄 " + age + " 年，局部修复耐久性不足");
        }
        if (diameter == null) {
            reasons.add("缺少管径数据，无法判定局部修复适用性");
        } else if (diameter < 50) {
            reasons.add("管径 DN" + diameter + " 小于局部修复下限（DN50）");
        }
        return option("patch", "局部补漏", reasons,
                1, "低（人工 + 少量材料）", 1, false, 3,
                "消除当前漏点，不改善整段结构", "仅处理已发现漏点，需配合后续复查");
    }

    private Map<String, Object> monitor(String level, Integer diameter) {
        List<String> reasons = new ArrayList<>();
        if ("高风险".equals(level)) {
            reasons.add("高风险管段需工程处置，在线监测不能降低结构性风险");
        }
        if (diameter == null) {
            reasons.add("缺少管径数据，无法确定监测点位");
        } else if (diameter < 100) {
            reasons.add("管径 DN" + diameter + " 过小，无合适压力监测点位");
        }
        return option("monitor", "在线监测 + 巡检加密", reasons,
                1, "低（传感器 + 巡检工时）", 0, false, 0,
                "提前发现新增漏点与压力异常，不降低结构性风险", "作为工程处置前的过渡与验证手段");
    }

    private Map<String, Object> option(String code, String label, List<String> reasons,
                                       int costLevel, String costRange, int durationDays, boolean shutdown,
                                       int serviceLifeYears, String effect, String note) {
        Map<String, Object> option = new LinkedHashMap<>();
        option.put("code", code);
        option.put("label", label);
        option.put("applicable", reasons.isEmpty());
        option.put("reject_reasons", reasons);
        option.put("cost_level", costLevel);
        option.put("cost_label", switch (costLevel) {
            case 3 -> "高";
            case 2 -> "中高";
            default -> "低";
        });
        option.put("cost_range", costRange);
        option.put("duration_days", durationDays);
        option.put("shutdown", shutdown);
        option.put("service_life_years", serviceLifeYears);
        option.put("effect", effect);
        option.put("note", note);
        return option;
    }

    // ============== 工具 ==============

    private static boolean isBridge(Object installType) {
        String value = stringOf(installType);
        return value.contains("桥跨") || value.contains("架空");
    }

    private static String stringOf(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static int intOf(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    private static Integer intOrNull(Object value) {
        return value instanceof Number n ? n.intValue() : null;
    }

    private static double doubleOf(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0d;
    }

    private static Double doubleOrNull(Object value) {
        return value instanceof Number n ? n.doubleValue() : null;
    }
}