"""Python 图像质检 HTTP 适配层，供 Java 工单服务调用。"""

from __future__ import annotations

import base64
import binascii
import json
import logging
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread

from waternet_ai.photo_inspector import inspect_image

logger = logging.getLogger(__name__)
MAX_REQUEST_BYTES = 16 * 1024 * 1024


class PhotoInspectionServer:
    def __init__(self, host: str = "127.0.0.1", port: int = 8092) -> None:
        self._server = ThreadingHTTPServer((host, port), _build_handler())
        self._thread = Thread(target=self._server.serve_forever, name="photo-ai-http", daemon=True)

    def start(self) -> None:
        self._thread.start()
        logger.info("照片质检 HTTP 已启动: http://%s:%d", *self._server.server_address)

    def stop(self) -> None:
        self._server.shutdown()
        self._server.server_close()
        self._thread.join(timeout=2)
        logger.info("照片质检 HTTP 已停止")


def _build_handler() -> type[BaseHTTPRequestHandler]:
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self) -> None:  # noqa: N802 - stdlib handler API
            if self.path != "/health":
                self._write_json({"message": "not found"}, HTTPStatus.NOT_FOUND)
                return
            self._write_json({"status": "ok", "service": "photo-quality-v1"})

        def do_POST(self) -> None:  # noqa: N802 - stdlib handler API
            if self.path != "/api/photo/inspect":
                self._write_json({"message": "not found"}, HTTPStatus.NOT_FOUND)
                return

            try:
                content_length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                content_length = 0
            if content_length <= 0 or content_length > MAX_REQUEST_BYTES:
                self._write_json({"message": "请求体超过限制"}, HTTPStatus.REQUEST_ENTITY_TOO_LARGE)
                return

            try:
                payload = json.loads(self.rfile.read(content_length))
                encoded = payload.get("imageBase64")
                if not isinstance(encoded, str) or not encoded:
                    raise ValueError("imageBase64 不能为空")
                result = inspect_image(base64.b64decode(encoded, validate=True))
                self._write_json(result.to_dict())
            except (ValueError, json.JSONDecodeError, binascii.Error) as exc:
                self._write_json({"message": str(exc)}, HTTPStatus.BAD_REQUEST)

        def log_message(self, format: str, *args: object) -> None:
            logger.debug("photo-ai %s", format % args)

        def _write_json(self, body: dict[str, object], status: HTTPStatus = HTTPStatus.OK) -> None:
            encoded = json.dumps(body, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(encoded)))
            self.end_headers()
            self.wfile.write(encoded)

    return Handler
