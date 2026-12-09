"""智能体工具客户端：只调用 Java 暴露的只读聚合端点。"""

from __future__ import annotations

import logging
import time
from dataclasses import dataclass, field

import httpx

from waternet_ai.config import AppConfig

logger = logging.getLogger(__name__)


@dataclass(slots=True)
class ToolResult:
    tool: str
    ok: bool
    data: dict = field(default_factory=dict)
    error: str = ""
    latency_ms: int = 0

    def fact(self) -> dict:
        return self.data if self.ok else {"error": self.error}


class AgentToolClient:
    """带用户令牌的只读工具调用器。"""

    def __init__(self, config: AppConfig, authorization: str) -> None:
        self._config = config
        self._authorization = authorization or ""
        self.calls: list[dict] = []

    def _get(self, tool: str, path: str, params: dict) -> ToolResult:
        started = time.time()
        clean_params = {key: value for key, value in params.items() if value is not None and value != ""}
        try:
            response = httpx.get(
                f"{self._config.agent_java_base_url}{path}",
                params=clean_params,
                headers={"Authorization": self._authorization},
                timeout=self._config.agent_tool_timeout_sec,
                trust_env=False,
            )
            response.raise_for_status()
            payload = response.json()
            if payload.get("code") != 0:
                raise RuntimeError(payload.get("message") or f"工具返回错误码 {payload.get('code')}")
            result = ToolResult(
                tool=tool,
                ok=True,
                data=payload.get("data") or {},
                latency_ms=int((time.time() - started) * 1000),
            )
        except Exception as exc:  # noqa: BLE001 - 工具失败要降级而不是抛给用户
            logger.warning("工具 %s 调用失败: %s", tool, exc)
            result = ToolResult(
                tool=tool,
                ok=False,
                error=str(exc),
                latency_ms=int((time.time() - started) * 1000),
            )
        self.calls.append(
            {
                "tool": tool,
                "params": clean_params,
                "ok": result.ok,
                "latencyMs": result.latency_ms,
                "error": result.error or None,
            }
        )
        return result

    def alarm(self, *, alarm_id: str | None, order_id: str | None,
              device_id: str | None, limit: int = 3) -> ToolResult:
        return self._get(
            "get_alarm",
            "/api/agent/tools/alarm",
            {"alarmId": alarm_id, "orderId": order_id, "deviceId": device_id, "limit": limit},
        )

    def pipe(self, pipe_no: str) -> ToolResult:
        return self._get("get_pipe_profile", "/api/agent/tools/pipe", {"pipeNo": pipe_no})

    def search_pipes(self, *, road: str | None, material: str | None,
                     age_min: int | None = None, age_max: int | None = None,
                     diameter_min: int | None = None, diameter_max: int | None = None,
                     sort: str | None = None,
                     limit: int = 10) -> ToolResult:
        return self._get(
            "search_pipes",
            "/api/agent/tools/pipes",
            {
                "road": road,
                "material": material,
                "ageMin": age_min,
                "ageMax": age_max,
                "diameterMin": diameter_min,
                "diameterMax": diameter_max,
                "sort": sort,
                "limit": limit,
            },
        )

    def pipe_neighbors(self, pipe_no: str) -> ToolResult:
        return self._get(
            "get_pipe_neighbors", "/api/agent/tools/pipe-neighbors", {"pipeNo": pipe_no}
        )

    def search_pipes_v2(self, *, road: str | None = None, material: str | None = None,
                        material_enum: str | None = None, risk_levels: list[str] | None = None,
                        age_min: int | None = None, age_max: int | None = None,
                        diameter_min: int | None = None, diameter_max: int | None = None,
                        sort: str | None = None, limit: int = 10) -> ToolResult:
        params = {
            "road": road,
            "material": material,
            "materialEnum": material_enum,
            "ageMin": age_min,
            "ageMax": age_max,
            "diameterMin": diameter_min,
            "diameterMax": diameter_max,
            "sort": sort,
            "limit": limit,
        }
        if risk_levels:
            params["riskLevel"] = ",".join(risk_levels)
        return self._get("search_pipes", "/api/agent/tools/pipes", params)

    def aggregate_pipes(self, *, road: str | None = None, material: str | None = None,
                        material_enum: str | None = None, risk_levels: list[str] | None = None,
                        age_min: int | None = None, age_max: int | None = None,
                        diameter_min: int | None = None, diameter_max: int | None = None,
                        group_by: str = "risk_level", top_n: int = 10) -> ToolResult:
        params = {
            "road": road,
            "material": material,
            "materialEnum": material_enum,
            "ageMin": age_min,
            "ageMax": age_max,
            "diameterMin": diameter_min,
            "diameterMax": diameter_max,
            "groupBy": group_by,
            "topN": top_n,
        }
        if risk_levels:
            params["riskLevel"] = ",".join(risk_levels)
        return self._get("aggregate_pipes", "/api/agent/tools/pipes/aggregate", params)

    def pipe_neighbors_v2(self, pipe_no: str) -> ToolResult:
        return self._get(
            "get_pipe_neighbors_v2", "/api/agent/tools/pipe-neighbors-v2", {"pipeNo": pipe_no}
        )

    def topology_stats(self) -> ToolResult:
        return self._get("get_topology_stats", "/api/agent/tools/topology/stats", {})

    def repair_orders(self, *, keyword: str | None = None, month: int | None = None,
                      leak_level: int | None = None, road: str | None = None) -> ToolResult:
        return self._get(
            "query_repair_orders",
            "/api/agent/tools/repair-orders",
            {"keyword": keyword, "month": month, "leakLevel": leak_level, "road": road},
        )

    def repair_order_stats(self, *, group_by: str = "month", month: int | None = None,
                           leak_level: int | None = None, road: str | None = None,
                           top_n: int = 10) -> ToolResult:
        return self._get(
            "get_repair_order_stats",
            "/api/agent/tools/repair-orders/stats",
            {
                "groupBy": group_by,
                "month": month,
                "leakLevel": leak_level,
                "road": road,
                "topN": top_n,
            },
        )

    def trend(self, device_id: str, metric: str, minutes: int) -> ToolResult:
        return self._get(
            "get_trend",
            "/api/agent/tools/trend",
            {"deviceId": device_id, "metric": metric, "minutes": minutes},
        )

    def kb_rules(self, material: str | None, age: int | None) -> ToolResult:
        return self._get(
            "list_kb_rules",
            "/api/agent/tools/kb-rules",
            {"material": material, "age": age},
        )

    def dashboard(self) -> ToolResult:
        return self._get("get_dashboard_snapshot", "/api/agent/tools/dashboard", {})