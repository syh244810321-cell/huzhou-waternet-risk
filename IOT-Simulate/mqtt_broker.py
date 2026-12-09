"""
轻量级 MQTT 3.1.1 Broker（QoS 0，仅供本地 IoT 联调）。

不依赖 EMQ X / Mosquitto 等外部中间件，满足「纯 Python 模拟」要求。
"""

from __future__ import annotations

import logging
import socket
import struct
import threading
from typing import Callable

logger = logging.getLogger(__name__)

# MQTT 控制包类型（高 4 位）；SUBSCRIBE 固定头含 QoS1，比较时只取高 4 位
_CONNECT = 0x10
_CONNACK = 0x20
_PUBLISH = 0x30
_SUBSCRIBE = 0x80
_SUBACK = 0x90
_PINGREQ = 0xC0
_PINGRESP = 0xD0
_DISCONNECT = 0xE0


def _decode_remaining(data: bytes, start: int) -> tuple[int, int]:
    """解析 MQTT 剩余长度字段，返回 (remaining, next_index)。"""
    multiplier = 1
    value = 0
    idx = start
    while True:
        if idx >= len(data):
            raise ValueError("remaining length 不完整")
        encoded = data[idx]
        idx += 1
        value += (encoded & 0x7F) * multiplier
        if (encoded & 0x80) == 0:
            break
        multiplier *= 128
        if multiplier > 128 * 128 * 128:
            raise ValueError("remaining length 非法")
    return value, idx


def _encode_remaining(length: int) -> bytes:
    buf = bytearray()
    while True:
        digit = length % 128
        length //= 128
        if length > 0:
            digit |= 0x80
        buf.append(digit)
        if length == 0:
            break
    return bytes(buf)


def _read_string(data: bytes, start: int) -> tuple[str, int]:
    if start + 2 > len(data):
        raise ValueError("字符串长度字段缺失")
    length = struct.unpack("!H", data[start : start + 2])[0]
    start += 2
    end = start + length
    if end > len(data):
        raise ValueError("字符串内容不完整")
    return data[start:end].decode("utf-8"), end


class _ClientSession:
    """单个 MQTT 客户端连接会话。"""

    def __init__(self, conn: socket.socket, addr: tuple[str, int], broker: "MinimalMqttBroker") -> None:
        self.conn = conn
        self.addr = addr
        self.broker = broker
        self.client_id = ""
        self.subscriptions: list[str] = []
        self._alive = True

    def close(self) -> None:
        self._alive = False
        try:
            self.conn.close()
        except OSError:
            pass

    def run(self) -> None:
        self.conn.settimeout(1.0)
        buffer = b""
        try:
            while self._alive and self.broker.running:
                try:
                    chunk = self.conn.recv(4096)
                    if not chunk:
                        break
                    buffer += chunk
                    buffer = self._process_buffer(buffer)
                except socket.timeout:
                    continue
        except OSError:
            pass
        finally:
            self.broker.remove_session(self)
            self.close()

    def _process_buffer(self, buffer: bytes) -> bytes:
        while buffer:
            if len(buffer) < 2:
                break
            packet_type = buffer[0] & 0xF0
            try:
                remaining, idx = _decode_remaining(buffer, 1)
            except ValueError:
                break
            total = idx + remaining
            if len(buffer) < total:
                break
            packet = buffer[:total]
            buffer = buffer[total:]
            self._handle_packet(packet_type, packet, idx)
        return buffer

    def _handle_packet(self, packet_type: int, packet: bytes, payload_start: int) -> None:
        payload = packet[payload_start:]

        if packet_type == _CONNECT:
            self._handle_connect(payload)
        elif packet_type == _CONNACK:
            pass  # 本节点为 Broker，不处理 CONNACK
        elif packet_type == _PUBLISH:
            self._handle_publish(packet[0], payload)
        elif packet_type == _SUBSCRIBE:
            self._handle_subscribe(payload)
        elif packet_type == _PINGREQ:
            self._send(_PINGRESP, b"")
        elif packet_type == _DISCONNECT:
            self.close()
        else:
            logger.debug("忽略 MQTT 包 type=0x%02X from %s", packet_type, self.addr)

    def _handle_connect(self, payload: bytes) -> None:
        idx = 0
        _, idx = _read_string(payload, idx)  # protocol name
        if idx + 2 > len(payload):
            return
        idx += 2  # protocol level + connect flags
        if idx + 2 > len(payload):
            return
        idx += 2  # keep alive
        self.client_id, _ = _read_string(payload, idx)
        # CONNACK: session present=0, return code=0 (accepted)
        self._send(_CONNACK, b"\x00\x00")
        logger.info("MQTT 客户端已连接: clientId=%s, addr=%s", self.client_id, self.addr)

    def _handle_subscribe(self, payload: bytes) -> None:
        if len(payload) < 2:
            return
        packet_id = payload[0:2]
        idx = 2
        topics: list[str] = []
        while idx + 2 <= len(payload):
            topic, idx = _read_string(payload, idx)
            if idx >= len(payload):
                break
            qos = payload[idx]
            idx += 1
            topics.append(topic)
            if topic not in self.subscriptions:
                self.subscriptions.append(topic)
            logger.info("MQTT 订阅: clientId=%s, topic=%s, qos=%d", self.client_id, topic, qos)

        # SUBACK: 全部 QoS 0
        self._send(_SUBACK, packet_id + b"\x00" * len(topics))

    def _handle_publish(self, header_byte: int, payload: bytes) -> None:
        idx = 0
        topic, idx = _read_string(payload, idx)
        qos = (header_byte >> 1) & 0x03
        if qos > 0:
            idx += 2  # 跳过 packet id
        message = payload[idx:]
        logger.debug("MQTT 发布: topic=%s, bytes=%d", topic, len(message))
        self.broker.dispatch(topic, message, exclude=self)

    def deliver(self, topic: str, message: bytes) -> None:
        """向本客户端推送匹配主题的 PUBLISH（QoS 0）。"""
        if not self._match_any(topic):
            return
        topic_bytes = topic.encode("utf-8")
        variable = struct.pack("!H", len(topic_bytes)) + topic_bytes + message
        fixed = bytes([_PUBLISH]) + _encode_remaining(len(variable)) + variable
        try:
            self.conn.sendall(fixed)
        except OSError:
            self.close()

    def _match_any(self, topic: str) -> bool:
        for pattern in self.subscriptions:
            if _topic_matches(pattern, topic):
                return True
        return False

    def _send(self, packet_type: int, payload: bytes) -> None:
        try:
            self.conn.sendall(bytes([packet_type]) + _encode_remaining(len(payload)) + payload)
        except OSError:
            self.close()


def _topic_matches(pattern: str, topic: str) -> bool:
    """支持 MQTT 单层 (+) 与多层 (#) 通配符。"""
    pattern_parts = pattern.split("/")
    topic_parts = topic.split("/")
    return _match_parts(pattern_parts, topic_parts)


def _match_parts(pattern: list[str], topic: list[str]) -> bool:
    for i, part in enumerate(pattern):
        if part == "#":
            return True
        if i >= len(topic):
            return False
        if part != "+" and part != topic[i]:
            return False
    return len(pattern) == len(topic)


class MinimalMqttBroker:
    """线程化简易 MQTT Broker。"""

    def __init__(self, host: str = "127.0.0.1", port: int = 1883) -> None:
        self.host = host
        self.port = port
        self.running = False
        self._sessions: list[_ClientSession] = []
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None
        self._server: socket.socket | None = None

    def start(self) -> None:
        if self.running:
            return
        self.running = True
        self._thread = threading.Thread(target=self._serve, name="mqtt-broker", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self.running = False
        if self._server:
            try:
                self._server.close()
            except OSError:
                pass
        with self._lock:
            for session in list(self._sessions):
                session.close()
            self._sessions.clear()

    def remove_session(self, session: _ClientSession) -> None:
        with self._lock:
            if session in self._sessions:
                self._sessions.remove(session)

    def dispatch(self, topic: str, message: bytes, exclude: _ClientSession | None = None) -> None:
        with self._lock:
            targets = [s for s in self._sessions if s is not exclude]
        for session in targets:
            session.deliver(topic, message)

    def _serve(self) -> None:
        self._server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._server.bind((self.host, self.port))
        self._server.listen(16)
        self._server.settimeout(1.0)
        logger.info("MQTT Broker 已启动: %s:%d", self.host, self.port)

        while self.running:
            try:
                conn, addr = self._server.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            session = _ClientSession(conn, addr, self)
            with self._lock:
                self._sessions.append(session)
            threading.Thread(target=session.run, name=f"mqtt-client-{addr[1]}", daemon=True).start()

        logger.info("MQTT Broker 已停止")
