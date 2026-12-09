"""
Deepseek API 鉴权与对话调用。

Deepseek 提供 OpenAI 兼容的 Chat Completions 接口，本模块封装：
  - Bearer Token 鉴权
  - JSON 结构化输出请求
  - 超时 / HTTP 错误 / 响应解析
  - API 不可用时优雅降级（返回 None，由规则引擎兜底）
"""

from __future__ import annotations

import json
import logging
from typing import Any

import httpx

from waternet_ai.config import AppConfig
from waternet_ai.models import FlowAggMessage, LeakJudgment
from waternet_ai.protocol import (
    EVIDENCE_COMBINED,
    EVIDENCE_NOISE,
    LEAK_LEVEL_MAX,
    LEAK_LEVEL_MIN,
    VALID_EVIDENCE_TYPES,
)

logger = logging.getLogger(__name__)

# Deepseek 系统提示词：约束输出 JSON 结构，便于程序解析
_SYSTEM_PROMPT = """你是供水管网漏损研判专家。根据管网聚合的流量/压力数据及异常标记，
输出严格的 JSON（不要 Markdown 代码块，不要除JSON以外的任何输出，不要任何解释），字段如下：
{
  "leakLevel": 1到3的整数（1=一般，2=较重，3=严重）,
  "confidence": 0.00到1.00的小数,
  "alarmDesc": "简短中文预警描述",
  "leakLocation": "漏损位置描述（含 DMA 分区）",
  "evidenceType": "NOISE 或 COMBINED",
  "suggestAction": "建议处置措施"
}
研判依据：管段流量计与压力计的读数变化、压力偏低/偏高、流量压力同时异常等标记。
本地规则/统计引擎是最终事实来源；你不得臆造米级位置、提升本地置信度或改变本地告警等级，
主要负责给出可执行的 suggestAction。若数据不足以判定漏损，leakLevel 设为 1、confidence 低于 0.5。"""


class DeepseekClient:
    """Deepseek Chat Completions 客户端（OpenAI 兼容，默认模型 deepseek-v4-flash）。"""

    def __init__(self, config: AppConfig) -> None:
        self._config = config
        self._client: httpx.Client | None = None

    @property
    def available(self) -> bool:
        """API Key 已配置且未显式禁用时返回 True。"""
        return self._config.deepseek_enabled and bool(self._config.deepseek_api_key)

    def _get_client(self) -> httpx.Client:
        if self._client is None:
            self._client = httpx.Client(
                base_url=self._config.deepseek_base_url,
                timeout=self._config.deepseek_timeout_sec,
                headers={
                    "Authorization": f"Bearer {self._config.deepseek_api_key}",
                    "Content-Type": "application/json",
                },
            )
        return self._client

    def close(self) -> None:
        if self._client is not None:
            self._client.close()
            self._client = None

    def analyze_leak(
        self,
        message: FlowAggMessage,
        history: list[FlowAggMessage],
        rule_hint: LeakJudgment | None = None,
    ) -> LeakJudgment | None:
        """
        调用 Deepseek 进行漏损 AI 研判。

        Args:
            message: 当前触发研判的聚合窗口消息
            history: 该设备近期历史聚合数据（供时序上下文）
            rule_hint: 规则引擎预判结果（作为参考输入）

        Returns:
            研判结果；API 失败或解析失败时返回 None
        """
        if not self.available:
            logger.warning("Deepseek 未启用或缺少 API Key，跳过 AI 调用")
            return None

        user_content = self._build_user_prompt(message, history, rule_hint)

        payload = {
            "model": self._config.deepseek_model,
            "messages": [
                {"role": "system", "content": _SYSTEM_PROMPT},
                {"role": "user", "content": user_content},
            ],
            "response_format": {"type": "json_object"},
            "temperature": 0.2,
            # 这里的输出 JSON 很短，但部分模型会把 token 花在 reasoning_content 上，
            # 导致 content 为空或输出不完整；给更充足的 token 预算以降低截断概率。
            #
            # 实测（2026-09-12）：1024 仍然不够 —— 该模型在 reasoning_content 里就会烧掉
            # 1000+ token，被截断在推理中途，content 始终为空字符串，于是 _coerce_json_object
            # 只能拿到半句自然语言，抛 JSONDecodeError，最终 3 条候选里 2 条被丢弃
            # （日志表现：Expecting value: line 1 column 1 (char 0)，response_text 里
            #  reasoning_content 停在半句话上）。
            # 提到 4096 后 3 条里过 2 条，但 HZ01-IN 那条推理更长、仍会截断；再提到 8192。
            # 注意：根因是「模型把 token 大量花在推理上」，换非推理模型也能解决。
            "max_tokens": 8192,
        }

        try:
            logger.info(
                "调用 Deepseek API model=%s device=%s",
                self._config.deepseek_model,
                message.device_id,
            )
            client = self._get_client()
            response = client.post("/chat/completions", json=payload)
            response.raise_for_status()
            body = response.json()
            content = self._extract_message_content(body)
            try:
                parsed = self._coerce_json_object(content)
            except json.JSONDecodeError as exc:
                # content 可能是被截断的不完整 JSON；尝试从 reasoning_content / 原始响应中再提取一次
                fallback_text = self._extract_reasoning_or_text(body, response.text)
                parsed = self._coerce_json_object(fallback_text)
            return self._parse_judgment(parsed, message)
        except httpx.HTTPStatusError as exc:
            logger.error(
                "Deepseek API HTTP 错误: status=%s body=%s",
                exc.response.status_code,
                exc.response.text[:200],
            )
        except (httpx.RequestError, KeyError, json.JSONDecodeError, ValueError) as exc:
            # 这里最常见原因是：响应体为空 / 非 JSON / content 不是 JSON（比如被 ``` 包裹或返回了自然语言）
            # 记录更多上下文，便于定位（但避免把整段输出刷屏）
            try:
                resp_text = response.text  # type: ignore[name-defined]
            except Exception:
                resp_text = ""
            logger.error(
                "Deepseek 调用或响应解析失败: %s; response_text=%s",
                exc,
                (resp_text[:500] if resp_text else "（空）"),
            )

        return None

    @staticmethod
    def _extract_message_content(body: dict[str, Any]) -> Any:
        """
        从 OpenAI 兼容 Chat Completions 响应中提取 content。

        Deepseek 在异常场景可能返回 {"error": ...} 或 content 为空。
        """
        if "error" in body and body["error"]:
            raise ValueError(f"Deepseek 返回 error: {body['error']}")
        choices = body.get("choices")
        if not choices:
            raise ValueError(f"Deepseek 返回 choices 为空: keys={list(body.keys())}")
        message = choices[0].get("message") if isinstance(choices[0], dict) else None
        if not isinstance(message, dict):
            raise ValueError("Deepseek 返回 message 结构异常")
        # content 可能是 str，也可能为空/None；保持原样交给后续处理
        content = message.get("content")
        if isinstance(content, str) and content.strip():
            return content
        # 一些返回会把主要文本放到 reasoning_content，而 content 为空
        reasoning = message.get("reasoning_content")
        if isinstance(reasoning, str) and reasoning.strip():
            return reasoning
        return content

    @staticmethod
    def _extract_reasoning_or_text(body: dict[str, Any], response_text: str) -> str:
        """用于解析失败时的兜底提取，尽量提供一段可解析的文本。"""
        try:
            choices = body.get("choices") or []
            if choices and isinstance(choices[0], dict):
                message = choices[0].get("message")
                if isinstance(message, dict):
                    for k in ("reasoning_content", "content"):
                        v = message.get(k)
                        if isinstance(v, str) and v.strip():
                            return v
        except Exception:
            pass
        return response_text or ""

    @staticmethod
    def _coerce_json_object(content: Any) -> dict[str, Any]:
        """
        将模型返回的 content 尽可能解析为 JSON object(dict)。

        兼容：
        - content 直接是 dict
        - content 是 JSON 字符串
        - content 被 ``` / ```json 包裹
        - content 前后有噪声文本：尝试截取首个 '{' 到最后一个 '}' 解析
        """
        if isinstance(content, dict):
            return content
        if content is None:
            raise ValueError("Deepseek message.content 为 None")
        if not isinstance(content, str):
            raise ValueError(f"Deepseek message.content 类型异常: {type(content)!r}")

        text = content.strip()
        if not text:
            raise ValueError("Deepseek message.content 为空字符串")

        # 去掉 Markdown 代码块包裹（即使系统提示要求不要，仍可能出现）
        if text.startswith("```"):
            lines = text.splitlines()
            # ``` 或 ```json
            if len(lines) >= 2 and lines[0].startswith("```"):
                # 去尾部 ```
                if lines[-1].strip().startswith("```"):
                    text = "\n".join(lines[1:-1]).strip()
                else:
                    text = "\n".join(lines[1:]).strip()

        # 先直接解析
        try:
            parsed = json.loads(text)
        except json.JSONDecodeError:
            # 再尝试截取 JSON 子串
            start = text.find("{")
            end = text.rfind("}")
            if start != -1 and end != -1 and end > start:
                parsed = json.loads(text[start : end + 1])
            else:
                raise

        if not isinstance(parsed, dict):
            raise ValueError(f"Deepseek 返回非 JSON object: {type(parsed)!r}")
        return parsed

    @staticmethod
    def _build_user_prompt(
        message: FlowAggMessage,
        history: list[FlowAggMessage],
        rule_hint: LeakJudgment | None,
    ) -> str:
        """构造用户提示词，包含当前读数、历史摘要与规则预判。"""
        hist_lines = [
            f"  - {h.collect_time:%H:%M:%S} flow={h.avg_flow:.2f}/{h.max_flow:.2f} m³/h "
            f"press={h.avg_press:.3f} MPa abnormal={h.abnormal_type}"
            for h in history[-5:]
        ]
        hint_text = ""
        if rule_hint:
            hint_text = (
                f"\n规则引擎预判: level={rule_hint.leak_level} "
                f"confidence={rule_hint.confidence:.2f} "
                f"evidence={rule_hint.evidence_type} "
                f"desc={rule_hint.alarm_desc}"
            )

        return (
            f"设备ID: {message.device_id}\n"
            f"DMA分区ID: {message.zone_id}\n"
            f"聚合窗口: {message.agg_window_sec}s\n"
            f"当前流量: 均值={message.avg_flow:.2f} 最大={message.max_flow:.2f} m³/h\n"
            f"当前压力: 均值={message.avg_press:.4f} 最小={message.min_press:.4f} "
            f"最大={message.max_press:.4f} MPa\n"
            f"异常标记: isAbnormal={message.is_abnormal} type={message.abnormal_type}\n"
            f"采集时刻: {message.collect_time:%Y-%m-%d %H:%M:%S}\n"
            f"近期历史({len(history)}条):\n" + ("\n".join(hist_lines) or "  （无）") + hint_text
        )

    @staticmethod
    def _parse_judgment(data: dict[str, Any], message: FlowAggMessage) -> LeakJudgment:
        """校验并规范化 Deepseek 返回的 JSON 字段。"""
        leak_level = int(data.get("leakLevel", 1))
        leak_level = max(LEAK_LEVEL_MIN, min(LEAK_LEVEL_MAX, leak_level))

        confidence = float(data.get("confidence", 0.5))
        confidence = max(0.0, min(1.0, confidence))

        evidence = str(data.get("evidenceType", EVIDENCE_COMBINED)).upper()
        if evidence not in VALID_EVIDENCE_TYPES:
            evidence = EVIDENCE_COMBINED

        alarm_desc = str(data.get("alarmDesc", "")).strip()
        if not alarm_desc:
            alarm_desc = f"设备 {message.device_id} AI 研判疑似漏损"

        leak_location = str(data.get("leakLocation", "")).strip()
        if not leak_location:
            leak_location = f"DMA分区{message.zone_id} 管网节点"

        suggest_action = str(data.get("suggestAction", "")).strip()
        if not suggest_action:
            suggest_action = "建议安排巡检并开展相关漏损检测"

        return LeakJudgment(
            device_id=message.device_id,
            zone_id=message.zone_id,
            leak_level=leak_level,
            leak_location=leak_location,
            alarm_desc=alarm_desc,
            confidence=confidence,
            evidence_type=evidence,
            suggest_action=suggest_action,
            triggered_by="DEEPSEEK",
        )
