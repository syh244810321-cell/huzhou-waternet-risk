package com.waternet.backend.risk.product;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import org.junit.jupiter.api.Test;

class RiskDecisionNarrativeTest {
  private Map<String, Object> cause(String key, String label, double points, String note) {
    return Map.of("key", key, "item", label, "score", points, "max", 10, "note", note);
  }

  @Test
  void negativeShapRetainsDirectionAndObservedValue() {
    var text =
        RiskDecisionNarrative.modelReason(
            Map.of(
                "model",
                "B",
                "factors",
                List.of(
                    Map.of(
                        "key",
                        "PIPEAGE",
                        "label",
                        "管龄",
                        "value",
                        "12",
                        "contributionLogOdds",
                        -2.24),
                    Map.of(
                        "key", "CZ", "label", "管材", "value", "PE", "contributionLogOdds", 0.1))));
    assertTrue(text.contains("管龄=12年 ↓2.24"));
    assertFalse(text.contains("↑"));
  }

  @Test
  void differentEvidenceProducesDifferentInspectionFocus() {
    String old =
        RiskDecisionNarrative.recommendation(
            "铸铁管",
            300,
            52,
            48,
            List.of(cause("age", "管龄", 8.7, "按2024年折算"), cause("material", "管材", 8, "已知管材")));
    String pressure =
        RiskDecisionNarrative.recommendation(
            "钢管",
            800,
            15,
            168,
            List.of(cause("pressure", "压力", 9.2, "已知压力"), cause("accidents", "历史事故", 10, "两次")));
    assertTrue(old.contains("检查管壁腐蚀与结构状态"));
    assertTrue(old.contains("管龄52年"));
    assertTrue(pressure.contains("现场测压"));
    assertTrue(pressure.contains("历史故障点"));
    assertFalse(old.equals(pressure));
  }

  @Test
  void missingDefaultsAndConstantSeismicBasisAreNotDiagnosedAsObservedHazards() {
    var causes =
        List.of(cause("pressure", "压力", 6, "缺失按6分"), cause("earthquake", "设防", 2, "统一基准项"));
    assertTrue(RiskDecisionNarrative.ruleReason(causes).contains("无足够已知"));
    assertFalse(
        RiskDecisionNarrative.recommendation(null, null, null, 720, causes).contains("现场测压"));
  }

  @Test
  void identicalEvidenceRemainsHonestInsteadOfArtificiallyChangingWording() {
    var causes =
        List.of(
            Map.<String, Object>of(
                "key", "joint", "item", "接口", "score", 3, "max", 3, "note", "承插接口"));
    assertEquals(
        RiskDecisionNarrative.ruleReason(causes), RiskDecisionNarrative.ruleReason(causes));
    assertTrue(
        RiskDecisionNarrative.recommendation("钢管", 300, 20, 168, causes).contains("对接口开展听漏"));
  }

  @Test
  void exactRegistryKeysHaveAppropriateInspectionActions() {
    assertTrue(RiskDecisionNarrative.inspectionAction("velocity").contains("现场测压"));
    assertTrue(RiskDecisionNarrative.inspectionAction("inspections").contains("巡检台账"));
    assertTrue(RiskDecisionNarrative.inspectionAction("renovation").contains("改造年份"));
    assertTrue(RiskDecisionNarrative.inspectionAction("groundwater").contains("地下水"));
    assertTrue(RiskDecisionNarrative.inspectionAction("install").contains("敷设方式"));
    assertFalse(RiskDecisionNarrative.inspectionAction("velocity").contains("交通"));
  }

  @Test
  void defaultPressureAndConstantSeismicDoNotCreateSpecialistDiagnosis() {
    var steps =
        RiskDecisionNarrative.steps(
            "P1",
            "示例路",
            "钢管",
            300,
            20,
            false,
            List.of(
                cause("pressure", "运行压力", 6, "缺失按6分"), cause("earthquake", "设防基准", 10, "统一基准")));
    assertTrue(steps.stream().anyMatch(s -> s.contains("先核实缺失属性")));
    assertFalse(steps.stream().anyMatch(s -> s.contains("现场测压") || s.contains("交通导改")));
  }

  @Test
  void knownVelocityCreatesEvidenceBoundHydraulicStep() {
    var steps =
        RiskDecisionNarrative.steps(
            "P2", "示例路", "钢管", 600, 25, true, List.of(cause("velocity", "流速", 9, "已知流速百分位")));
    assertTrue(steps.get(0).contains("P2") && steps.get(0).contains("示例路"));
    assertTrue(steps.stream().anyMatch(s -> s.contains("流速（9/10分）") && s.contains("现场测压")));
    assertTrue(steps.get(steps.size() - 1).contains("完工照片"));
  }
}
