package com.waternet.backend.risk;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.risk.rules.RiskRuleConfig;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Year;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Explainable single-pipe rubric adapted from the teammate's scoring module.
 *
 * <p>因子满分、展示名、规则编号统一来自 {@link FactorRegistry}，不再写死；
 * 风险等级统一走 {@link LevelRules}；管龄按当前年份动态计算（改进设计 D1/D2/D3）。</p>
 */
@Service
@RequiredArgsConstructor
public class RiskScoringService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private volatile Distributions distributions;

    public Map<String, Object> calculate(Map<String, Object> input) {
        return calculate(input, Year.now().getValue());
    }

    /**
     * 指定评估基准年（比赛用 2025 年数据检测时可传 2025）。
     * 管龄、最近改造年份折算都以该年为基准；非法年份回退当前年。
     */
    public Map<String, Object> calculate(Map<String, Object> input, Integer referenceYear) {
        return calculate(input, referenceYear, 0);
    }

    /**
     * 追加“近 90 天完工维修次数”（P1-4）：计入历史事故因子，
     * 使闭环工单完工后重算能反映最近一次实际故障。
     */
    public Map<String, Object> calculate(Map<String, Object> input, Integer referenceYear, Integer recentRepairs90d) {
        return calculate(input, referenceYear, recentRepairs90d, RiskRuleConfig.defaults());
    }

    /**
     * 指定规则配置版本（P1-6 L2 规则配置）：因子权重与等级线可配置，
     * 变更影响预演时传入候选配置，正式评分传当前生效版本。
     */
    public Map<String, Object> calculate(Map<String, Object> input, Integer referenceYear,
                                         Integer recentRepairs90d, RiskRuleConfig config) {
        Map<String, Object> values = input == null ? Map.of() : input;
        Distributions population = distributions();
        return calculateValues(values, population, normalizeYear(referenceYear), recentRepairs90d,
                config == null ? RiskRuleConfig.defaults() : config);
    }

    public Map<String, Object> calculateSourceJson(String json) {
        return calculateSourceJson(json, null, null);
    }

    /** 带上库里 install_year 的版本，保证管龄按当前年份动态计算。 */
    public Map<String, Object> calculateSourceJson(String json, Object installYear) {
        return calculateSourceJson(json, installYear, null);
    }

    /** 指定基准年版本：比赛用 2025 年数据回放时传入 2025。 */
    public Map<String, Object> calculateSourceJson(String json, Object installYear, Integer referenceYear) {
        return calculateSourceJson(json, installYear, referenceYear, 0);
    }

    /** 追加“近 90 天完工维修次数”的版本（P1-4 完工重算）。 */
    public Map<String, Object> calculateSourceJson(String json, Object installYear,
                                                   Integer referenceYear, Integer recentRepairs90d) {
        return calculateSourceJson(json, installYear, referenceYear, recentRepairs90d, RiskRuleConfig.defaults());
    }

    /** 指定规则配置版本的 source_json 入口（P1-6 预演用）。 */
    public Map<String, Object> calculateSourceJson(String json, Object installYear, Integer referenceYear,
                                                   Integer recentRepairs90d, RiskRuleConfig config) {
        try {
            Map<String, Object> values = objectMapper.readValue(json, new TypeReference<>() {});
            if (installYear != null) {
                values.put("installYear", installYear);
            }
            return calculate(values, referenceYear, recentRepairs90d, config);
        } catch (IOException e) {
            throw new IllegalArgumentException("管段属性数据格式无效", e);
        }
    }

    private static int normalizeYear(Integer referenceYear) {
        int current = Year.now().getValue();
        if (referenceYear == null || referenceYear < 2000 || referenceYear > 2100) {
            return current;
        }
        return referenceYear;
    }

    private Map<String, Object> calculateValues(Map<String, Object> v, Distributions population,
                                                int currentYear, Integer recentRepairs90d,
                                                RiskRuleConfig config) {

        List<Map<String, Object>> basic = new ArrayList<>();
        Integer installYear = intValue(value(v, "installYear", "JSNF"));
        Double age;
        boolean ageEstimated = false;
        if (installYear != null && installYear >= 1900 && installYear <= currentYear) {
            age = (double) (currentYear - installYear);
        } else {
            age = number(value(v, "ageYears", "PIPEAGE"));
            ageEstimated = age != null;
        }
        double ageMax = FactorRegistry.get("age").maxScore();
        add(basic, "age", age == null ? FactorRegistry.get("age").missingScore()
                        : clamp(age, 0, 60) / 60 * ageMax,
                age == null ? "缺失按 " + FactorRegistry.get("age").missingScore() + " 分"
                        : "min(管龄, 60) ÷ 60 × 满分（当前配置 " + config.maxScore("age") + " 分，管龄按 " + currentYear + " 年动态计算）",
                config);

        String material = text(value(v, "material", "CZ"));
        double materialScore = materialScore(material);
        add(basic, "material", materialScore,
                material.isBlank() ? "未提供，按中性档计分" : "按管材类别对应规则计分", config);
        Double diameter = number(value(v, "diameterMm", "GJ"));
        double diameterScore = diameter == null ? 2 : diameter <= 300 ? 4 : diameter <= 500 ? 3.5
                : diameter <= 800 ? 2.5 : diameter <= 1000 ? 2 : 1.5;
        add(basic, "diameter", diameterScore, diameter == null ? "缺失按 2 分" : "按管径分档计分", config);

        String joint = text(value(v, "jointType", "JOINTT"));
        double jointScore = jointScore(joint);
        add(basic, "joint", jointScore, joint.isBlank() ? "未提供，按中性档计分" : "按接口形式对应规则计分", config);
        String install = text(value(v, "installType", "INSTYPE"));
        double installScore = installScore(install);
        add(basic, "install", installScore, install.isBlank() ? "未提供，按中性档计分" : "按敷设方式对应规则计分", config);
        Double groundwater = number(value(v, "groundwaterLevelM", "GWLEV"));
        double groundwaterScore = groundwater == null ? 2 : clamp((8 - groundwater) / 8, 0, 1) * 2;
        add(basic, "groundwater", groundwaterScore,
                groundwater == null ? "缺失按 2 分" : "max(0, (8 − 水位) ÷ 8) × 2", config);

        List<Map<String, Object>> hydraulic = new ArrayList<>();
        Double pressure = number(value(v, "pressureMpa", "PRESS"));
        double pressureScore = pressure == null ? 6 : pressure <= 0.25 ? 2
                : pressure >= 0.55 ? 10 : 2 + (pressure - 0.25) / 0.30 * 8;
        add(hydraulic, "pressure", pressureScore,
                pressure == null ? "缺失按 6 分" : "≤0.25 MPa 为 2 分，≥0.55 MPa 为 10 分，区间线性插值", config);
        String operation = text(value(v, "operationStatus", "OPSST"));
        double operationScore = operation.contains("异常") ? 6 : operation.contains("偏高") ? 4
                : operation.contains("正常") ? 1.5 : 2;
        add(hydraulic, "operation", operationScore, operation.isBlank() ? "缺失按 2 分" : "正常 1.5、偏高 4、异常 6 分", config);
        Double velocity = number(value(v, "velocityMs", "VELOC"));
        double velocityPercentile = percentile(population.velocity(), velocity);
        add(hydraulic, "velocity", velocity == null ? 2 : velocityPercentile * 5,
                velocity == null ? "缺失按 2 分" : "在当前管段总体中的经验百分位 × 5（" + percent(velocityPercentile) + "）", config);
        Double flow = number(value(v, "flowLps", "FLOW"));
        double flowPercentile = percentile(population.flow(), flow);
        add(hydraulic, "flow", flow == null ? 2 : flowPercentile * 4,
                flow == null ? "缺失按 2 分" : "在当前管段总体中的经验百分位 × 4（" + percent(flowPercentile) + "）", config);

        List<Map<String, Object>> operations = new ArrayList<>();
        Double accidents = number(value(v, "accidentCount", "ACCID"));
        int recentRepairs = recentRepairs90d == null ? 0 : Math.max(0, recentRepairs90d);
        double occurrences = (accidents == null ? 0 : accidents) + recentRepairs;
        double accidentScore = occurrences <= 0 ? 1 : occurrences < 2 ? 7 : 10;
        String accidentBasis;
        if (occurrences <= 0) {
            accidentBasis = accidents == null ? "缺失按 1 分" : "0 次 1 分、1 次 7 分、2 次及以上 10 分";
        } else {
            accidentBasis = "0 次 1 分、1 次 7 分、2 次及以上 10 分"
                    + (recentRepairs > 0 ? "（含近 90 天完工维修 " + recentRepairs + " 次）" : "");
        }
        add(operations, "accidents", accidentScore, accidentBasis, config);
        Double inspections = number(value(v, "inspectionPerYear", "INSPF"));
        double inspectionScore = inspections == null ? 0 : clamp((16 - inspections) / 16, 0, 1) * 5;
        add(operations, "inspections", inspectionScore,
                inspections == null ? "缺失按 0 分" : "max(0, (16 − 年巡检次数) ÷ 16) × 5；按评分表拟合校准", config);
        Double repairs = number(value(v, "majorRepairs", "REPCO2"));
        double repairScore = repairs == null ? 0 : clamp(repairs / 3, 0, 1) * 5;
        add(operations, "repairs", repairScore,
                repairs == null ? "缺失按 0 分" : "min(大修次数 ÷ 3, 1) × 5；按评分表拟合校准", config);
        Double renovationYear = number(value(v, "lastRenovationYear", "RENYR"));
        double renovationScore = renovationYear == null || renovationYear == 0 ? 3
                : clamp((currentYear - renovationYear) / 35, 0, 1) * 5;
        add(operations, "renovation", renovationScore,
                renovationYear == null || renovationYear == 0 ? "缺失或为 0 时按 3 分"
                        : "以 " + currentYear + " 为动态基准年折算；系数按评分表拟合校准", config);

        List<Map<String, Object>> environment = new ArrayList<>();
        String geo = text(value(v, "geo", "GEO"));
        double geoScore = geo.contains("回填") ? 6 : geo.contains("软") ? 5 : geo.contains("砂") ? 3.5
                : geo.contains("黏") || geo.contains("粘") ? 3 : geo.contains("岩") ? 1.5 : 3;
        add(environment, "geo", geoScore, geo.isBlank() ? "未提供，按中性档计分" : "回填土 6、软土 5、砂土 3.5、黏土 3、岩石 1.5 分", config);
        String traffic = text(value(v, "traffic", "TRAF"));
        double trafficScore = traffic.contains("重") || traffic.contains("高") ? 6
                : traffic.contains("中") ? 4 : traffic.contains("轻") || traffic.contains("低") ? 2 : 4;
        add(environment, "traffic", trafficScore, traffic.isBlank() ? "未提供，按中档计分" : "重 6、中 4、轻 2 分", config);
        String density = text(value(v, "buildingDensity", "BLDENS"));
        double densityScore = density.contains("高") ? 4 : density.contains("低") ? 1 : 2.5;
        add(environment, "density", densityScore, density.isBlank() ? "未提供，按中档计分" : "高 4、中 2.5、低 1 分", config);
        String road = text(value(v, "roadType", "RDTYPE"));
        double roadScore = road.contains("主干") ? 2 : road.contains("次干") ? 1.5 : road.contains("支路") ? 1 : 1.5;
        add(environment, "road", roadScore, road.isBlank() ? "未提供，按中间档计分" : "主干道 2、次干道 1.5、支路 1 分", config);
        add(environment, "earthquake", 2, "区域设防烈度按 Ⅶ 度基准计满分；源数据未提供实测烈度", config);

        Map<String, Object> components = new LinkedHashMap<>();
        components.put("basic", group(basic, config.dimensionMax(FactorRegistry.BASIC)));
        components.put("hydraulic", group(hydraulic, config.dimensionMax(FactorRegistry.HYDRAULIC)));
        components.put("operations", group(operations, config.dimensionMax(FactorRegistry.OPERATIONS)));
        components.put("environment", group(environment, config.dimensionMax(FactorRegistry.ENVIRONMENT)));
        double total = groupScore(basic) + groupScore(hydraulic) + groupScore(operations) + groupScore(environment);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("method", "A05 四维单管规则试算（融合校准版）");
        result.put("totalScore", round(total));
        result.put("level", config.levelOf(total));
        result.put("levelColor", config.levelColorOf(total));
        result.put("ruleConfigVersion", config.version());
        result.put("currentYear", currentYear);
        result.put("referenceYear", currentYear);
        result.put("installYear", installYear);
        result.put("ageYears", age == null ? null : round(age));
        result.put("ageEstimated", ageEstimated);
        result.put("recentRepairs90d", recentRepairs);
        result.put("components", components);
        result.put("populationPipes", Math.max(population.velocity().size(), population.flow().size()));
        result.put("calibrationNote", "运维子项系数按所给风险评分表拟合；同表内运维分 MAE 约由 0.453 降至 0.036。该结果是样本内复现度，不代表未来预测准确率。");
        result.put("limitations", List.of(
                "规则分不是爆管概率或下一年预测；历史事故次数会影响运维规则分。",
                "流速、流量百分位按当前导入的管段总体计算；缺项按各因子的默认规则计分。",
                "环境地震基准项按 Ⅶ 度设定，源数据没有实测烈度字段。"));
        return result;
    }

    private Distributions distributions() {
        Distributions current = distributions;
        if (current != null) return current;
        synchronized (this) {
            if (distributions == null) {
                List<Double> velocity = jdbc.queryForList(
                        "SELECT velocity_ms FROM risk_pipe WHERE velocity_ms IS NOT NULL ORDER BY velocity_ms", Double.class);
                List<Double> flow = jdbc.queryForList(
                        "SELECT flow_lps FROM risk_pipe WHERE flow_lps IS NOT NULL ORDER BY flow_lps", Double.class);
                distributions = new Distributions(List.copyOf(velocity), List.copyOf(flow));
            }
            return distributions;
        }
    }

    private static Object value(Map<String, Object> input, String apiKey, String sourceKey) {
        return input.containsKey(apiKey) ? input.get(apiKey) : input.get(sourceKey);
    }

    private static Double number(Object value) {
        if (value instanceof Number n) return n.doubleValue();
        if (value == null) return null;
        try {
            String text = String.valueOf(value).trim();
            return text.isEmpty() ? null : Double.parseDouble(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer intValue(Object value) {
        Double d = number(value);
        return d == null ? null : (int) Math.round(d);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static double materialScore(String value) {
        String s = value.toLowerCase(Locale.ROOT);
        if (s.contains("自应力") || s.contains("预应力") || s.contains("混凝土")) return 7.5;
        if (s.contains("球墨")) return 3;
        if (s.contains("铸铁")) return 8;
        if (s.contains("钢")) return 5;
        if (s.contains("金属")) return 5;
        if (s.contains("pe") || s.contains("upvc") || s.contains("聚乙烯") || s.contains("聚氯乙烯")) return 2;
        return 5;
    }

    private static double jointScore(String value) {
        if (value.contains("承插")) return 4;
        if (value.contains("柔性")) return 2.5;
        if (value.contains("焊")) return 2;
        if (value.contains("热熔") || value.contains("粘接")) return 1.5;
        return 2.5;
    }

    private static double installScore(String value) {
        if (value.contains("架空") || value.contains("桥跨")) return 2;
        if (value.contains("管沟")) return 1.5;
        if (value.contains("顶管")) return 1;
        if (value.contains("直埋")) return 0.8;
        return 1;
    }

    private static double percentile(List<Double> sorted, Double value) {
        if (value == null || sorted.isEmpty()) return 0.5;
        int lower = lowerBound(sorted, value);
        int upper = upperBound(sorted, value);
        if (sorted.size() == 1) return 0.5;
        return clamp((lower + upper - 1) / 2.0 / (sorted.size() - 1), 0, 1);
    }

    private static int lowerBound(List<Double> values, double target) {
        int low = 0, high = values.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (values.get(mid) < target) low = mid + 1; else high = mid;
        }
        return low;
    }

    private static int upperBound(List<Double> values, double target) {
        int low = 0, high = values.size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (values.get(mid) <= target) low = mid + 1; else high = mid;
        }
        return low;
    }

    private static Map<String, Object> group(List<Map<String, Object>> factors, double max) {
        return Map.of("score", round(groupScore(factors)), "maxScore", round(max), "factors", factors);
    }

    private static double groupScore(List<Map<String, Object>> factors) {
        return factors.stream().mapToDouble(factor -> ((Number) factor.get("score")).doubleValue()).sum();
    }

    /**
     * 因子满分、展示名、规则编号、来源全部来自 {@link FactorRegistry}；
     * 实际得分按配置权重等比缩放（P1-6）：raw / 默认满分 × 配置满分。
     */
    private static void add(List<Map<String, Object>> factors, String key, double score, String basis,
                            RiskRuleConfig config) {
        FactorRegistry.FactorDefinition def = FactorRegistry.get(key);
        double configuredMax = config.maxScore(key);
        double raw = clamp(score, 0, def.maxScore());
        double scaled = def.maxScore() <= 0 ? 0 : raw / def.maxScore() * configuredMax;
        Map<String, Object> factor = new LinkedHashMap<>();
        factor.put("key", key);
        factor.put("name", def.label());
        factor.put("score", round(clamp(scaled, 0, configuredMax)));
        factor.put("maxScore", round(configuredMax));
        factor.put("basis", basis);
        factor.put("ruleCode", def.ruleCode());
        factor.put("sourceDoc", def.sourceDoc());
        factors.add(factor);
    }

    private static String percent(double value) {
        return String.format(Locale.ROOT, "%.1f%%", value * 100);
    }

    private static double clamp(double value, double min, double max) {
        return Math.min(max, Math.max(min, value));
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    static double roundPublic(double value) {
        return round(value);
    }

    private record Distributions(List<Double> velocity, List<Double> flow) {}
}