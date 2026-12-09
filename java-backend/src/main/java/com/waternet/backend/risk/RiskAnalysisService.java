package com.waternet.backend.risk;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.entity.RepairOrder;
import com.waternet.backend.risk.kb.KbRule;
import com.waternet.backend.risk.kb.KbRuleService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.Year;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 风险根因分析 + 决策建议。
 *
 * <p>输入：{@link RiskScoringService#calculate(java.util.Map)} 的返回（含 components 各子项明细）。
 * 输出：
 * <ul>
 *   <li>{@link #riskRootCauses(Map)} — 列出"超过该项满分 60%"的高贡献子项</li>
 *   <li>{@link #decisionAdvice(Map, Map)} — 单条管段的可操作建议（多因素交叉）</li>
 * </ul>
 *
 * <p>满分、展示名、规则编号与来源统一来自 {@link FactorRegistry}，不再维护第二份 ITEM_MAX；
 * 年份按当前年动态计算（改进设计 D1/D2/P0-4）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RiskAnalysisService {

    /** 高贡献阈值比例：超过该项满分 * RISK_RATIO 才算风险点。 */
    private static final double RISK_RATIO = 0.6;

    private final RiskScoringService scoring;
    private final KbRuleService kbRules;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbc;

    // ── 公开 API ────────────────────────────────────────────────

    /**
     * 从评分结果的 components 中找出"贡献最高"的子项。
     * 判定：该项得分 / 该项满分 &gt;= {@value #RISK_RATIO}。
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> riskRootCauses(Map<String, Object> scoreResult) {
        if (scoreResult == null) return List.of();
        Map<String, Object> components = (Map<String, Object>) scoreResult.get("components");
        if (components == null) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Object> e : components.entrySet()) {
            String dimension = dimensionLabel(e.getKey());
            Map<String, Object> group = (Map<String, Object>) e.getValue();
            List<Map<String, Object>> factors = (List<Map<String, Object>>) group.get("factors");
            if (factors == null) continue;
            for (Map<String, Object> factor : factors) {
                String key = asString(factor.get("key"));
                Double score = asDouble(factor.get("score"));
                if (key == null || score == null) continue;
                FactorRegistry.FactorDefinition def = FactorRegistry.find(key).orElse(null);
                Double maxScore = asDouble(factor.get("maxScore"));
                if (def == null || maxScore == null || maxScore <= 0) continue;
                // 满分取评分结果里实际生效的配置权重（P1-6），不再用内置常量
                double ratio = score / maxScore;
                if (ratio >= RISK_RATIO) {
                    Map<String, Object> point = new LinkedHashMap<>();
                    point.put("dimension", dimension);
                    point.put("key", key);
                    point.put("item", def.label());
                    point.put("score", round(score));
                    point.put("max", round(maxScore));
                    point.put("ratio", round(ratio));
                    point.put("ruleCode", def.ruleCode());
                    point.put("source", def.sourceDoc());
                    point.put("note", asString(factor.get("basis")));
                    out.add(point);
                }
            }
        }
        // 按 ratio 降序，相同时按 score 降序
        out.sort((a, b) -> {
            double ra = ((Number) a.get("ratio")).doubleValue();
            double rb = ((Number) b.get("ratio")).doubleValue();
            if (ra != rb) return Double.compare(rb, ra);
            double sa = ((Number) a.get("score")).doubleValue();
            double sb = ((Number) b.get("score")).doubleValue();
            return Double.compare(sb, sa);
        });
        return out;
    }

    /**
     * 单条管段的可操作建议：基础等级建议 + 机理/动作清单 + 多因素交叉。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> decisionAdvice(Map<String, Object> scoreResult, Map<String, Object> row) {
        String level = scoreResult == null ? "低风险" : asString(scoreResult.get("level"));
        if (level == null || level.isEmpty()) level = "低风险";
        Map<String, Object> base = levelAdvice(level);
        Map<String, Double> flat = flatScores(scoreResult);
        if (row == null) row = Map.of();

        List<String> mechanism = new ArrayList<>();
        List<String> actions = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        lines.addAll(explainBasic(row, flat));
        lines.addAll(explainHydro(row, flat));
        lines.addAll(explainOps(row, flat));
        lines.addAll(explainEnv(row, flat));

        for (String line : lines) {
            int dot = line.indexOf("。");
            if (dot >= 0) {
                mechanism.add(line.substring(0, dot + 1).trim());
                String tail = line.substring(dot + 1).trim();
                if (!tail.isEmpty()) actions.add(tail);
            } else {
                mechanism.add(line);
            }
        }

        List<String> triggers = explainCombinations(row, level);

        String priority = asString(base.get("priority"));
        Object review = base.get("review");

        // ── 知识库规则（P1-7/P1-8）：唯一动作来源，命中多条时首选 + 备选 ──
        String material = normalizeMaterial(row.get("CZ"));
        Double age = ageOf(row, scoreResult);
        List<KbRule> matched = kbRules.matchPublished(material, age);
        List<Map<String, Object>> actionItems = new ArrayList<>();
        List<Map<String, Object>> evidence = new ArrayList<>();
        List<String> ruleIds = new ArrayList<>();
        for (KbRule rule : matched) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("ruleId", rule.ruleId());
            item.put("actionCode", rule.actionCode());
            item.put("actionLabel", rule.actionLabel());
            item.put("levelHint", rule.levelHint());
            item.put("windowHours", rule.windowHours());
            item.put("reviewDays", rule.reviewDays());
            item.put("ownerRole", rule.ownerRole());
            item.put("costLevel", rule.costLevel());
            item.put("shutdown", rule.shutdown());
            item.put("sourceId", rule.sourceId());
            item.put("sourceTitle", rule.sourceTitle());
            item.put("evidence", rule.renderEvidence(age == null ? 0 : age, material));
            item.put("preferred", actionItems.isEmpty());
            actionItems.add(item);

            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("ruleId", rule.ruleId());
            ev.put("sourceId", rule.sourceId());
            ev.put("sourceTitle", rule.sourceTitle());
            ev.put("observed", material + " 管龄 " + (age == null ? "未知" : Math.round(age) + " 年"));
            ev.put("threshold", rule.ageRangeText());
            ev.put("note", rule.renderEvidence(age == null ? 0 : age, material));
            evidence.add(ev);
            ruleIds.add(rule.ruleId());
        }
        // 校验层：动作码必须在白名单内且必须有 rule_id，否则剔除（LLM 措辞也不得新增动作）
        int beforeValidate = actionItems.size();
        actionItems.removeIf(item -> !KbRuleService.ACTIONS.containsKey(asString(item.get("actionCode")))
                || asString(item.get("ruleId")) == null);
        if (actionItems.size() != beforeValidate) {
            log.warn("建议校验层剔除了 {} 条非法动作（管段属性材质 {}）", beforeValidate - actionItems.size(), material);
        }
        ruleIds.clear();
        for (Map<String, Object> item : actionItems) {
            ruleIds.add(asString(item.get("ruleId")));
        }
        evidence.removeIf(ev -> !ruleIds.contains(asString(ev.get("ruleId"))));
        for (Map<String, Object> item : actionItems) {
            String label = asString(item.get("actionLabel"));
            if (label != null && !actions.contains(label)) {
                actions.add(label);
            }
        }

        if (!actionItems.isEmpty()) {
            Map<String, Object> preferred = actionItems.get(0);
            String levelHint = asString(preferred.get("levelHint"));
            if (levelHint != null) {
                priority = levelHint;
            }
            Object reviewDays = preferred.get("reviewDays");
            if (reviewDays != null) {
                StringBuilder text = new StringBuilder(reviewDays + " 日内复查");
                if (preferred.get("ownerRole") != null) {
                    text.append("，责任：").append(preferred.get("ownerRole"));
                }
                text.append("（").append(preferred.get("ruleId")).append("）");
                review = text.toString();
            }
        }
        if ("高风险".equals(level) && !triggers.isEmpty()) {
            priority = "P0";
        }

        String summary;
        if (!actionItems.isEmpty()) {
            Map<String, Object> preferred = actionItems.get(0);
            summary = (mechanism.isEmpty() ? "" : "首要风险：" + mechanism.get(0) + " ")
                    + "建议动作：" + preferred.get("actionLabel") + "（" + preferred.get("ruleId") + "）";
        } else if (!mechanism.isEmpty()) {
            summary = "首要风险：" + mechanism.get(0) + " 未命中知识库规则，按等级模板执行。";
        } else {
            summary = "未识别出显著高贡献子项，按既定巡检周期跟进即可。";
        }

        Map<String, Object> dataQuality = dataQuality(scoreResult);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("level", level);
        result.put("priority", priority);
        result.put("action", base.get("action"));
        result.put("review", review);
        result.put("reviewDays", actionItems.isEmpty() ? null : actionItems.get(0).get("reviewDays"));
        result.put("windowHours", actionItems.isEmpty() ? null : actionItems.get(0).get("windowHours"));
        result.put("ownerRole", actionItems.isEmpty() ? null : actionItems.get(0).get("ownerRole"));
        result.put("mechanism", mechanism);
        result.put("actions", actions);
        result.put("triggers", triggers);
        result.put("summary", summary);
        result.put("actionItems", actionItems);
        result.put("evidence", evidence);
        result.put("ruleIds", ruleIds);
        result.put("kbVersion", kbRules.kbVersion());
        result.put("confidence", dataQuality.get("confidence"));
        result.put("dataQuality", dataQuality);
        result.put("generatedAt", LocalDateTime.now().toString());
        if (matched.isEmpty()) {
            result.put("ruleMiss", true);
            result.put("ruleMissReason", material == null
                    ? "管材无法归入 灰口铸铁/球墨铸铁/钢管/PE 四类，未匹配知识库"
                    : "管龄缺失或未命中已生效规则（" + material + "）");
        }
        return result;
    }

    /** 单条管段建议：直接吃导入时的 source_attributes JSON，保证风险页/工单页/告警快照同一份口径。 */
    public Map<String, Object> decisionAdviceFromSourceJson(String json, Map<String, Object> scoreResult) {
        Map<String, Object> row = Map.of();
        if (json != null && !json.isBlank()) {
            try {
                row = objectMapper.readValue(json, new TypeReference<>() {
                });
            } catch (IOException e) {
                log.warn("source_attributes 解析失败，建议降级为等级模板: {}", e.getMessage());
            }
        }
        return decisionAdvice(scoreResult, row);
    }

    /**
     * 单工单建议：取工单候选管段第一段，调用风险评分 + 决策建议。
     * 用于 RepairOrderController 暴露的维修建议接口。
     */
    public Map<String, Object> adviceForOrder(UUID orderIdCandidate, String candidatePipeNo) {
        // 简化：直接基于 candidatePipeNo 计算评分 + 建议
        // 如需包含工单自身告警字段，可在此处融合
        try {
            Map<String, Object> sourceAttrs = lookupPipeSourceAttributes(candidatePipeNo);
            if (sourceAttrs == null || sourceAttrs.isEmpty()) {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("available", false);
                empty.put("reason", "未找到候选管段 " + candidatePipeNo + " 的属性数据");
                empty.put("level", "中风险");
                empty.put("priority", "P2");
                empty.put("action", "纳入下月计划性检修");
                empty.put("review", "60 日内常规巡检，留意关联指标变化");
                empty.put("mechanism", List.of());
                empty.put("actions", List.of());
                empty.put("triggers", List.of());
                empty.put("summary", "候选管段属性缺失，建议结合现场排查结果再做决策。");
                return empty;
            }
            Map<String, Object> score = scoring.calculateSourceJson(toJson(sourceAttrs));
            Map<String, Object> advice = decisionAdvice(score, sourceAttrs);
            advice.put("available", true);
            advice.put("pipeNo", candidatePipeNo);
            advice.put("totalScore", score.get("totalScore"));
            advice.put("level", advice.get("level"));
            advice.put("riskPoints", riskRootCauses(score));
            return advice;
        } catch (Exception e) {
            log.warn("工单 {} 维修建议计算失败：{}", orderIdCandidate, e.getMessage());
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("available", false);
            fallback.put("reason", "建议服务暂时不可用：" + e.getMessage());
            fallback.put("level", "中风险");
            fallback.put("priority", "P2");
            fallback.put("action", "按既有巡检计划处置");
            fallback.put("review", "60 日内常规巡检");
            fallback.put("mechanism", List.of());
            fallback.put("actions", List.of());
            fallback.put("triggers", List.of());
            fallback.put("summary", "建议服务降级，建议人工结合现场排查结果决策。");
            return fallback;
        }
    }

    /**
     * 建议快照（P1-9）：建单/派单时落库，保证事后仍能看到当时的规则与动作。
     * 管段属性缺失时返回 null，不阻塞建单。
     */
    public Map<String, Object> adviceSnapshot(String pipeNo) {
        if (pipeNo == null || pipeNo.isBlank()) return null;
        Map<String, Object> sourceAttrs = lookupPipeSourceAttributes(pipeNo);
        if (sourceAttrs.isEmpty()) return null;
        Map<String, Object> score = scoring.calculateSourceJson(toJson(sourceAttrs));
        Map<String, Object> advice = decisionAdvice(score, sourceAttrs);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("pipeNo", pipeNo);
        snapshot.put("generatedAt", LocalDateTime.now().toString());
        snapshot.put("kbVersion", advice.get("kbVersion"));
        snapshot.put("ruleIds", advice.get("ruleIds"));
        snapshot.put("totalScore", score.get("totalScore"));
        snapshot.put("level", score.get("level"));
        snapshot.put("priority", advice.get("priority"));
        snapshot.put("summary", advice.get("summary"));
        snapshot.put("actionItems", advice.get("actionItems"));
        snapshot.put("evidence", advice.get("evidence"));
        snapshot.put("confidence", advice.get("confidence"));
        snapshot.put("dataQuality", advice.get("dataQuality"));
        return snapshot;
    }

    /** 把建议快照写入工单实体（建单/派单共用），失败只记日志，不影响主流程。 */
    public void applyAdviceSnapshot(RepairOrder order) {
        if (order == null || order.getPipeNo() == null || order.getPipeNo().isBlank()) return;
        try {
            Map<String, Object> snapshot = adviceSnapshot(order.getPipeNo());
            if (snapshot == null || snapshot.isEmpty()) return;
            order.setAdviceSnapshot(objectMapper.writeValueAsString(snapshot));
            Object kbVersion = snapshot.get("kbVersion");
            if (kbVersion instanceof Number number) {
                order.setAdviceKbVersion(number.intValue());
            }
            order.setAdviceGeneratedAt(LocalDateTime.now());
        } catch (Exception ex) {
            log.warn("工单建议快照生成失败（不影响建单）: pipeNo={}, err={}", order.getPipeNo(), ex.getMessage());
        }
    }

    // ── 内部：材质归一与数据完整度 ──────────────────────────────

    /** 把源数据中的管材写法归一到知识库的 4 类；无法归类返回 null。 */
    static String normalizeMaterial(Object czRaw) {
        String cz = toStr(czRaw);
        if (cz == null) return null;
        String upper = cz.toUpperCase(Locale.ROOT);
        if (cz.contains("球墨")) return "球墨铸铁";
        if (cz.contains("铸铁") || cz.contains("自应力")) return "灰口铸铁";
        if (cz.contains("钢") || cz.contains("金属")) return "钢管";
        if (upper.contains("PE") || upper.contains("UPVC") || upper.contains("PVC")
                || cz.contains("聚乙烯") || cz.contains("聚氯乙烯") || cz.contains("塑料")) {
            return "PE";
        }
        return null;
    }

    private static Double ageOf(Map<String, Object> row, Map<String, Object> scoreResult) {
        if (scoreResult != null) {
            Double fromScore = asDouble(scoreResult.get("ageYears"));
            if (fromScore != null) return fromScore;
        }
        if (row == null) return null;
        Double pipeage = toDouble(row.get("PIPEAGE"));
        if (pipeage != null) return pipeage;
        Double installYear = toDouble(row.get("installYear"));
        if (installYear == null) installYear = toDouble(row.get("JSNF"));
        if (installYear != null && installYear >= 1900) {
            return (double) Math.max(0, Year.now().getValue() - installYear.intValue());
        }
        return null;
    }

    /**
     * 数据完整度 confidence = 已填因子满分和 / 全部因子满分和。
     * 缺失判定沿用评分服务的 basis 文案：以「缺失」或「未提供」开头即视为缺失。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataQuality(Map<String, Object> scoreResult) {
        double filled = 0;
        double total = 0;
        List<String> missing = new ArrayList<>();
        if (scoreResult != null && scoreResult.get("components") instanceof Map<?, ?> components) {
            for (Object groupObj : components.values()) {
                if (!(groupObj instanceof Map<?, ?> group)) continue;
                Object factorsObj = group.get("factors");
                if (!(factorsObj instanceof List<?> factors)) continue;
                for (Object factorObj : factors) {
                    if (!(factorObj instanceof Map<?, ?> factor)) continue;
                    Double max = asDouble(factor.get("maxScore"));
                    if (max == null || max <= 0) continue;
                    total += max;
                    String basis = asString(factor.get("basis"));
                    boolean isMissing = basis != null && (basis.startsWith("缺失") || basis.startsWith("未提供"));
                    if (isMissing) {
                        String key = asString(factor.get("key"));
                        FactorRegistry.FactorDefinition def = key == null ? null : FactorRegistry.find(key).orElse(null);
                        missing.add(def == null ? key : def.label());
                    } else {
                        filled += max;
                    }
                }
            }
        }
        double confidence = total <= 0 ? 1.0 : round(filled / total);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("confidence", confidence);
        out.put("missing", missing);
        out.put("effect", "缺失项按默认分计分，可能高估/低估风险");
        out.put("advice", confidence < 0.7 ? "数据不完整，建议先补录" : "数据完整度满足建议生成要求");
        return out;
    }

    // ── 内部：等级建议 ──────────────────────────────────────────

    private Map<String, Object> levelAdvice(String level) {
        switch (level) {
            case "高风险":
                return Map.of(
                        "priority", "P0",
                        "action", "立即派单检修（48 小时内到场）",
                        "review", "完成维修后 7 日内复查，并加密巡检频次至 1 次/月");
            case "较高风险":
                return Map.of(
                        "priority", "P1",
                        "action", "本周内派单处置（7 个自然日内）",
                        "review", "30 日内复查，巡检频次提升至 1 次/季度");
            case "中风险":
                return Map.of(
                        "priority", "P2",
                        "action", "纳入下月计划性检修",
                        "review", "60 日内常规巡检，留意关联指标变化");
            default:
                return Map.of(
                        "priority", "P3",
                        "action", "常规巡检，无需专项投入",
                        "review", "按既有周期（季度/半年）巡检");
        }
    }

    // ── 内部：把 components 拍平成 {factor_key: score_float} ──────

    @SuppressWarnings("unchecked")
    private Map<String, Double> flatScores(Map<String, Object> scoreResult) {
        Map<String, Double> flat = new LinkedHashMap<>();
        if (scoreResult == null) return flat;
        Map<String, Object> components = (Map<String, Object>) scoreResult.get("components");
        if (components == null) return flat;
        for (Map.Entry<String, Object> e : components.entrySet()) {
            Map<String, Object> group = (Map<String, Object>) e.getValue();
            List<Map<String, Object>> factors = (List<Map<String, Object>>) group.get("factors");
            if (factors == null) continue;
            for (Map<String, Object> f : factors) {
                Double s = asDouble(f.get("score"));
                String key = asString(f.get("key"));
                if (s != null && key != null) flat.put(key, s);
            }
        }
        return flat;
    }

    // ── 内部：各维度机理 + 动作 ─────────────────────────────────

    private List<String> explainBasic(Map<String, Object> row, Map<String, Double> flat) {
        List<String> out = new ArrayList<>();
        Double pipeage = toDouble(row.get("PIPEAGE"));
        String cz = toStr(row.get("CZ"));
        String jt = toStr(row.get("JOINTT"));
        String ins = toStr(row.get("INSTYPE"));
        Double gw = toDouble(row.get("GWLEV"));
        Double gj = toDouble(row.get("GJ"));

        // 管龄高
        if (pipeage != null && flat.getOrDefault("age", 0.0) >= 6.0) {
            String czPart = cz != null ? cz : "材质不明的旧管";
            StringBuilder mech = new StringBuilder("【管龄】")
                    .append(czPart).append(" 已运行约 ").append((int) Math.round(pipeage))
                    .append(" 年，管壁腐蚀/结垢/老化进入加速期");
            if ("铸铁管".equals(cz) || "自应力管".equals(cz)) {
                mech.append("；铸铁/自应力管材质脆性高，老化后承压能力下降明显");
            } else if ("钢管".equals(cz) || "金属管".equals(cz)) {
                mech.append("；金属管长期接触水土易发生腐蚀穿孔");
            } else if ("PE".equals(cz) || "UPVC".equals(cz)) {
                mech.append("；塑管老化后抗冲击能力下降，接口处易开裂");
            }
            StringBuilder action = new StringBuilder("建议优先对管壁厚度与腐蚀点进行专项检测（CCTV/超声）");
            if (pipeage >= 40) {
                action.append("；并评估是否纳入整体翻排或局部更换计划");
            } else {
                action.append("；对腐蚀严重管段安排局部补强或更换");
            }
            out.add(mech + "。" + action);
        }

        // 管材本身高风险
        if (("铸铁管".equals(cz) || "自应力管".equals(cz))
                && flat.getOrDefault("material", 0.0) >= 7.5) {
            String age = pipeage != null ? "管龄约 " + (int) Math.round(pipeage) + " 年" : "管龄不详";
            out.add("【管材】当前为 " + cz + "（" + age + "），"
                    + "该类管材在土壤腐蚀+动荷载反复作用下易发生脆性断裂，"
                    + "建议结合管龄综合评估是否纳入改造项目。");
        }

        // 接口风险
        if ("承插".equals(jt) && flat.getOrDefault("joint", 0.0) >= 3.0) {
            String extra = "";
            if (gw != null && gw < 2) {
                extra = String.format(Locale.ROOT, "；地下水位埋深仅 %.1f m，接口长期浸泡渗漏概率显著上升", gw);
            }
            out.add("【接口】承插接口（多为早期铅/油麻/胶圈密封），在土壤不均匀沉降或温差应力下易出现渗漏"
                    + extra + "。"
                    + "建议对承插口进行外观与渗漏专项检查，必要时重新打口或加装内衬。");
        } else if ("柔性".equals(jt) && flat.getOrDefault("joint", 0.0) >= 2.0) {
            out.add("【接口】柔性接口对管段偏移有一定吸收能力，但胶圈老化后易失效；"
                    + "建议核查接口位移与渗漏情况，必要时更换胶圈。");
        }

        // GWLEV 浅 + 接口老旧
        if (gw != null && gw < 1.5 && ("承插".equals(jt) || "柔性".equals(jt))
                && flat.getOrDefault("groundwater", 0.0) >= 1.5) {
            out.add(String.format(Locale.ROOT,
                    "【地质环境】地下水位埋深仅 %.1f m，接口长期处于水位线以下，"
                            + "渗漏发生后易形成水囊掏空管基，建议尽快安排 CCTV 检测并准备堵漏预案。", gw));
        }

        // 敷设方式风险
        if ("直埋".equals(ins) && flat.getOrDefault("install", 0.0) >= 0.6) {
            out.add("【敷设】直埋敷设受地表荷载与土体不均匀沉降直接影响，"
                    + "建议结合周边交通负荷判断是否需加装套管或迁改路径。");
        }

        // 小管径 + 高压力
        if (gj != null && gj <= 300 && flat.getOrDefault("diameter", 0.0) >= 3.0) {
            out.add(String.format(Locale.ROOT,
                    "【管径】管径仅 %.0f mm，小管径对水质波动与流速冲击敏感，"
                            + "建议同步核对水锤防护措施与近期水质检测记录。", gj));
        }
        return out;
    }

    private List<String> explainHydro(Map<String, Object> row, Map<String, Double> flat) {
        List<String> out = new ArrayList<>();
        Double press = toDouble(row.get("PRESS"));
        String op = toStr(row.get("OPSST"));

        if (press != null && press >= 0.55 && flat.getOrDefault("pressure", 0.0) >= 9.0) {
            out.add(String.format(Locale.ROOT,
                    "【压力】运行压力 %.2f MPa，已达到设计上限附近，"
                            + "长期高压运行将加速管壁疲劳与密封件老化；"
                            + "建议现场核查压力表读数与阀门工况，必要时安排降压运行或更换承压更高的管段。",
                    press));
        } else if (press != null && press >= 0.45 && flat.getOrDefault("pressure", 0.0) >= 6.0) {
            out.add(String.format(Locale.ROOT,
                    "【压力】运行压力 %.2f MPa 偏高（接近高风险阈值 0.55 MPa），"
                            + "建议加密压力监测并排查异常波动来源。", press));
        }

        if ("异常".equals(op) && flat.getOrDefault("operation", 0.0) >= 5.0) {
            out.add("【运行状态】运行状态被标记为「异常」，可能伴随压力突变、振动或水质异常；"
                    + "建议立即安排现场诊断（噪声监听+压力曲线采集），定位异常源后再决定处置方式。");
        } else if ("偏高".equals(op) && flat.getOrDefault("operation", 0.0) >= 3.0) {
            out.add("【运行状态】运行状态「偏高」，建议持续监测并与历史曲线对比，"
                    + "若呈持续上升趋势则按「异常」预案处置。");
        }

        Double vPct = toDouble(row.get("v_pct"));
        if (vPct != null && vPct >= 0.7 && flat.getOrDefault("velocity", 0.0) >= 3.5) {
            Double vReal = toDouble(row.get("VELOC"));
            String vText = vReal != null ? String.format(Locale.ROOT, "实测 %.2f m/s", vReal) : "实测偏高";
            out.add(String.format(Locale.ROOT,
                    "【流速】%s，在全表分位中位居前 30%%（pct=%.2f），"
                            + "高流速冲刷易加速管壁磨损与防腐层剥离；"
                            + "建议核对设计流速并评估是否需要降速或调整阀门开度。", vText, vPct));
        }

        Double fPct = toDouble(row.get("f_pct"));
        if (fPct != null && fPct >= 0.7 && flat.getOrDefault("flow", 0.0) >= 2.8) {
            out.add(String.format(Locale.ROOT,
                    "【流量】流量在全表分位中位居前 30%%（pct=%.2f），"
                            + "大流量意味着水锤风险与日均负荷更高，建议同步检查水锤防护与阀门操作规程。",
                    fPct));
        }
        return out;
    }

    private List<String> explainOps(Map<String, Object> row, Map<String, Double> flat) {
        List<String> out = new ArrayList<>();
        Double acc = toDouble(row.get("ACCID"));
        Double insp = toDouble(row.get("INSPF"));
        Double rep = toDouble(row.get("REPCO2"));
        Integer ren = toInt(row.get("RENYR"));

        if (acc != null && acc >= 2 && flat.getOrDefault("accidents", 0.0) >= 7) {
            out.add(String.format(Locale.ROOT,
                    "【历史事故】近档累计事故 %.0f 次，属于事故多发管段，"
                            + "建议立即调取近 3 年事故台账与爆管点位置图，识别事故诱因（管材/接口/外部施工）"
                            + "并据此出具专项改造方案。", acc));
        } else if (acc != null && acc >= 1 && flat.getOrDefault("accidents", 0.0) >= 5) {
            out.add(String.format(Locale.ROOT,
                    "【历史事故】已有 %.0f 次事故记录，建议把该管段纳入"
                            + "高优先级巡检对象，并复核上轮维修质量。", acc));
        }

        if (insp != null && insp <= 2 && flat.getOrDefault("inspections", 0.0) >= 4.0) {
            out.add(String.format(Locale.ROOT,
                    "【巡检】当前巡检频次仅 %.0f 次/年，远低于行业基线（建议 ≥ 6 次/年），"
                            + "无法及时发现渗漏/沉降等早期征兆；建议立即补一次专项巡检，"
                            + "并将此后频次提升至 1 次/月。", insp));
        }

        if (ren != null && ren > 0 && (Year.now().getValue() - ren) >= 25
                && flat.getOrDefault("renovation", 0.0) >= 1.8) {
            out.add(String.format(Locale.ROOT,
                    "【改造】最近一次改造为 %d 年，已 25 年未更新；"
                            + "建议纳入中长期改造计划，并优先安排 CCTV 与管壁检测，"
                            + "为改造方案提供量化依据。", ren));
        }

        if (rep != null && rep == 0 && flat.getOrDefault("repairs", 0.0) >= 0.0) {
            if (ren == null || (Year.now().getValue() - ren) >= 15) {
                out.add("【大修】历史大修次数为 0，建议核对台账是否完整。");
            }
        }
        return out;
    }

    private List<String> explainEnv(Map<String, Object> row, Map<String, Double> flat) {
        List<String> out = new ArrayList<>();
        String geo = toStr(row.get("GEO"));
        String traf = toStr(row.get("TRAF"));
        String bd = toStr(row.get("BLDENS"));
        String rd = toStr(row.get("RDTYPE"));

        if (("回填土".equals(geo) || "软土".equals(geo)) && flat.getOrDefault("geo", 0.0) >= 4.0) {
            out.add("【地质】周边土质为「" + geo + "」，承载力不均且易受地下水影响，"
                    + "管基不均匀沉降概率较高；建议加密高程/位移监测并复核管基稳定性。");
        }

        if ("重".equals(traf) && flat.getOrDefault("traffic", 0.0) >= 5.0) {
            out.add("【交通】道路负荷等级为「重」，长期动荷载加速管周土体疲劳与管壁应力循环；"
                    + "建议对该管段周边路面沉降进行定期复测，必要时协调道路管养单位共同处置。");
        }

        if ("高".equals(bd) && flat.getOrDefault("density", 0.0) >= 3.5) {
            out.add("【建筑密度】周边建筑密度「高」，意味着开挖维修难度与第三方施工破坏风险更大；"
                    + "建议提前与管线权属单位对接，明确应急开挖与保护方案。");
        }

        if ("主干道".equals(rd) && flat.getOrDefault("road", 0.0) >= 1.5) {
            out.add("【道路】位于主干道下方，一旦发生爆管将造成较大社会影响；"
                    + "建议把抢修预案与交警/道路管养单位的联动流程纳入工单附件。");
        }
        return out;
    }

    private List<String> explainCombinations(Map<String, Object> row, String level) {
        List<String> out = new ArrayList<>();
        Double pipeage = toDouble(row.get("PIPEAGE"));
        String cz = toStr(row.get("CZ"));
        Double acc = toDouble(row.get("ACCID"));
        Double gw = toDouble(row.get("GWLEV"));
        Double press = toDouble(row.get("PRESS"));
        String jt = toStr(row.get("JOINTT"));
        String traf = toStr(row.get("TRAF"));

        if ("铸铁管".equals(cz) && pipeage != null && pipeage >= 30 && acc != null && acc >= 2) {
            out.add(String.format(Locale.ROOT,
                    "【组合风险】铸铁管 + 管龄 %.0f 年 + 历史事故 %.0f 次，"
                            + "属于「高风险叠加」管段，"
                            + "建议将其作为下一阶段更新改造的优先候选（甚至考虑整段更换而非补漏）。",
                    pipeage, acc));
        }

        if ("承插".equals(jt) && gw != null && gw < 2 && press != null && press >= 0.45) {
            out.add(String.format(Locale.ROOT,
                    "【组合风险】承插接口 + 浅水位（%.1f m）+ 高压力（%.2f MPa），"
                            + "三者叠加使接口渗漏/管基掏空风险显著上升，"
                            + "建议把该管段列入 24 小时重点观察名单并准备堵漏材料。",
                    gw, press));
        }

        if ("重".equals(traf) && "承插".equals(jt)) {
            out.add("【组合风险】重交通 + 老式接口组合下，路面塌陷概率高于普通管段，"
                    + "建议把路面空洞探测纳入巡检必检项。");
        }
        return out;
    }

    // ── 内部：管段属性查表 ─────────────────────────────────────

    private Map<String, Object> lookupPipeSourceAttributes(String pipeNo) {
        if (pipeNo == null || pipeNo.isEmpty()) return Map.of();
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT source_attributes::text AS source_attributes " +
                            "FROM risk_pipe WHERE pipe_no = ? LIMIT 1", pipeNo);
            if (rows.isEmpty()) return Map.of();
            String json = asString(rows.get(0).get("source_attributes"));
            if (json == null || json.isEmpty()) return Map.of();
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (IOException e) {
            log.warn("候选管段 {} 属性解析失败：{}", pipeNo, e.getMessage());
            return Map.of();
        }
    }

    private String toJson(Map<String, Object> attrs) {
        try {
            return objectMapper.writeValueAsString(attrs);
        } catch (Exception e) {
            return "{}";
        }
    }

    // ── 内部：工具方法 ──────────────────────────────────────────

    private static String dimensionLabel(String key) {
        if (key == null) return "";
        switch (key) {
            case "basic": return "基础属性";
            case "hydraulic": return "水力运行";
            case "operations": return "运维管理";
            case "environment": return "周边环境";
            default: return key;
        }
    }

    private static Double asDouble(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.doubleValue();
        try {
            String s = String.valueOf(o).trim();
            return s.isEmpty() ? null : Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double toDouble(Object o) {
        return asDouble(o);
    }

    private static Integer toInt(Object o) {
        Double d = asDouble(o);
        return d == null ? null : (int) Math.round(d);
    }

    private static String asString(Object o) {
        if (o == null) return null;
        return String.valueOf(o);
    }

    private static String toStr(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : s;
    }

    private static double round(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }
}