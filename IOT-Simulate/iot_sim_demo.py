#!/usr/bin/env python3
"""智慧水务 IoT 设备纯 Python 模拟器（演示版，不做水力计算）。

单进程多线程同时提供：
  1. 内置 MQTT Broker（替代 EMQ X，端口 1883）
  2. MQTT 无线设备发布（压力计 + 噪声记录仪）
  3. Modbus TCP 从站（电磁流量计，端口 5020）

与旧版 `iot_sim.py` 的区别：
- 不生成声学波形，不做时延/互相关/定位；噪声仪只上报主频与 dB。
- 设备台账、分区、压力/流量基线全部从 PostgreSQL 读取
  （`pipe_device` / `dma_zone` / `risk_pipe` 实际管段属性），Python 侧不再维护设备清单。
  实际数据同属一个分区，默认只跑湖州水务单分区；代码仍支持多分区。
- 泄漏只做“线性泄压下降”，不求解任何水力方程。

运行方式（在 IOT-Simulate 目录）：
  uv run python iot_sim_demo.py
  或
  .venv\\Scripts\\python.exe iot_sim_demo.py

联调顺序：
  1. 本脚本 → 2. Java 后端 → 3. Vue 前端看板
"""

from __future__ import annotations

import json
import logging
import os
import random
import signal
import sys
import threading
import time
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

import paho.mqtt.client as mqtt
from pymodbus.server import StartTcpServer
from pymodbus.simulator import DataType, SimData, SimDevice

import demo_model
from mqtt_broker import MinimalMqttBroker

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s - %(message)s",
    datefmt="%H:%M:%S",
)
logger = logging.getLogger("iot_sim_demo")

# ── 网络与协议常量（对齐 Java IotMessageProtocol）──────────────
MQTT_HOST = "127.0.0.1"
MQTT_PORT = 1883
MODBUS_HOST = "127.0.0.1"
MODBUS_PORT = 5020

PROTOCOL_VERSION = "1.0"
DATETIME_PATTERN = "%Y-%m-%d %H:%M:%S"
MQTT_TOPIC_PREFIX = "waternet/device/"
MQTT_TOPIC_SUFFIX = "/telemetry"

MODBUS_FLOW_SCALE = 100
MODBUS_PRESS_SCALE = 1000

FLOW_MIN, FLOW_MAX = 0.0, 500.0
PRESS_MIN, PRESS_MAX = 0.0, 1.6
NOISE_FREQ_MIN, NOISE_FREQ_MAX = 20.0, 2000.0
NOISE_DB_MIN, NOISE_DB_MAX = 20.0, 95.0

PUBLISH_INTERVAL_SEC = 5

# ── 可复现故障场景 ─────────────────────────────────────────────
SIM_SCENARIO = os.getenv("WATERNET_SIM_SCENARIO", "normal").strip().lower()
SIM_LEAK_ZONE_ID = int(os.getenv("WATERNET_SIM_LEAK_ZONE_ID", "1"))
SIM_LEAK_START_AFTER_SEC = float(os.getenv("WATERNET_SIM_LEAK_START_AFTER_SEC", "60"))
SIM_LEAK_RAMP_SEC = float(os.getenv("WATERNET_SIM_LEAK_RAMP_SEC", "180"))
SIM_LEAK_MAX_RATE = float(os.getenv("WATERNET_SIM_LEAK_MAX_RATE", "0.28"))
SIM_LEAK_PIPE = os.getenv("WATERNET_SIM_LEAK_PIPE", "").strip()


def _parse_zone_scenarios(raw: str) -> dict[int, str]:
    """解析 mixed 场景的按分区配置，格式如 "1=gradual,2=burst"。"""
    result: dict[int, str] = {}
    for part in raw.split(","):
        part = part.strip()
        if not part or "=" not in part:
            continue
        key, _, value = part.partition("=")
        try:
            result[int(key.strip())] = value.strip().lower()
        except ValueError:
            pass
    return result


SIM_SCENARIO_ZONES = _parse_zone_scenarios(os.getenv("WATERNET_SIM_SCENARIO_ZONES", ""))

# ── 演示设备清单：唯一来源是 PostgreSQL pipe_device ─────────────
# device_type：1=压力计，2=噪声/相关仪，4=电磁流量计（Modbus）
# 当前实际数据只有一个分区（湖州水务），默认 1 个 DMA × 14 台设备。


@dataclass(frozen=True)
class MqttDevice:
    client_id: str
    device_type: str          # pressure | noise
    label: str
    device_id: str
    zone_id: int


@dataclass(frozen=True)
class ModbusDevice:
    unit_id: int
    device_id: str
    label: str
    zone_id: int
    pipe_no: str


def _load_devices_from_postgres() -> tuple[tuple[MqttDevice, ...], tuple[ModbusDevice, ...]]:
    """从 pipe_device 读取台账，按 zone_id 分组；Modbus unitId 全库连续顺排。

    unitId 只由“分区顺序 + 分区内管段顺序”决定，管段顺序取自
    pipe_device.pipe_no（P-1 ~ P-6），因此六台流量计依次拿到 1~6。
    """
    with demo_model._pg_connect() as conn, conn.cursor() as cur:
        cur.execute(
            "SELECT device_id, device_name, device_type, mqtt_clientid, zone_id, pipe_no "
            "FROM pipe_device ORDER BY zone_id, device_id"
        )
        rows = cur.fetchall()

    zone_ids = sorted({row[4] for row in rows})
    mqtt_devices: list[MqttDevice] = []
    modbus_devices: list[ModbusDevice] = []

    def _pipe_order(pipe_no: str | None) -> int:
        try:
            return int((pipe_no or "").split("-")[-1])
        except ValueError:
            return 99

    for zone_id in zone_ids:
        zone_rows = [row for row in rows if row[4] == zone_id]
        flows = sorted(
            (row for row in zone_rows if row[2] == 4),
            key=lambda row: (_pipe_order(row[5]), row[0]),
        )
        for row in flows:
            modbus_devices.append(
                ModbusDevice(len(modbus_devices) + 1, row[0], row[1], zone_id, row[5])
            )

        for device_id, label, device_type, client_id, _zone, _pipe in zone_rows:
            if device_type == 1:
                mqtt_devices.append(MqttDevice(client_id, "pressure", label, device_id, zone_id))
            elif device_type == 2:
                mqtt_devices.append(MqttDevice(client_id, "noise", label, device_id, zone_id))

    if not modbus_devices or not mqtt_devices:
        raise RuntimeError(
            "pipe_device 中没有可用设备，请先启动 Java 后端完成演示数据初始化"
        )
    return tuple(mqtt_devices), tuple(modbus_devices)


# 基线/分区先按 PG 实际数据刷新，再加载设备台账
if not demo_model.load_from_postgres():
    raise RuntimeError(
        "PostgreSQL 不可用：模拟器需要从 dma_zone / pipe_device / risk_pipe 读取实际数据，"
        "请先启动数据库与 Java 后端完成初始化"
    )
logger.info(
    "已从 PostgreSQL 读取 %d 个分区、risk_pipe 实测基线 %.3f MPa / %.1f m³/h",
    len(demo_model.ZONE_BASELINE_MPA),
    next(iter(demo_model.ZONE_BASELINE_MPA.values())),
    next(iter(demo_model.ZONE_DEMAND_M3H.values())),
)

MQTT_DEVICES, MODBUS_DEVICES = _load_devices_from_postgres()

# 全局停止标志
_STOP = threading.Event()

# unit_id -> (flow_raw, press_raw)；由刷新线程写入，SimDevice.action 在每次读请求时同步
_register_cache: dict[int, tuple[int, int]] = {}
_SIM_STARTED_AT = time.monotonic()


# ── 通用工具 ───────────────────────────────────────────────────


def _now_str() -> str:
    return datetime.now().strftime(DATETIME_PATTERN)


def _clamp(value: float, low: float, high: float) -> float:
    return max(low, min(high, value))


# ── 泄漏场景 ───────────────────────────────────────────────────


def _injected_leak_rate(zone_id: int) -> float:
    """某个 DMA 当前注入的泄漏率；未注入（normal/预热期）返回 0。"""
    scenario = SIM_SCENARIO
    if SIM_SCENARIO == "mixed":
        scenario = SIM_SCENARIO_ZONES.get(zone_id, "normal")
    if scenario not in {"gradual", "burst"}:
        return 0.0

    elapsed = time.monotonic() - _SIM_STARTED_AT
    if elapsed < SIM_LEAK_START_AFTER_SEC:
        return 0.0
    if scenario == "burst":
        return SIM_LEAK_MAX_RATE

    progress = _clamp(
        (elapsed - SIM_LEAK_START_AFTER_SEC) / max(SIM_LEAK_RAMP_SEC, 1.0),
        0.0,
        1.0,
    )
    return SIM_LEAK_MAX_RATE * progress


# 背景产销差已移除：各流量计按各自管段份额独立出数，不再用漏损率反推进水量。


# ── 注入真值留痕 ───────────────────────────────────────────────
GROUND_TRUTH_PATH = Path(
    os.getenv("WATERNET_GROUND_TRUTH")
    or Path(__file__).resolve().parent.parent / "local-runtime" / "ground-truth.jsonl"
)
_RUN_ID = (
    os.getenv("WATERNET_DEMO_RUN_ID")
    or f"{time.strftime('%Y%m%d-%H%M%S')}-{os.getpid()}"
)
RUN_ID_MARKER = GROUND_TRUTH_PATH.parent / ".current-run-id"


def _publish_run_id() -> None:
    try:
        GROUND_TRUTH_PATH.parent.mkdir(parents=True, exist_ok=True)
        RUN_ID_MARKER.write_text(_RUN_ID, encoding="utf-8")
    except OSError as exc:
        logger.warning("轮次标识写入失败，回测将无法按轮过滤: %s", exc)


_publish_run_id()
_ground_truth_last: dict[int, float] = {}
_ground_truth_lock = threading.Lock()


def _record_ground_truth(zone_id: int) -> None:
    """注入泄漏率变化时补一条记录，避免按发布周期高频重复写盘。

    只记录注入泄漏（不含任何常态损耗），否则回测会把正常读数当成漏损。
    """
    rate = round(_injected_leak_rate(zone_id), 4)
    if _ground_truth_last.get(zone_id) == rate:
        return
    _ground_truth_last[zone_id] = rate
    scenario = (
        SIM_SCENARIO_ZONES.get(zone_id, "normal")
        if SIM_SCENARIO == "mixed"
        else SIM_SCENARIO
    )
    record = {
        "runId": _RUN_ID,
        "zoneId": zone_id,
        "scenario": scenario.strip().lower(),
        "leakRate": rate,
        "at": datetime.now().strftime(DATETIME_PATTERN),
        "pipeNo": demo_model.default_leak_pipe(zone_id, SIM_LEAK_PIPE) if rate > 0.0 else "",
    }
    try:
        GROUND_TRUTH_PATH.parent.mkdir(parents=True, exist_ok=True)
        with _ground_truth_lock, GROUND_TRUTH_PATH.open("a", encoding="utf-8") as sink:
            sink.write(json.dumps(record, ensure_ascii=False) + "\n")
    except OSError as exc:
        logger.warning("注入真值写入失败: %s", exc)


# ── 数据生成 ───────────────────────────────────────────────────

# 未分区设备的兜底压力基线（MPa）
DEFAULT_PRESS_BASELINE = 0.39
# 压力计量测抖动约 ±0.01 MPa
PRESS_MEASUREMENT_NOISE = 0.01
# 管段流量计的日内波动幅度与量测噪声（相对值）
FLOW_DAILY_SWING = 0.06
FLOW_MEASUREMENT_NOISE = 0.03
# 噪声：背景低于 Java 侧 42 dB 阈值，注入泄漏后随泄漏率升高
NOISE_BG_DB = (30.0, 40.0)
NOISE_LEAK_DB_BASE = 42.0
NOISE_LEAK_DB_GAIN = 70.0

_pressure_frame_cache: dict[tuple[int, str, float], dict[str, float]] = {}
_pressure_cache_lock = threading.Lock()


def _node_pressures(zone_id: int) -> dict[str, float]:
    """本帧该分区各节点的压力（MPa）。漏点位置与漏量由注入场景决定。"""
    rate = _injected_leak_rate(zone_id)
    pipe = demo_model.default_leak_pipe(zone_id, SIM_LEAK_PIPE) if rate > 0.01 else ""
    leak_q = round(demo_model.leak_flow_m3h(rate, zone_id), 2)
    key = (zone_id, pipe, leak_q)
    with _pressure_cache_lock:
        cached = _pressure_frame_cache.get(key)
        if cached is None:
            cached = demo_model.node_pressures_mpa(zone_id, pipe, leak_q)
            if len(_pressure_frame_cache) > 32:
                _pressure_frame_cache.clear()
            _pressure_frame_cache[key] = cached
        return cached


def _gen_pressure(device_id: str, zone_id: int = 0) -> float:
    """生成该设备所在管网节点的压力值（MPa）。压力基本平稳，泄漏时线性下降。"""
    if zone_id <= 0:
        base = DEFAULT_PRESS_BASELINE
        noise = random.uniform(-PRESS_MEASUREMENT_NOISE, PRESS_MEASUREMENT_NOISE)
        return round(_clamp(base + noise, PRESS_MIN, PRESS_MAX), 3)

    node = demo_model.node_id(zone_id, demo_model.pressure_sensor_node(device_id))
    value = _node_pressures(zone_id).get(node)
    if value is None:
        value = demo_model.ZONE_BASELINE_MPA.get(zone_id, DEFAULT_PRESS_BASELINE)

    noise = random.uniform(-PRESS_MEASUREMENT_NOISE, PRESS_MEASUREMENT_NOISE)
    return round(_clamp(value + noise, PRESS_MIN, PRESS_MAX), 3)


def _gen_pipe_flow(zone_id: int, pipe_no: str) -> float:
    """生成指定管段流量计的读数（m³/h）：管段份额 + 日内波动 + 量测噪声。

    若当前注入泄漏经过该管段（漏点所在管段或其上游），叠加漏量读数。
    """
    demand = demo_model.ZONE_DEMAND_M3H.get(zone_id, 131.6)
    share = demo_model.FLOW_BASE_SHARES.get(pipe_no, 0.1)
    base = demand * share

    rate = _injected_leak_rate(zone_id)
    if rate > 0.0:
        leak_pipe = demo_model.default_leak_pipe(zone_id, SIM_LEAK_PIPE)
        affected = (leak_pipe,) + demo_model.PIPE_UPSTREAM_PIPES.get(leak_pipe, ())
        if pipe_no in affected:
            base += demo_model.leak_flow_m3h(rate, zone_id)

    swing = random.uniform(-FLOW_DAILY_SWING, FLOW_DAILY_SWING)
    noise = random.uniform(-FLOW_MEASUREMENT_NOISE, FLOW_MEASUREMENT_NOISE)
    return round(_clamp(base * (1.0 + swing + noise), FLOW_MIN, FLOW_MAX), 2)


def _gen_noise(zone_id: int = 0) -> tuple[float, float]:
    """生成噪声主频（Hz）与声压级（dB）。不产出波形、不做定位。"""
    freq = _clamp(random.uniform(80.0, 350.0), NOISE_FREQ_MIN, NOISE_FREQ_MAX)
    db = random.uniform(*NOISE_BG_DB)
    injected = _injected_leak_rate(zone_id) if zone_id else 0.0
    if injected > 0.0:
        db = max(db, NOISE_LEAK_DB_BASE + NOISE_LEAK_DB_GAIN * injected)
    return round(freq, 1), round(_clamp(db, NOISE_DB_MIN, NOISE_DB_MAX), 1)


def _build_pressure_payload(device_id: str, zone_id: int = 0) -> str:
    payload = {
        "version": PROTOCOL_VERSION,
        "collectTime": _now_str(),
        "pressValue": _gen_pressure(device_id, zone_id),
    }
    return json.dumps(payload, ensure_ascii=False)


def _build_noise_payload(zone_id: int = 0) -> str:
    freq, db = _gen_noise(zone_id)
    payload = {
        "version": PROTOCOL_VERSION,
        "collectTime": _now_str(),
        "noiseFreq": freq,
        "noiseDb": db,
    }
    return json.dumps(payload, ensure_ascii=False)


# ── MQTT 发布线程 ─────────────────────────────────────────────


def _create_mqtt_publisher(client_id: str) -> mqtt.Client:
    client = mqtt.Client(
        callback_api_version=mqtt.CallbackAPIVersion.VERSION2,
        client_id=client_id,
        protocol=mqtt.MQTTv311,
    )

    def on_connect(client, userdata, flags, reason_code, properties=None):
        if reason_code == 0:
            logger.info("MQTT 发布端已连接 Broker: clientId=%s", client_id)
        else:
            logger.error("MQTT 发布端连接失败: clientId=%s, rc=%s", client_id, reason_code)

    client.on_connect = on_connect
    client.connect(MQTT_HOST, MQTT_PORT, keepalive=30)
    client.loop_start()
    return client


def _mqtt_publisher_loop(spec: MqttDevice) -> None:
    publisher_id = f"{spec.client_id}-pub"
    client = _create_mqtt_publisher(publisher_id)
    topic = f"{MQTT_TOPIC_PREFIX}{spec.client_id}{MQTT_TOPIC_SUFFIX}"

    logger.info("MQTT 发布线程已启动: %s (%s)", spec.label, topic)

    while not _STOP.is_set():
        try:
            if spec.device_type == "pressure":
                payload = _build_pressure_payload(spec.device_id, spec.zone_id)
            else:
                payload = _build_noise_payload(spec.zone_id)
            client.publish(topic, payload, qos=0)
            logger.info("[%s] 已发布 → %s", spec.label, payload)
        except Exception as exc:
            logger.warning("MQTT 发布异常 (%s): %s", spec.label, exc)
        _STOP.wait(PUBLISH_INTERVAL_SEC)

    client.loop_stop()
    client.disconnect()
    logger.info("MQTT 发布线程已停止: %s", spec.label)


# ── Modbus TCP 从站 ───────────────────────────────────────────


def _make_register_action(unit_id: int):
    """pymodbus SimRuntime 启动时会复制 SimData.values，须在 action 回调里写运行时寄存器。"""

    async def _action(
        _function_code: int,
        _start_address: int,
        _address: int,
        _count: int,
        current_registers: list[int],
        set_values: list[int] | list[bool] | None,
    ):
        if set_values is not None:
            return None
        flow_raw, press_raw = _register_cache.get(unit_id, (0, 0))
        if len(current_registers) >= 1:
            current_registers[0] = flow_raw
        if len(current_registers) >= 2:
            current_registers[1] = press_raw
        return None

    return _action


def _init_modbus_devices() -> list[SimDevice]:
    devices: list[SimDevice] = []
    for spec in MODBUS_DEVICES:
        # UINT16：流量 raw 最大 500×100=50000，须用无符号 16 位
        simdata = SimData(address=0, count=2, values=[0, 0], datatype=DataType.UINT16)
        _register_cache[spec.unit_id] = (0, 0)
        devices.append(
            SimDevice(
                id=spec.unit_id,
                simdata=[simdata],
                action=_make_register_action(spec.unit_id),
            )
        )
        logger.info("Modbus 从站已注册: unitId=%d, %s", spec.unit_id, spec.label)
    return devices


def _modbus_register_updater() -> None:
    """周期性刷新 Modbus 保持寄存器。

    P-1~P-6 每条管段一台流量计，管段归属读自 pipe_device.pipe_no；
    各表按 demo_model.FLOW_BASE_SHARES 的管段份额独立出数，
    不再做“进水 = 末梢合计 / (1 − 漏损率)”的产销差闭合。
    """
    logger.info("Modbus 寄存器刷新线程已启动，周期=%ds", PUBLISH_INTERVAL_SEC)

    by_zone: dict[int, list[ModbusDevice]] = {}
    for spec in MODBUS_DEVICES:
        by_zone.setdefault(spec.zone_id, []).append(spec)

    while not _STOP.is_set():
        for zone_id, specs in sorted(by_zone.items()):
            _record_ground_truth(zone_id)

            for spec in specs:
                flow = _gen_pipe_flow(zone_id, spec.pipe_no)
                press = _gen_pressure(spec.device_id, zone_id)
                flow_raw = int(round(flow * MODBUS_FLOW_SCALE))
                press_raw = int(round(press * MODBUS_PRESS_SCALE))
                _register_cache[spec.unit_id] = (flow_raw, press_raw)
                logger.info(
                    "[%s/%s] 寄存器更新 unitId=%d flow=%.2f press=%.3f (raw=%d,%d)",
                    spec.pipe_no, spec.label, spec.unit_id, flow, press,
                    flow_raw, press_raw,
                )

        _STOP.wait(PUBLISH_INTERVAL_SEC)

    logger.info("Modbus 寄存器刷新线程已停止")


def _run_modbus_server(devices: list[SimDevice]) -> None:
    logger.info("Modbus TCP 从站启动: %s:%d", MODBUS_HOST, MODBUS_PORT)
    try:
        StartTcpServer(context=devices, address=(MODBUS_HOST, MODBUS_PORT))
    except Exception as exc:
        if not _STOP.is_set():
            logger.error("Modbus TCP 从站异常退出: %s", exc)


# ── 主入口 ────────────────────────────────────────────────────


def _install_signal_handlers() -> None:
    def _handler(signum, frame):
        logger.info("收到退出信号 (%s)，正在关闭...", signum)
        _STOP.set()

    signal.signal(signal.SIGINT, _handler)
    if hasattr(signal, "SIGTERM"):
        signal.signal(signal.SIGTERM, _handler)


def main() -> None:
    _install_signal_handlers()

    print("=" * 60)
    print("  智慧水务 IoT 模拟器（演示版，不做水力计算）")
    print(f"  MQTT Broker : {MQTT_HOST}:{MQTT_PORT}")
    print(f"  Modbus TCP  : {MODBUS_HOST}:{MODBUS_PORT}")
    print(f"  发布周期    : {PUBLISH_INTERVAL_SEC}s")
    print(
        f"  仿真场景    : {SIM_SCENARIO}"
        f" (DMA={SIM_LEAK_ZONE_ID}, start={SIM_LEAK_START_AFTER_SEC:.0f}s)"
    )
    if SIM_SCENARIO == "mixed":
        print(f"  分区配置    : {SIM_SCENARIO_ZONES or '未设置（全部 normal）'}")
    for zone_id in sorted(demo_model.ZONE_BASELINE_MPA):
        print(
            f"  DMA {zone_id} {demo_model.ZONE_NAMES.get(zone_id, '')} 基线: "
            f"{demo_model.ZONE_BASELINE_MPA[zone_id]:.2f} MPa / "
            f"{demo_model.ZONE_DEMAND_M3H[zone_id]:.1f} m³/h"
        )
    print("  按 Ctrl+C 停止")
    print("=" * 60)

    broker = MinimalMqttBroker(MQTT_HOST, MQTT_PORT)
    broker.start()
    time.sleep(0.5)

    modbus_devices = _init_modbus_devices()
    threading.Thread(
        target=_run_modbus_server,
        args=(modbus_devices,),
        name="modbus-tcp-server",
        daemon=True,
    ).start()
    threading.Thread(target=_modbus_register_updater, name="modbus-updater", daemon=True).start()

    for spec in MQTT_DEVICES:
        threading.Thread(
            target=_mqtt_publisher_loop,
            args=(spec,),
            name=f"mqtt-{spec.client_id}",
            daemon=True,
        ).start()

    logger.info("所有模拟线程已启动，等待数据上报...")
    logger.info("注入真值留痕: %s", GROUND_TRUTH_PATH)

    try:
        while not _STOP.is_set():
            time.sleep(0.5)
    finally:
        _STOP.set()
        broker.stop()
        logger.info("IoT 模拟器已退出")


if __name__ == "__main__":
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    main()