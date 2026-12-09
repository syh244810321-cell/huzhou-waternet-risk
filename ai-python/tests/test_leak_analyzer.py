"""WaterPipeDetection AI 本地回归测试：设备级规则与辅助模型。"""

from __future__ import annotations

import unittest
from datetime import datetime, timedelta

import numpy as np

from waternet_ai.config import AppConfig
from waternet_ai.leak_analyzer import LeakAnalyzer
from waternet_ai.models import AiAlarmPayload, FlowAggMessage, LeakJudgment
from waternet_ai.topology_localizer import load_model, rank_demo_pipes


def make_config() -> AppConfig:
    return AppConfig(
        deepseek_api_key="",
        deepseek_base_url="",
        deepseek_model="",
        deepseek_timeout_sec=1.0,
        deepseek_enabled=False,
        pg_host="127.0.0.1",
        pg_port=5432,
        pg_db="postgres",
        pg_user="postgres",
        pg_password="",
        agg_window_sec=300,
        zmq_pub_bind="",
        zmq_snd_hwm=1,
        analysis_buffer_size=20,
        anomaly_contamination=0.15,
        min_confidence_to_publish=0.55,
        alarm_cooldown_sec=0,
        rule_only_fallback=True,
    )


def device_message(
    index: int,
    device_id: str,
    flow: float,
    pressure: float,
    abnormal: str = "NONE",
    device_type: int = 4,
) -> FlowAggMessage:
    """构造一条单设备聚合窗口消息。"""
    return FlowAggMessage(
        version="1.0",
        msg_id=f"{device_id}-{index}",
        source="AGG",
        device_id=device_id,
        zone_id=1,
        device_type=device_type,
        agg_window_sec=300,
        avg_flow=flow,
        max_flow=flow * 1.02,
        avg_press=pressure,
        min_press=pressure - 0.01,
        max_press=pressure + 0.01,
        signal_type="FLOW_PRESS_AGG",
        abnormal_type=abnormal,
        is_abnormal=abnormal != "NONE",
        collect_time=datetime(2026, 1, 1) + timedelta(minutes=5 * index),
        data_source=3,
    )


class LeakAnalyzerTest(unittest.TestCase):
    def test_flow_press_anomaly_produces_candidate(self) -> None:
        analyzer = LeakAnalyzer(make_config())
        message = device_message(0, "HZ01-F4", 12.0, 0.35, abnormal="FLOW_PRESS")
        candidate = analyzer.ingest(message)
        self.assertIsNotNone(candidate)
        self.assertEqual(candidate.rule_judgment.evidence_type, "COMBINED")
        self.assertGreaterEqual(candidate.rule_judgment.confidence, 0.55)
        self.assertIsNotNone(analyzer.finalize_judgment(candidate, None))

    def test_deepseek_cannot_override_local_evidence(self) -> None:
        analyzer = LeakAnalyzer(make_config())
        message = device_message(0, "HZ01-F4", 12.0, 0.35, abnormal="FLOW_PRESS")
        candidate = analyzer.ingest(message)
        self.assertIsNotNone(candidate)
        ai_result = LeakJudgment(
            device_id="wrong-device",
            zone_id=99,
            leak_level=1,
            leak_location="模型随意位置",
            alarm_desc="模型随意描述",
            confidence=0.01,
            evidence_type="COMBINED",
            suggest_action="建议现场复核",
            triggered_by="DEEPSEEK",
        )
        final = analyzer.finalize_judgment(candidate, ai_result)
        self.assertIsNotNone(final)
        self.assertEqual(final.zone_id, candidate.rule_judgment.zone_id)
        self.assertEqual(final.leak_location, candidate.rule_judgment.leak_location)
        self.assertEqual(final.confidence, candidate.rule_judgment.confidence)
        self.assertEqual(final.event_type, candidate.rule_judgment.event_type)

    def test_alarm_payload_exposes_algorithm_provenance(self) -> None:
        payload = AiAlarmPayload(
            zone_id=1,
            device_id="HZ01-F4",
            leak_level=2,
            leak_location="P-4",
            alarm_time=datetime(2026, 1, 1),
            alarm_desc="管段流量压力异常",
            confidence=0.81,
            evidence_type="COMBINED",
            suggest_action="现场复核",
            event_type="GRADUAL",
            candidate_pipes=[{"pipeId": "P-4", "score": 1.0}],
            model_version="hybrid-v1",
        )
        data = payload.to_json_dict()
        self.assertEqual(data["eventType"], "GRADUAL")
        self.assertEqual(data["candidatePipes"][0]["pipeId"], "P-4")
        self.assertEqual(data["modelVersion"], "hybrid-v1")

    def test_pressure_residual_ranks_candidate_branch(self) -> None:
        model = load_model(1)
        self.assertIsNotNone(model)
        residuals = dict(zip(model.monitors, model.matrix[:, 4] * 50))
        candidates = rank_demo_pipes(1, residuals)
        self.assertEqual(candidates[0].pipe_id, "P-5")
        self.assertGreater(candidates[0].score, candidates[1].score)
        self.assertEqual(rank_demo_pipes(1, {"PA": 0.08, "PB": 0.01}), [])

    def test_legacy_flow_spike_flag_alone_is_ignored(self) -> None:
        analyzer = LeakAnalyzer(make_config())
        message = device_message(0, "HZ01-IN", 220.0, 0.42, abnormal="FLOW_SPIKE")
        self.assertIsNone(analyzer.ingest(message))

    def test_steady_inflow_meter_is_not_a_leak(self) -> None:
        """进水表常态流量大，不能因为绝对值大就发布告警。"""
        analyzer = LeakAnalyzer(make_config())
        published = []
        for index in range(24):
            flow = 300.0 + (4.0 if index % 2 else -4.0)
            candidate = analyzer.ingest(device_message(index, "HZ01-IN", flow, 0.42))
            if candidate is not None and analyzer.finalize_judgment(candidate, None):
                published.append(candidate.rule_judgment.confidence)
        self.assertEqual(published, [])

    def test_ml_score_does_not_saturate_on_quiet_readings(self) -> None:
        """回归：旧的 5%~95% 分位归一会在纯噪声窗口里把近三成普通读数打成 >=0.6。"""
        analyzer = LeakAnalyzer(make_config())
        rng = np.random.default_rng(7)
        quiet = np.column_stack(
            [
                200.0 + rng.normal(0.0, 5.0, 19),
                (200.0 + rng.normal(0.0, 5.0, 19)) * 1.02,
                0.42 + rng.normal(0.0, 0.01, 19),
                0.41 + rng.normal(0.0, 0.01, 19),
            ]
        )
        scores = [analyzer._forest_score(quiet, row) for row in quiet]
        self.assertLess(max(scores), 1.0)
        self.assertLess(sum(1 for score in scores if score >= 0.6), 2)

        shifted = analyzer._forest_score(quiet, np.array([268.0, 273.0, 0.365, 0.356]))
        self.assertGreater(shifted, float(np.median(scores)))

    def test_ml_score_abstains_without_informative_features(self) -> None:
        """压力计的流量列恒为 0，只剩两个近乎共线性的压力维度，辅助模型应弃权。"""
        analyzer = LeakAnalyzer(make_config())
        rng = np.random.default_rng(11)
        pressure = np.column_stack(
            [
                np.zeros(19),
                np.zeros(19),
                0.42 + rng.normal(0.0, 0.002, 19),
                0.41 + rng.normal(0.0, 0.002, 19),
            ]
        )
        self.assertEqual(analyzer._forest_score(pressure, pressure[-1]), 0.0)


if __name__ == "__main__":
    unittest.main()