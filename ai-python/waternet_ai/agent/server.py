"""智能问答 HTTP 服务（默认 127.0.0.1:8090）。

只由 Java 网关调用，端口绑定本机回环地址；不直接暴露给浏览器。
"""

from __future__ import annotations

import json
import logging
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from waternet_ai.agent.service import AgentService
from waternet_ai.config import AppConfig
from waternet_ai.kb import importer

logger = logging.getLogger(__name__)

_MAX_BODY = 256 * 1024


class AgentHttpServer:
    def __init__(self, config: AppConfig) -> None:
        self._config = config
        self._service = AgentService(config)
        self._server: ThreadingHTTPServer | None = None

    def start(self) -> None:
        if not self._config.agent_enabled:
            logger.info("智能问答已关闭（AGENT_ENABLED=false）")
            return
        self._prepare_knowledge()
        handler = _make_handler(self._service, self._config)
        self._server = ThreadingHTTPServer(
            (self._config.agent_http_host, self._config.agent_http_port), handler
        )
        self._server.daemon_threads = True
        thread = threading.Thread(target=self._server.serve_forever, name="agent-http", daemon=True)
        thread.start()
        logger.info(
            "智能问答服务已启动: http://%s:%s",
            self._config.agent_http_host,
            self._config.agent_http_port,
        )

    def stop(self) -> None:
        if self._server is not None:
            self._server.shutdown()
            self._server.server_close()
            self._server = None

    def _prepare_knowledge(self) -> None:
        if not self._config.agent_kb_auto_import:
            return
        try:
            current = importer.stats(self._config)
            if current.get("chunks", 0) == 0:
                logger.info("知识库为空，开始自动导入 README/docs ...")
                importer.import_all(self._config)
        except Exception as exc:  # noqa: BLE001 - 缺表/DB 不可用时问答仍可基于工具事实
            logger.warning("知识库自动导入跳过: %s", exc)


def _make_handler(service: AgentService, config: AppConfig):
    class Handler(BaseHTTPRequestHandler):
        server_version = "WaterNetAgent/1.0"

        def do_GET(self) -> None:  # noqa: N802 - BaseHTTPRequestHandler 约定
            if self.path.split("?")[0] == "/health":
                self._json(200, {
                    "status": "ok",
                    "service": "waternet-agent",
                    "model": config.deepseek_model if config.deepseek_enabled else "template",
                })
                return
            self._json(404, {"error": "not found"})

        def do_POST(self) -> None:  # noqa: N802
            path = self.path.split("?")[0]
            try:
                payload = self._read_json()
            except ValueError as exc:
                self._json(400, {"error": str(exc)})
                return

            if path == "/chat":
                authorization = self.headers.get("Authorization", "")
                payload["_authorization"] = authorization
                try:
                    result = service.answer(payload)
                except Exception as exc:  # noqa: BLE001
                    logger.exception("问答处理失败")
                    self._json(500, {"error": f"问答处理失败: {exc}"})
                    return
                self._json(200, result)
                return

            if path == "/kb/reload":
                try:
                    result = importer.import_all(config, force=True)
                    from waternet_ai.kb.store import KnowledgeBase

                    KnowledgeBase.invalidate()
                    self._json(200, result)
                except Exception as exc:  # noqa: BLE001
                    self._json(500, {"error": str(exc)})
                return

            self._json(404, {"error": "not found"})

        def _read_json(self) -> dict:
            raw = self._read_body()
            try:
                payload = json.loads(raw.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                raise ValueError("请求体不是合法 JSON") from exc
            if not isinstance(payload, dict):
                raise ValueError("请求体必须是 JSON 对象")
            return payload

        def _read_body(self) -> bytes:
            """兼容 Java RestClient 默认的 chunked 请求体。

            java.net.HttpURLConnection 在流式写出时使用 Transfer-Encoding: chunked，
            而 http.server 只认 Content-Length；不自行解码会读不到 body。
            """
            encoding = (self.headers.get("Transfer-Encoding") or "").lower()
            if "chunked" not in encoding:
                length = int(self.headers.get("Content-Length") or 0)
                if length <= 0 or length > _MAX_BODY:
                    raise ValueError("请求体为空或过大")
                return self.rfile.read(length)

            chunks: list[bytes] = []
            total = 0
            while True:
                line = self.rfile.readline(65536).strip()
                if not line:
                    raise ValueError("请求体分块格式错误")
                try:
                    size = int(line.split(b";", 1)[0], 16)
                except ValueError as exc:
                    raise ValueError("请求体分块长度非法") from exc
                if size == 0:
                    while True:  # 丢弃 trailer
                        trailer = self.rfile.readline(65536)
                        if trailer in (b"\r\n", b"\n", b""):
                            break
                    break
                total += size
                if total > _MAX_BODY:
                    raise ValueError("请求体过大")
                chunks.append(self.rfile.read(size))
                self.rfile.read(2)  # 块尾 CRLF
            raw = b"".join(chunks)
            if not raw:
                raise ValueError("请求体为空或过大")
            return raw

        def _json(self, status: int, body: dict) -> None:
            raw = json.dumps(body, ensure_ascii=False, default=str).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def log_message(self, fmt: str, *args) -> None:  # noqa: A003
            logger.debug("agent-http %s", fmt % args)

    return Handler