package com.waternet.backend.risk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 因子元数据唯一真源（改进设计 D1）。
 *
 * <p>评分、根因、解释三处全部按 {@code key} 从这里取满分、展示名、规则编号与来源，
 * 禁止再出现任何字面量满分或按中文名做匹配。</p>
 */
public final class FactorRegistry {

    public record FactorDefinition(
            String key,
            String dimension,
            String label,
            double maxScore,
            double missingScore,
            String formula,
            String explanation,
            String ruleCode,
            String sourceDoc) {
    }

    public static final String BASIC = "basic";
    public static final String HYDRAULIC = "hydraulic";
    public static final String OPERATIONS = "operations";
    public static final String ENVIRONMENT = "environment";

    private static final List<FactorDefinition> ALL;
    private static final Map<String, FactorDefinition> BY_KEY;

    static {
        List<FactorDefinition> list = new ArrayList<>();

        // 基础属性 30 分
        list.add(new FactorDefinition("age", BASIC, "管龄", 10, 1,
                "管龄(年)/60 线性归一，超过 60 年按上限计满分",
                "管龄越大，腐蚀与疲劳累积越充分，是爆管的首要结构性因素。",
                "KB-AGE-60", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("material", BASIC, "管材", 8, 5,
                "灰口铸铁 8 / 球墨铸铁 4 / 钢管 5 / PE 2 / 其他 5（按经验表取分）",
                "灰口铸铁与老旧钢管脆性大，抗变形与抗腐蚀能力弱。",
                "KB-MAT-CI", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("diameter", BASIC, "管径", 4, 2,
                "小口径(≤300)取高分，口径越大抗风险能力越强",
                "小口径管道壁厚薄、冗余低，受外载与压力波动影响更明显。",
                "KB-DIA-300", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("joint", BASIC, "接口形式", 4, 2.5,
                "刚性/铅口接口取高分，柔性接口取低分",
                "刚性接口在差异沉降下易开裂，是漏损高发部位。",
                "KB-JOINT-CI", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("install", BASIC, "敷设方式", 2, 1,
                "直埋取 2 / 综合管廊取 0.5 / 其他 1",
                "直接埋地缺少保护，易受土壤腐蚀与地面荷载直接作用。",
                "KB-INST", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("groundwater", BASIC, "地下水位", 2, 2,
                "按地下水位埋深分级，埋深越浅风险越高",
                "高地下水位加剧土壤腐蚀与不均匀沉降，提升金属管道外腐蚀速率。",
                "KB-GW-8", "项目经验规则（系数非规范原文，待业务复核）"));

        // 水力工况 25 分
        list.add(new FactorDefinition("pressure", HYDRAULIC, "运行压力", 10, 6,
                "压力(MPa)/0.8 归一，超过 0.8MPa 按上限计",
                "长期高压力运行会加速管体疲劳与接口渗漏。",
                "KB-PRESS-55", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("operation", HYDRAULIC, "运行状态", 6, 2,
                "正常 2 / 降压 3 / 频繁启停 4 / 超压 6",
                "频繁启停与超压带来的压力波动是爆管的直接诱因。",
                "KB-OPS", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("velocity", HYDRAULIC, "流速", 5, 2,
                "流速(m/s)按 0~2.5 线性归一，超过 2.5 按上限计",
                "流速过高加剧冲刷与气蚀，长期作用削弱管壁。",
                "KB-VEL", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("flow", HYDRAULIC, "流量", 4, 2,
                "管道流量按设计能力占比归一，越接近满负荷风险越高",
                "高负荷运行使管道缺乏检修窗口，故障影响面更大。",
                "KB-FLOW", "项目经验规则（系数非规范原文，待业务复核）"));

        // 运维记录 25 分
        list.add(new FactorDefinition("accidents", OPERATIONS, "历史事故次数", 10, 1,
                "近 5 年爆管/漏水次数 ×2，上限 10",
                "历史事故是未来爆管最强的统计预测因子之一。",
                "KB-ACC-2", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("inspections", OPERATIONS, "年巡检频次", 5, 0,
                "年巡检次数越少得分越高，≥12 次记 0 分",
                "巡检不足会延迟发现早期渗漏与第三方施工破坏。",
                "KB-INSP-16", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("repairs", OPERATIONS, "大修次数", 5, 0,
                "近 5 年大修次数 ×2.5，上限 5",
                "反复大修说明该管段已进入故障多发期。",
                "KB-REP-3", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("renovation", OPERATIONS, "最近改造年份", 5, 3,
                "距上次改造年份越久得分越高，超过 35 年记满分",
                "长期未改造的管段缺少更新，材质与接口老化明显。",
                "KB-REN-35", "项目经验规则（系数非规范原文，待业务复核）"));

        // 环境条件 20 分
        list.add(new FactorDefinition("geo", ENVIRONMENT, "地质条件", 6, 3,
                "软土/回填土/砂层等不利地质取高分",
                "不良地质导致管道基础不均匀沉降，接口与管体易受损。",
                "KB-GEO", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("traffic", ENVIRONMENT, "交通荷载", 6, 4,
                "重载/主干道取高分，越靠近重车通行区域得分越高",
                "重载车辆反复作用会放大管顶动载，诱发疲劳开裂。",
                "KB-TRAF", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("density", ENVIRONMENT, "建筑密度", 4, 2.5,
                "建筑密度越高得分越高",
                "高密度建成区施工扰动频繁，且故障抢修影响面大。",
                "KB-BLD", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("road", ENVIRONMENT, "道路等级", 2, 1.5,
                "快速路/主干路取 2，次干路 1.5，支路 1",
                "高等级道路下管道维修成本与交通影响更大，需优先关注。",
                "KB-ROAD", "项目经验规则（系数非规范原文，待业务复核）"));
        list.add(new FactorDefinition("earthquake", ENVIRONMENT, "地震设防基准项", 2, 2,
                "区域设防烈度达到 Ⅶ 度记 2 分，低于 Ⅶ 度记 0 分",
                "高设防烈度区域需将抗震能力纳入结构性风险评估。",
                "KB-SEIS-7", "项目经验规则（系数非规范原文，待业务复核）"));

        ALL = Collections.unmodifiableList(list);
        Map<String, FactorDefinition> map = new LinkedHashMap<>();
        for (FactorDefinition def : list) {
            map.put(def.key(), def);
        }
        BY_KEY = Collections.unmodifiableMap(map);
    }

    private FactorRegistry() {
    }

    public static List<FactorDefinition> all() {
        return ALL;
    }

    public static Optional<FactorDefinition> find(String key) {
        return Optional.ofNullable(BY_KEY.get(key));
    }

    public static FactorDefinition get(String key) {
        FactorDefinition def = BY_KEY.get(key);
        if (def == null) {
            throw new IllegalArgumentException("未知因子: " + key);
        }
        return def;
    }

    public static List<FactorDefinition> byDimension(String dimension) {
        List<FactorDefinition> result = new ArrayList<>();
        for (FactorDefinition def : ALL) {
            if (def.dimension().equals(dimension)) {
                result.add(def);
            }
        }
        return result;
    }

    /** 维度满分 = 该维度所有因子满分之和，避免再写死 30/25/25/20。 */
    public static double dimensionMax(String dimension) {
        double sum = 0;
        for (FactorDefinition def : byDimension(dimension)) {
            sum += def.maxScore();
        }
        return sum;
    }

    /** 全量满分，用于一致性校验与置信度分母。 */
    public static double totalMax() {
        double sum = 0;
        for (FactorDefinition def : ALL) {
            sum += def.maxScore();
        }
        return sum;
    }
}