#!/usr/bin/env python3
"""Integration tests for the M4 Debian orchestration plane.

The tests never need a real Android device.  A small in-process fake Android
HTTP server implements the subset of the M4 API that the Debian server proxies
and counts the requests it receives.  Each test gets fresh temporary upload,
data and web directories plus fresh servers.

Run from the repository root:

    python3 -m unittest discover -s debian/tests -v
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import http.client
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock

TESTS_DIR = Path(__file__).resolve().parent
SERVER_DIR = TESTS_DIR.parent
REPO_ROOT = SERVER_DIR.parent
CLI_PATH = SERVER_DIR / "mali-ai"
if str(SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(SERVER_DIR))

import ai_workstation as ws  # noqa: E402
from mali_ai_client import (  # noqa: E402
    MaliAIClient,
    MaliAIError,
    MaliSessionRequired,
)

try:
    import pypdf as _pypdf  # noqa: E402

    HAVE_PYPDF = True
except Exception:  # pragma: no cover - vendored dependency should exist
    HAVE_PYPDF = False

FAKE_TOKEN = "fake-android-token-9f2c7b1e4a6d"
FAKE_NEW_TOKEN = "fake-rotated-token-1a2b3c4d5e6f"
FAKE_MODEL_NAME = "FakeModel-Q4_K_M.gguf"


# ---------------------------------------------------------------------------
# Minimal PDF generator (for vendored pypdf page extraction)
# ---------------------------------------------------------------------------

def make_pdf(pages_text: list[str]) -> bytes:
    """Build a tiny valid PDF with Helvetica text on each page."""

    def escape(value: str) -> str:
        return (
            value.replace("\\", "\\\\")
            .replace("(", "\\(")
            .replace(")", "\\)")
        )

    objects: dict[int, str] = {}
    count = len(pages_text)
    kids = " ".join(f"{4 + 2 * index} 0 R" for index in range(count))
    objects[1] = "<< /Type /Catalog /Pages 2 0 R >>"
    objects[2] = f"<< /Type /Pages /Kids [{kids}] /Count {count} >>"
    objects[3] = "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
    for index, text in enumerate(pages_text):
        page_number = 4 + 2 * index
        content_number = 5 + 2 * index
        objects[page_number] = (
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
            f"/Resources << /Font << /F1 3 0 R >> >> "
            f"/Contents {content_number} 0 R >>"
        )
        content = f"BT /F1 12 Tf 72 720 Td ({escape(text)}) Tj ET\n"
        objects[content_number] = (
            f"<< /Length {len(content.encode('latin-1'))} >>\n"
            f"stream\n{content}endstream"
        )
    header = b"%PDF-1.4\n"
    body = bytearray()
    offsets: dict[int, int] = {}
    for number in sorted(objects):
        offsets[number] = len(header) + len(body)
        body += (
            f"{number} 0 obj\n".encode()
            + objects[number].encode("latin-1")
            + b"\nendobj\n"
        )
    xref_position = len(header) + len(body)
    object_count = max(objects) + 1
    xref = f"xref\n0 {object_count}\n0000000000 65535 f \n"
    for number in range(1, object_count):
        xref += f"{offsets[number]:010d} 00000 n \n"
    trailer = (
        f"trailer\n<< /Size {object_count} /Root 1 0 R >>\n"
        f"startxref\n{xref_position}\n%%EOF\n"
    )
    return header + bytes(body) + xref.encode() + trailer.encode()


# ---------------------------------------------------------------------------
# Fake Android HTTP server
# ---------------------------------------------------------------------------

class FakeAndroidState:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.token = FAKE_TOKEN
        self.calls: list[tuple[str, str]] = []
        self.auth_headers: list[str | None] = []
        self.chat_bodies: list[dict] = []
        self.sse_slow = False
        self.sse_first_sent = threading.Event()
        self.sse_release = threading.Event()
        self.model_loaded = True
        self.model_name = FAKE_MODEL_NAME
        self.omit_mali = False
        self.logs = [
            {
                "ts": 1700000000.0,
                "source": "android",
                "level": "info",
                "message": "fake android log line",
            }
        ]


class FakeAndroidHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"
    server_version = "FakeAndroid/1.0"
    sys_version = ""

    def log_message(self, format: str, *args) -> None:  # noqa: A002
        return

    @property
    def state(self) -> FakeAndroidState:
        return self.server.state  # type: ignore[attr-defined]

    # -- helpers -------------------------------------------------------
    def _record(self, method: str) -> None:
        path = urllib.parse.urlsplit(self.path).path
        with self.state.lock:
            self.state.calls.append((method, path))
            self.state.auth_headers.append(self.headers.get("Authorization"))

    def _authorized(self) -> bool:
        expected = "Bearer " + self.state.token
        supplied = self.headers.get("Authorization", "")
        return hmac.compare_digest(expected, supplied)

    def _send_json(self, status: int, payload: dict, request_id: str = "req_fake_json") -> None:
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("X-Request-Id", request_id)
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def _send_unauthorized(self) -> None:
        self._send_json(
            401,
            {
                "error": {
                    "code": "UNAUTHORIZED",
                    "message": "Android bearer token is invalid.",
                    "request_id": "req_fake_401",
                }
            },
            request_id="req_fake_401",
        )

    def _read_body(self) -> bytes:
        length = int(self.headers.get("Content-Length", "0") or "0")
        return self.rfile.read(length) if length > 0 else b""

    def _model(self, *, include_runtime: bool = True) -> dict:
        model = {
            "id": "model_fake",
            "name": self.state.model_name,
            "size": 123456789,
            "architecture": "fake-arch",
            "quantization": "Q4_K_M",
            "total_layers": 16,
            "recommended_gpu_layers": 8,
            "max_gpu_layers": 17,
            "parameter_count": 1170000000,
            "is_selected": True,
            "is_loaded": self.state.model_loaded,
        }
        if include_runtime:
            model.update(
                {
                    "requested_gpu_layers": 8,
                    "actual_gpu_layers": 8,
                    "selected_backend": "Vulkan",
                    "selected_device": "Vulkan0",
                    "selected_device_description": "Mali-Fake GPU",
                    "context_length": 2048,
                    "threads": 4,
                    "require_vulkan": True,
                    "cpu_only": False,
                }
            )
        return model

    def _engine_state(self) -> str:
        return "loaded" if self.state.model_loaded else "unloaded"

    def _send_chat_json(self, body: dict) -> None:
        max_tokens = body.get("max_tokens")
        if not isinstance(max_tokens, int) or isinstance(max_tokens, bool):
            max_tokens = 256
        generated = min(max_tokens, 5)
        payload: dict = {
            "id": "chatcmpl-fake",
            "object": "chat.completion",
            "created": 1700000000,
            "model": self.state.model_name,
            "choices": [
                {
                    "index": 0,
                    "message": {"role": "assistant", "content": "fake answer"},
                    "finish_reason": "stop",
                }
            ],
            "usage": {
                "prompt_tokens": 10,
                "completion_tokens": generated,
                "total_tokens": 10 + generated,
            },
        }
        if not self.state.omit_mali:
            payload["mali"] = {
                "request_id": "req_fake_chat",
                "prompt_tokens": 10,
                "generated_tokens": generated,
                "prompt_eval_ms": 100.0,
                "prompt_tokens_per_second": 100.0,
                "ttft_ms": 120.0,
                "generation_ms": 1000.0,
                "generation_tokens_per_second": 5.0,
                "total_elapsed_ms": 1100.0,
                "stop_reason": "stop",
                "messages_trimmed": 0,
                "config": {"temperature": body.get("temperature"), "max_tokens": max_tokens},
                "model_runtime": {
                    "model_name": self.state.model_name,
                    "actual_gpu_layers": 8,
                    "selected_device": "Vulkan0",
                },
            }
        self._send_json(200, payload, request_id="req_fake_chat_json")

    def _send_sse(self, body: dict) -> None:
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("X-Request-Id", "req_fake_sse")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        base = {
            "id": "chatcmpl-fake",
            "object": "chat.completion.chunk",
            "created": 1700000000,
            "model": self.state.model_name,
        }

        def emit(payload: dict) -> None:
            data = "data: " + json.dumps(payload, separators=(",", ":")) + "\n\n"
            self.wfile.write(data.encode("utf-8"))
            self.wfile.flush()

        try:
            emit(
                {
                    **base,
                    "choices": [
                        {"index": 0, "delta": {"role": "assistant"}, "finish_reason": None}
                    ],
                }
            )
            emit(
                {
                    **base,
                    "choices": [
                        {"index": 0, "delta": {"content": "one"}, "finish_reason": None}
                    ],
                }
            )
            if self.state.sse_slow:
                self.state.sse_first_sent.set()
                self.state.sse_release.wait(10.0)
            emit(
                {
                    **base,
                    "choices": [
                        {"index": 0, "delta": {"content": "two"}, "finish_reason": None}
                    ],
                }
            )
            emit(
                {
                    **base,
                    "choices": [
                        {"index": 0, "delta": {}, "finish_reason": "stop"}
                    ],
                }
            )
            stream_options = body.get("stream_options")
            if isinstance(stream_options, dict) and stream_options.get("include_usage"):
                emit(
                    {
                        "id": "chatcmpl-fake",
                        "object": "chat.completion.chunk",
                        "created": 1700000000,
                        "model": self.state.model_name,
                        "choices": [],
                        "usage": {
                            "prompt_tokens": 10,
                            "completion_tokens": 2,
                            "total_tokens": 12,
                        },
                    }
                )
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass

    # -- HTTP methods --------------------------------------------------
    def do_GET(self) -> None:
        self._record("GET")
        path = urllib.parse.urlsplit(self.path).path
        if not self._authorized():
            self._send_unauthorized()
            return
        if path == "/health":
            self._send_json(
                200,
                {
                    "ok": True,
                    "service": "mali-ai-workstation",
                    "version": "1.3.0",
                    "api_version": 1,
                    "probe": {
                        "loader_ok": True,
                        "instance_ok": True,
                        "mali_g615_mc2_identified": True,
                        "device_count": 1,
                    },
                    "backend": {
                        "libraries_loaded": True,
                        "backend_initialized": True,
                        "vulkan_plugin_loaded": True,
                        "cpu_plugin_loaded": True,
                        "vulkan_device_enumerated": True,
                        "gpu_offload_supported": True,
                    },
                    "engine": {
                        "state": self._engine_state(),
                        "model_id": "model_fake",
                        "model_name": self.state.model_name,
                        "model_loaded": self.state.model_loaded,
                        "generation_active": False,
                        "vulkan_available": True,
                    },
                },
            )
            return
        if path == "/api/v1/status":
            self._send_json(
                200,
                {
                    "ok": True,
                    "service": "mali-ai-workstation",
                    "version": "1.3.0",
                    "state": self._engine_state(),
                    "server_running": True,
                    "backend_initialized": True,
                    "vulkan_available": True,
                    "vulkan_plugin_loaded": True,
                    "cpu_plugin_loaded": True,
                    "model_selected": self._model(include_runtime=False),
                    "model_loaded": self._model() if self.state.model_loaded else None,
                    "context_ready": self.state.model_loaded,
                    "generation_active": False,
                    "cancellation_requested": False,
                    "unloading": False,
                    "last_error": None,
                    "last_request_id": "req_fake_status",
                    "settings": {
                        "gpu_layers": 8,
                        "context_length": 2048,
                        "batch_size": 128,
                        "micro_batch_size": 64,
                        "threads": 4,
                        "require_vulkan": True,
                    },
                },
            )
            return
        if path == "/api/v1/models":
            self._send_json(
                200,
                {
                    "ok": True,
                    "models": [self._model()],
                    "selected_model_id": "model_fake",
                    "loaded_model_id": "model_fake" if self.state.model_loaded else None,
                },
            )
            return
        if path == "/api/v1/models/current":
            self._send_json(
                200,
                {
                    "ok": True,
                    "model": self._model(),
                    "loaded": self.state.model_loaded,
                },
            )
            return
        if path == "/api/v1/devices":
            self._send_json(
                200,
                {
                    "ok": True,
                    "devices": [
                        {
                            "registry": "Vulkan",
                            "name": "Vulkan0",
                            "description": "Mali-Fake GPU",
                            "type": "IGPU",
                            "vulkan": True,
                        }
                    ],
                },
            )
            return
        if path == "/api/v1/logs":
            self._send_json(200, {"ok": True, "logs": self.state.logs, "count": len(self.state.logs)})
            return
        if path == "/api/v1/performance":
            self._send_json(200, {"ok": True, "source": "fake"})
            return
        if path == "/api/v1/diagnostics":
            self._send_json(200, {"ok": True, "source": "fake"})
            return
        if path == "/v1/models":
            self._send_json(
                200,
                {"object": "list", "data": [{"id": "current", "object": "model", "created": 0}]},
            )
            return
        self._send_json(
            404,
            {"error": {"code": "NOT_FOUND", "message": "Unknown fake route.", "request_id": "req_fake_404"}},
            request_id="req_fake_404",
        )

    def do_POST(self) -> None:
        self._record("POST")
        path = urllib.parse.urlsplit(self.path).path
        raw = self._read_body()
        if not self._authorized():
            self._send_unauthorized()
            return
        try:
            body = json.loads(raw.decode("utf-8")) if raw else {}
        except (UnicodeDecodeError, json.JSONDecodeError):
            self._send_json(
                400,
                {"error": {"code": "INVALID_JSON", "message": "Invalid JSON.", "request_id": "req_fake_400"}},
                request_id="req_fake_400",
            )
            return
        if not isinstance(body, dict):
            body = {}
        if path in {"/api/v1/chat/completions", "/v1/chat/completions"}:
            with self.state.lock:
                self.state.chat_bodies.append(body)
            if body.get("stream") is True:
                self._send_sse(body)
            else:
                self._send_chat_json(body)
            return
        if path == "/api/v1/models/load":
            self.state.model_loaded = True
            self._send_json(
                200,
                {
                    "ok": True,
                    "state": "loaded",
                    "model": self._model(include_runtime=False),
                    "runtime": self._model(),
                    "load_ms": 1.0,
                },
            )
            return
        if path == "/api/v1/models/unload":
            self.state.model_loaded = False
            self._send_json(200, {"ok": True, "state": "selected", "model_loaded": None})
            return
        if path == "/api/v1/models/select":
            self._send_json(
                200,
                {"ok": True, "model": self._model(include_runtime=False), "state": "selected"},
            )
            return
        if path == "/api/v1/generation/cancel":
            self._send_json(
                200, {"ok": True, "cancelled": True, "generation_active": True}
            )
            return
        if path == "/api/v1/context/reset":
            self._send_json(200, {"ok": True, "context_reset": True})
            return
        if path == "/api/v1/generate":
            self._send_json(
                200,
                {
                    "ok": True,
                    "text": "fake generated text",
                    "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2},
                    "mali": {},
                },
            )
            return
        self._send_json(
            404,
            {"error": {"code": "NOT_FOUND", "message": "Unknown fake route.", "request_id": "req_fake_404"}},
            request_id="req_fake_404",
        )


class FakeAndroidServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def start_fake_android(token: str = FAKE_TOKEN) -> FakeAndroidServer:
    server = FakeAndroidServer(("127.0.0.1", 0), FakeAndroidHandler)
    state = FakeAndroidState()
    state.token = token
    server.state = state  # type: ignore[attr-defined]
    thread = threading.Thread(
        target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
    )
    thread.start()
    return server


# ---------------------------------------------------------------------------
# Shared test stack
# ---------------------------------------------------------------------------

WEB_INDEX = (
    "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
    "<meta name=\"mali-csrf\" content=\"{{CSRF_TOKEN}}\">"
    "<title>M4 Test UI</title>"
    "<link rel=\"stylesheet\" href=\"style.css\"></head>"
    "<body><h1>M4</h1><script src=\"app.js\"></script></body></html>"
)


class StackTestCase(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.tmp_path = Path(self.tmp.name)
        self.upload_dir = self.tmp_path / "uploads"
        self.data_dir = self.tmp_path / "data"
        self.web_dir = self.tmp_path / "web"
        self.web_dir.mkdir(parents=True)
        (self.web_dir / "index.html").write_text(WEB_INDEX, encoding="utf-8")
        (self.web_dir / "app.js").write_text('console.log("m4 ui");\n', encoding="utf-8")
        (self.web_dir / "style.css").write_text("body{color:#fff}\n", encoding="utf-8")

        self.android = start_fake_android()
        android_port = int(self.android.server_address[1])
        self.config = ws.ServerConfig.from_env(
            android_url=f"http://127.0.0.1:{android_port}",
            host="127.0.0.1",
            port=0,
            upload_dir=str(self.upload_dir),
            data_dir=str(self.data_dir),
            web_dir=str(self.web_dir),
            max_upload_mb=25.0,
            chunk_size=ws.DEFAULT_CHUNK_SIZE,
            chunk_overlap=ws.DEFAULT_CHUNK_OVERLAP,
            max_chunks_per_file=ws.DEFAULT_MAX_CHUNKS_PER_FILE,
            max_json_body=ws.DEFAULT_MAX_JSON_BODY,
            debug=False,
        )
        self.server = ws.create_server(self.config)
        self.port = int(self.server.server_address[1])
        self.base_url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(
            target=self.server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True
        )
        self.thread.start()
        self.csrf = self.session_status_json()["csrf_token"]

    def tearDown(self) -> None:
        if self.android is not None:
            self.android.state.sse_release.set()
        try:
            self.server.shutdown()
        except Exception:
            pass
        try:
            self.server.server_close()
        except Exception:
            pass
        if self.android is not None:
            try:
                self.android.shutdown()
            except Exception:
                pass
            try:
                self.android.server_close()
            except Exception:
                pass
        try:
            self.thread.join(timeout=5)
        except Exception:
            pass
        self.tmp.cleanup()

    # -- fake control --------------------------------------------------
    def stop_android(self) -> None:
        if self.android is None:
            return
        self.android.state.sse_release.set()
        try:
            self.android.shutdown()
        except Exception:
            pass
        try:
            self.android.server_close()
        except Exception:
            pass
        self.android = None

    def clear_fake_calls(self) -> None:
        assert self.android is not None
        with self.android.state.lock:
            self.android.state.calls.clear()
            self.android.state.auth_headers.clear()

    # -- HTTP helpers --------------------------------------------------
    def _request(
        self,
        method: str,
        path: str,
        body: bytes | None = None,
        headers: dict | None = None,
        timeout: float = 15.0,
    ) -> tuple[int, dict, bytes]:
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=timeout)
        try:
            connection.request(method, path, body=body, headers=headers or {})
            response = connection.getresponse()
            data = response.read()
            response_headers = {
                str(name).lower(): str(value) for name, value in response.getheaders()
            }
            return response.status, response_headers, data
        finally:
            connection.close()

    def json_request(
        self,
        method: str,
        path: str,
        payload: dict | None = None,
        *,
        csrf: bool = False,
        cli: bool = False,
        headers: dict | None = None,
        raw_body: bytes | None = None,
    ) -> tuple[int, dict, dict | None, bytes]:
        request_headers = dict(headers or {})
        body = raw_body
        if payload is not None:
            body = json.dumps(payload).encode("utf-8")
            request_headers.setdefault("Content-Type", "application/json")
        if csrf:
            request_headers["X-CSRF-Token"] = self.csrf
        if cli:
            request_headers["X-Mali-CLI"] = "1"
        status, response_headers, data = self._request(
            method, path, body=body, headers=request_headers
        )
        parsed = None
        if data:
            try:
                parsed = json.loads(data.decode("utf-8"))
            except Exception:
                parsed = None
        return status, response_headers, parsed, data

    def session_status_json(self) -> dict:
        status, _headers, data = self._request("GET", "/api/session/status")
        self.assertEqual(status, 200)
        return json.loads(data.decode("utf-8"))

    def configure_session(self, token: str = FAKE_TOKEN) -> dict:
        status, _headers, data, raw = self.json_request(
            "POST", "/api/session", {"token": token}, csrf=True
        )
        self.assertEqual(status, 200, raw)
        self.assertTrue(data["configured"])
        return data

    def upload_file(
        self,
        name: str,
        content: bytes | str,
        *,
        path: str = "/api/debian/upload",
        csrf: bool = True,
    ) -> tuple[int, dict, dict | None, bytes]:
        if isinstance(content, str):
            content = content.encode("utf-8")
        query = urllib.parse.urlencode({"name": name})
        request_headers = {"Content-Type": "application/octet-stream"}
        if csrf:
            request_headers["X-CSRF-Token"] = self.csrf
        status, response_headers, data = self._request(
            "POST", path + "?" + query, body=content, headers=request_headers
        )
        parsed = None
        if data:
            try:
                parsed = json.loads(data.decode("utf-8"))
            except Exception:
                parsed = None
        return status, response_headers, parsed, data

    def download_file(self, file_id: str) -> tuple[int, dict, bytes]:
        return self._request("GET", f"/api/debian/files/{file_id}/download")

    # -- client / CLI helpers -----------------------------------------
    def run_cli(self, *arguments: str, env: dict | None = None, timeout: float = 60.0):
        environment = dict(os.environ)
        environment.pop("MALI_ANDROID_TOKEN", None)
        environment["MALI_WORKSTATION_URL"] = self.base_url
        if env:
            environment.update(env)
        return subprocess.run(
            [sys.executable, str(CLI_PATH), "--url", self.base_url, *arguments],
            capture_output=True,
            text=True,
            env=environment,
            timeout=timeout,
            cwd=str(REPO_ROOT),
        )


# ---------------------------------------------------------------------------
# Proxy, session and streaming tests
# ---------------------------------------------------------------------------

class ProxyAndSessionTests(StackTestCase):
    def test_proxy_requires_session_token(self) -> None:
        status, headers, data, raw = self.json_request("GET", "/api/v1/models")
        self.assertEqual(status, 401, raw)
        self.assertEqual(data["error"]["code"], "SESSION_TOKEN_REQUIRED")
        self.assertEqual(headers["x-request-id"], data["error"]["request_id"])
        self.assertEqual(self.android.state.calls, [])

    def test_proxy_forwards_allowlisted_route_and_bearer(self) -> None:
        self.configure_session()
        self.clear_fake_calls()
        status, headers, data, raw = self.json_request("GET", "/api/v1/models")
        self.assertEqual(status, 200, raw)
        self.assertEqual(data["selected_model_id"], "model_fake")
        self.assertEqual(self.android.state.calls, [("GET", "/api/v1/models")])
        self.assertEqual(
            self.android.state.auth_headers[-1], "Bearer " + FAKE_TOKEN
        )
        self.assertEqual(headers["x-request-id"], "req_fake_json")
        self.assertNotIn("authorization", headers)
        self.assertNotIn(FAKE_TOKEN, raw.decode("utf-8"))

    def test_allowlist_blocks_unknown_and_wrong_method(self) -> None:
        self.configure_session()
        self.clear_fake_calls()
        status, _headers, data, raw = self.json_request("GET", "/api/v1/private")
        self.assertEqual(status, 404, raw)
        self.assertEqual(data["error"]["code"], "NOT_FOUND")
        status, _headers, data, raw = self.json_request("GET", "/api/v1/models/load")
        self.assertEqual(status, 405, raw)
        self.assertEqual(data["error"]["code"], "METHOD_NOT_ALLOWED")
        status, _headers, data, raw = self.json_request(
            "DELETE", "/api/v1/models", csrf=True
        )
        self.assertEqual(status, 405, raw)
        self.assertEqual(self.android.state.calls, [])

    def test_android_401_maps_and_clears_session(self) -> None:
        self.configure_session()
        self.android.state.token = FAKE_NEW_TOKEN
        status, _headers, data, raw = self.json_request("GET", "/api/v1/models")
        self.assertEqual(status, 401, raw)
        self.assertEqual(data["error"]["code"], "ANDROID_UNAUTHORIZED")
        session = self.session_status_json()
        self.assertFalse(session["configured"])
        self.assertEqual(session["android"], "unauthorized")
        self.configure_session(FAKE_NEW_TOKEN)
        status, _headers, data, raw = self.json_request("GET", "/api/v1/models")
        self.assertEqual(status, 200, raw)

    def test_android_offline_proxy_maps_503(self) -> None:
        self.configure_session()
        self.stop_android()
        status, _headers, data, raw = self.json_request("GET", "/api/v1/models")
        self.assertEqual(status, 503, raw)
        self.assertEqual(data["error"]["code"], "ANDROID_OFFLINE")

    def test_session_post_offline_maps_503(self) -> None:
        self.stop_android()
        status, _headers, data, raw = self.json_request(
            "POST", "/api/session", {"token": FAKE_TOKEN}, csrf=True
        )
        self.assertEqual(status, 503, raw)
        self.assertEqual(data["error"]["code"], "ANDROID_OFFLINE")

    def test_session_post_rejects_bad_token(self) -> None:
        status, _headers, data, raw = self.json_request(
            "POST", "/api/session", {"token": "definitely-not-the-token"}, csrf=True
        )
        self.assertEqual(status, 401, raw)
        self.assertEqual(data["error"]["code"], "ANDROID_UNAUTHORIZED")
        session = self.session_status_json()
        self.assertFalse(session["configured"])
        self.assertEqual(session["android"], "offline")

    def test_sse_streaming_passthrough_is_incremental(self) -> None:
        self.configure_session()
        self.android.state.sse_slow = True
        self.android.state.sse_release.clear()
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5.0)
        body = json.dumps(
            {
                "model": "current",
                "messages": [{"role": "user", "content": "hi"}],
                "stream": True,
                "max_tokens": 4,
            }
        ).encode("utf-8")
        try:
            connection.request(
                "POST",
                "/v1/chat/completions",
                body=body,
                headers={
                    "Content-Type": "application/json",
                    "X-CSRF-Token": self.csrf,
                },
            )
            response = connection.getresponse()
            self.assertEqual(response.status, 200)
            self.assertTrue(
                response.getheader("Content-Type", "").startswith("text/event-stream")
            )
            self.assertEqual(response.getheader("Cache-Control"), "no-store")
            self.assertEqual(response.getheader("X-Request-Id"), "req_fake_sse")
            buffer = b""
            while b'"one"' not in buffer:
                line = response.readline()
                self.assertTrue(
                    line,
                    "Debian buffered the SSE body instead of forwarding it incrementally",
                )
                buffer += line
            # The upstream fake is still waiting to send "two".  If Debian had
            # buffered the whole response, this point could not be reached.
            self.android.state.sse_release.set()
            rest = response.read()
            complete = buffer + rest
            self.assertIn(b'"two"', complete)
            self.assertIn(b"data: [DONE]", complete)
        finally:
            self.android.state.sse_release.set()
            connection.close()

    def test_host_and_origin_validation(self) -> None:
        status, _headers, data, raw = self.json_request(
            "GET", "/api/session/status", headers={"Host": "evil.example"}
        )
        self.assertEqual(status, 403, raw)
        self.assertEqual(data["error"]["code"], "FORBIDDEN")
        status, _headers, data, raw = self.json_request(
            "GET", "/api/session/status", headers={"Host": f"127.0.0.1:1"}
        )
        self.assertEqual(status, 403, raw)
        status, _headers, data, raw = self.json_request(
            "GET", "/api/session/status", headers={"Origin": "http://evil.example"}
        )
        self.assertEqual(status, 403, raw)
        status, _headers, data, raw = self.json_request(
            "GET", "/api/session/status", headers={"Origin": self.base_url}
        )
        self.assertEqual(status, 200, raw)
        status, _headers, data, raw = self.json_request(
            "GET",
            "/api/session/status",
            headers={
                "Host": f"localhost:{self.port}",
                "Origin": f"http://localhost:{self.port}",
            },
        )
        self.assertEqual(status, 200, raw)

    def test_error_request_id_matches_header(self) -> None:
        status, headers, data, raw = self.json_request(
            "GET", "/api/v1/models", headers={"Origin": "http://evil.example"}
        )
        self.assertEqual(status, 403, raw)
        self.assertEqual(headers["x-request-id"], data["error"]["request_id"])
        status, headers, data, raw = self.json_request("GET", "/api/nope")
        self.assertEqual(status, 404, raw)
        self.assertEqual(data["error"]["code"], "NOT_FOUND")
        self.assertEqual(headers["x-request-id"], data["error"]["request_id"])


# ---------------------------------------------------------------------------
# CSRF, host/origin, redaction and upload-safety tests
# ---------------------------------------------------------------------------

class SecurityTests(StackTestCase):
    def test_csrf_and_cli_protections(self) -> None:
        payload = {"title": "csrf test", "messages": []}
        status, _headers, data, raw = self.json_request(
            "POST", "/api/debian/conversations", payload
        )
        self.assertEqual(status, 403, raw)
        self.assertEqual(data["error"]["code"], "CSRF_FAILED")
        status, _headers, data, raw = self.json_request(
            "POST",
            "/api/debian/conversations",
            payload,
            headers={"X-CSRF-Token": "wrong-token"},
        )
        self.assertEqual(status, 403, raw)
        status, _headers, data, raw = self.json_request(
            "POST", "/api/debian/conversations", payload, csrf=True
        )
        self.assertEqual(status, 200, raw)
        status, _headers, data, raw = self.json_request(
            "POST",
            "/api/debian/conversations",
            {"title": "cli test", "messages": []},
            cli=True,
        )
        self.assertEqual(status, 200, raw)
        status, _headers, data, raw = self.json_request(
            "POST",
            "/api/debian/conversations",
            {"title": "cli origin test", "messages": []},
            cli=True,
            headers={"Origin": self.base_url},
        )
        self.assertEqual(status, 403, raw)
        self.assertEqual(data["error"]["code"], "CSRF_FAILED")
        status, _headers, data, raw = self.json_request(
            "POST",
            "/api/debian/conversations",
            {"title": "cli bad origin", "messages": []},
            cli=True,
            headers={"Origin": "http://evil.example"},
        )
        self.assertEqual(status, 403, raw)
        self.assertEqual(data["error"]["code"], "FORBIDDEN")

    def test_upload_requires_csrf(self) -> None:
        status, _headers, data, raw = self.upload_file(
            "no-csrf.txt", "hello", csrf=False
        )
        self.assertEqual(status, 403, raw)
        self.assertEqual(data["error"]["code"], "CSRF_FAILED")

    def test_token_not_persisted_or_logged(self) -> None:
        self.configure_session()
        self.json_request("GET", "/api/v1/models")
        self.upload_file("persist.txt", "plain document body")
        self.json_request(
            "POST",
            "/api/debian/chat",
            {
                "messages": [{"role": "user", "content": "hello"}],
                "stream": False,
            },
            csrf=True,
        )
        for path in self.tmp_path.rglob("*"):
            if path.is_file():
                self.assertNotIn(
                    FAKE_TOKEN.encode("utf-8"),
                    path.read_bytes(),
                    f"session token unexpectedly persisted in {path}",
                )
        for entry in self.server.app.logs.snapshot(500):
            self.assertNotIn(FAKE_TOKEN, entry["message"])
        status, _headers, body = self._request("GET", "/api/session/status")
        self.assertEqual(status, 200)
        self.assertNotIn(FAKE_TOKEN, body.decode("utf-8"))
        status, _headers, body = self._request("GET", "/")
        self.assertNotIn(FAKE_TOKEN, body.decode("utf-8"))
        status, headers, body = self._request("GET", "/api/v1/models")
        self.assertEqual(status, 200)
        self.assertNotIn(FAKE_TOKEN, body.decode("utf-8"))
        self.assertNotIn("authorization", headers)
        status, _headers, body = self._request("GET", "/api/debian/logs?limit=500")
        self.assertEqual(status, 200)
        self.assertNotIn(FAKE_TOKEN, body.decode("utf-8"))

    def test_logs_redact_secrets_and_prompt_content(self) -> None:
        self.configure_session()
        self.server.app.logs.add(
            "info",
            f"Authorization: Bearer {FAKE_TOKEN} "
            "content://com.example/files/42 token=querysecret",
        )
        self.json_request(
            "GET",
            "/api/debian/retrieval?" + urllib.parse.urlencode({"q": "PROMPT_SECRET_QUERY"}),
        )
        self.json_request(
            "POST",
            "/api/debian/chat",
            {
                "messages": [{"role": "user", "content": "PROMPT_SECRET_BODY"}],
                "stream": False,
            },
            csrf=True,
        )
        status, _headers, body = self._request("GET", "/api/debian/logs?limit=500")
        self.assertEqual(status, 200)
        text = body.decode("utf-8")
        self.assertNotIn(FAKE_TOKEN, text)
        self.assertNotIn("content://com.example", text)
        self.assertNotIn("querysecret", text)
        self.assertNotIn("PROMPT_SECRET_QUERY", text)
        self.assertNotIn("PROMPT_SECRET_BODY", text)

    def test_redact_text_patterns(self) -> None:
        raw = (
            f"Authorization: Bearer {FAKE_TOKEN} "
            "content://com.example/doc?x=1 token=abc123 password=hunter2"
        )
        cleaned = ws.redact_text(raw, [FAKE_TOKEN])
        self.assertNotIn(FAKE_TOKEN, cleaned)
        self.assertNotIn("content://com.example", cleaned)
        self.assertNotIn("abc123", cleaned)
        self.assertNotIn("hunter2", cleaned)
        self.assertIn("[REDACTED]", cleaned)

    def test_static_ui_csrf_injection_and_traversal(self) -> None:
        self.assertEqual(
            ws.inject_csrf_meta(
                '<meta name="mali-csrf" content="{{CSRF_TOKEN}}">', "csrf-value"
            ),
            '<meta name="mali-csrf" content="csrf-value">',
        )
        status, headers, body = self._request("GET", "/")
        self.assertEqual(status, 200)
        self.assertIn("text/html", headers["content-type"])
        text = body.decode("utf-8")
        self.assertIn(f'<meta name="mali-csrf" content="{self.csrf}">', text)
        self.assertNotIn(FAKE_TOKEN, text)

        status, headers, body = self._request("GET", "/app.js")
        self.assertEqual(status, 200)
        self.assertEqual(headers["content-type"], "text/javascript; charset=utf-8")
        self.assertIn(b'console.log("m4 ui")', body)

        status, headers, body = self._request("GET", "/style.css")
        self.assertEqual(status, 200)
        self.assertEqual(headers["content-type"], "text/css; charset=utf-8")

        status, headers, body = self._request("GET", "/ui/")
        self.assertEqual(status, 200)
        self.assertIn(f'<meta name="mali-csrf" content="{self.csrf}">', body.decode("utf-8"))
        status, headers, body = self._request("GET", "/ui/app.js")
        self.assertEqual(status, 200)
        self.assertEqual(headers["content-type"], "text/javascript; charset=utf-8")

        (self.tmp_path / "secret.txt").write_text("top secret outside web", encoding="utf-8")
        for path in (
            "/..%2Fsecret.txt",
            "/%2e%2e/secret.txt",
            "/..%5Csecret.txt",
            "/ui/../secret.txt",
            "/ui/%2e%2e/secret.txt",
        ):
            status, _headers, body = self._request("GET", path)
            self.assertEqual(status, 404, f"{path} should not escape the web root")
            self.assertNotIn(b"top secret", body)

    def test_oversized_upload_rejected_without_reading_body(self) -> None:
        declared = self.config.max_upload_bytes + 1
        request = (
            f"POST /api/debian/upload?name=big.txt HTTP/1.1\r\n"
            f"Host: 127.0.0.1:{self.port}\r\n"
            f"X-CSRF-Token: {self.csrf}\r\n"
            "Content-Type: application/octet-stream\r\n"
            f"Content-Length: {declared}\r\n"
            "Connection: close\r\n\r\n"
        ).encode("ascii")
        sock = socket.create_connection(("127.0.0.1", self.port), timeout=5.0)
        try:
            sock.sendall(request)
            chunks = []
            while True:
                data = sock.recv(65536)
                if not data:
                    break
                chunks.append(data)
        finally:
            sock.close()
        response = b"".join(chunks)
        self.assertIn(b"413", response.split(b"\r\n", 1)[0], response[:200])
        status, _headers, data, raw = self.json_request("GET", "/api/debian/files")
        self.assertEqual(status, 200, raw)
        self.assertEqual(data["files"], [])

    def test_upload_path_traversal_names(self) -> None:
        status, _headers, data, raw = self.upload_file("../../evil.txt", "hello traversal")
        self.assertEqual(status, 200, raw)
        file = data["file"]
        self.assertEqual(file["name"], "evil.txt")
        self.assertTrue(file["id"].startswith("file_"))
        self.assertFalse((self.tmp_path / "evil.txt").exists())
        row = self.server.app.documents.get_file(file["id"])
        stored_path = self.upload_dir / row["stored_name"]
        self.assertTrue(stored_path.is_file())
        self.assertEqual(stored_path.parent.resolve(), self.upload_dir.resolve())

        status, _headers, data, raw = self.upload_file("..\\..\\windows.txt", "backslash")
        self.assertEqual(status, 200, raw)
        self.assertEqual(data["file"]["name"], "windows.txt")

        status, _headers, data, raw = self.upload_file("sub/dir/deep.txt", "slashes")
        self.assertEqual(status, 200, raw)
        self.assertEqual(data["file"]["name"], "deep.txt")

        status, _headers, data, raw = self.upload_file("..", "dotdot")
        self.assertEqual(status, 200, raw)
        self.assertEqual(data["file"]["name"], "upload.bin")

        for bad_path in (
            "/api/debian/files/..%2F..%2Fetc%2Fpasswd",
            "/api/debian/files/..%2F..%2Fetc%2Fpasswd/download",
        ):
            status, _headers, data, raw = self.json_request("GET", bad_path)
            self.assertEqual(status, 404, raw)
            self.assertEqual(data["error"]["code"], "NOT_FOUND")


# ---------------------------------------------------------------------------
# Document extraction, chunking, retrieval and conversation tests
# ---------------------------------------------------------------------------

class DocumentTests(StackTestCase):
    def _upload_and_get(self, name: str, content: bytes | str) -> dict:
        status, _headers, data, raw = self.upload_file(name, content)
        self.assertEqual(status, 200, raw)
        return data["file"]

    def test_upload_markdown_extraction_chunking_provenance(self) -> None:
        content = (
            "# Alpha Heading\n\n"
            + "alpha sentence. " * 150
            + "\n\n## Beta Section\n\n"
            + "beta sentence. " * 150
            + " uniquezebra."
        )
        status, _headers, data, raw = self.upload_file("notes.md", content)
        self.assertEqual(status, 200, raw)
        file = data["file"]
        self.assertEqual(file["status"], "processed")
        self.assertEqual(file["kind"], "markdown")
        self.assertEqual(file["page_count"], 1)
        self.assertGreaterEqual(file["chunk_count"], 3)
        self.assertEqual(file["chunk_settings"]["chunk_size_chars"], 1200)
        self.assertEqual(file["chunk_settings"]["overlap_chars"], 200)
        self.assertEqual(data["name"], "notes.md")
        self.assertEqual(data["size"], len(content.encode("utf-8")))
        self.assertEqual(file["extractor"], "markdown (utf-8)")

        status, _headers, detail, raw = self.json_request(
            "GET", f"/api/debian/files/{file['id']}"
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(detail["chunk_count"], file["chunk_count"])
        self.assertEqual(len(detail["pages"]), 1)
        self.assertEqual(detail["pages"][0]["page"], 1)
        self.assertIn("uniquezebra", detail["pages"][0]["text"])

        query = urllib.parse.urlencode(
            {"q": "uniquezebra", "file_ids": file["id"]}
        )
        status, _headers, retrieval, raw = self.json_request(
            "GET", "/api/debian/retrieval?" + query
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(len(retrieval["sources"]), 1)
        source = retrieval["sources"][0]
        self.assertEqual(source["file_id"], file["id"])
        self.assertEqual(source["file_name"], "notes.md")
        self.assertEqual(source["page"], 1)
        self.assertEqual(source["file_sha256"], file["sha256"])
        self.assertTrue(source["chunk_id"].startswith("chk_"))
        self.assertGreater(source["score"], 0)
        self.assertIn("uniquezebra", source["text"])
        self.assertEqual(source["heading"], "Beta Section")
        self.assertIn("beta sentence", source["preview"])
        self.assertEqual(
            ws.make_chunk_id(
                file["sha256"],
                source["page"],
                source["chunk_index"],
                source["text"],
                ws.ChunkSettings(),
            ),
            source["chunk_id"],
            "chunk IDs must derive from file hash/page/index/text/settings",
        )

        query = urllib.parse.urlencode({"q": "alpha", "file_ids": file["id"]})
        status, _headers, retrieval, raw = self.json_request(
            "GET", "/api/debian/retrieval?" + query
        )
        self.assertEqual(status, 200, raw)
        self.assertTrue(
            any(s.get("heading") == "Alpha Heading" for s in retrieval["sources"])
        )
        self.assertTrue(all(s["page"] == 1 for s in retrieval["sources"]))

        status, download_headers, downloaded = self.download_file(file["id"])
        self.assertEqual(status, 200)
        self.assertEqual(downloaded, content.encode("utf-8"))
        self.assertIn("attachment;", download_headers["content-disposition"])

    def test_reprocess_keeps_original_and_stable_chunk_ids(self) -> None:
        content = "stable sentence with uniquezebra repeated. " * 150
        file = self._upload_and_get("stable.md", content)
        query = urllib.parse.urlencode(
            {"q": "uniquezebra", "file_ids": file["id"]}
        )
        status, _headers, first, raw = self.json_request(
            "GET", "/api/debian/retrieval?" + query
        )
        self.assertEqual(status, 200, raw)
        ids_first = [source["chunk_id"] for source in first["sources"]]
        self.assertTrue(ids_first)

        status, headers, downloaded_before = self.download_file(file["id"])
        self.assertEqual(status, 200)
        status, _headers, processed, raw = self.json_request(
            "POST", f"/api/debian/files/{file['id']}/process", csrf=True
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(processed["file"]["status"], "processed")
        self.assertEqual(processed["file"]["sha256"], file["sha256"])

        status, _headers, second, raw = self.json_request(
            "GET", "/api/debian/retrieval?" + query
        )
        self.assertEqual(status, 200, raw)
        ids_second = [source["chunk_id"] for source in second["sources"]]
        self.assertEqual(ids_first, ids_second)

        status, _headers, downloaded_after = self.download_file(file["id"])
        self.assertEqual(status, 200)
        self.assertEqual(downloaded_before, downloaded_after)
        self.assertEqual(downloaded_after, content.encode("utf-8"))

    def test_text_encoding_fallback_and_html_script_stripping(self) -> None:
        file = self._upload_and_get("latin.txt", "caf\xe9 cr\xe8me".encode("latin-1"))
        self.assertEqual(file["status"], "processed")
        status, _headers, detail, _raw = self.json_request(
            "GET", f"/api/debian/files/{file['id']}"
        )
        self.assertEqual(status, 200)
        self.assertIn("café crème", detail["pages"][0]["text"])

        file = self._upload_and_get("utf16.txt", "hello utf16".encode("utf-16"))
        status, _headers, detail, _raw = self.json_request(
            "GET", f"/api/debian/files/{file['id']}"
        )
        self.assertEqual(status, 200)
        self.assertIn("hello utf16", detail["pages"][0]["text"])

        html_content = (
            "<html><head><style>body{color:red}</style>"
            "<script>alert('scriptsecret')</script></head>"
            "<body><p>Visible HTML text</p>"
            "<noscript>noscriptsecret</noscript></body></html>"
        )
        file = self._upload_and_get("page.html", html_content)
        self.assertEqual(file["status"], "processed")
        status, _headers, detail, _raw = self.json_request(
            "GET", f"/api/debian/files/{file['id']}"
        )
        self.assertEqual(status, 200)
        extracted = detail["pages"][0]["text"]
        self.assertIn("Visible HTML text", extracted)
        self.assertNotIn("scriptsecret", extracted)
        self.assertNotIn("noscriptsecret", extracted)
        self.assertNotIn("color:red", extracted)

    @unittest.skipUnless(HAVE_PYPDF, "vendored pypdf is unavailable")
    def test_pdf_page_aware_chunks(self) -> None:
        page_one = (
            "Page one alpha "
            + "alpha beta gamma. " * 120
            + "uniquezebraone."
        )
        page_two = (
            "Page two delta "
            + "delta epsilon zeta. " * 40
            + "uniquezebratwo."
        )
        pdf = make_pdf([page_one, page_two])
        file = self._upload_and_get("two-pages.pdf", pdf)
        self.assertEqual(file["status"], "processed")
        self.assertEqual(file["kind"], "pdf")
        self.assertEqual(file["page_count"], 2)
        self.assertGreaterEqual(file["chunk_count"], 2)
        self.assertTrue(file["extractor"].startswith("pypdf "))
        self.assertEqual(file["sha256"], hashlib.sha256(pdf).hexdigest())

        status, _headers, detail, raw = self.json_request(
            "GET", f"/api/debian/files/{file['id']}"
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual([page["page"] for page in detail["pages"]], [1, 2])
        self.assertIn("uniquezebraone", detail["pages"][0]["text"])
        self.assertIn("uniquezebratwo", detail["pages"][1]["text"])

        for term, expected_page in (
            ("uniquezebraone", 1),
            ("uniquezebratwo", 2),
        ):
            query = urllib.parse.urlencode({"q": term, "file_ids": file["id"]})
            status, _headers, retrieval, raw = self.json_request(
                "GET", "/api/debian/retrieval?" + query
            )
            self.assertEqual(status, 200, raw)
            self.assertTrue(retrieval["sources"], term)
            self.assertTrue(
                all(source["page"] == expected_page for source in retrieval["sources"]),
                f"{term} should come from page {expected_page}",
            )
            self.assertTrue(any(term in source["text"] for source in retrieval["sources"]))

        status, _headers, downloaded = self.download_file(file["id"])
        self.assertEqual(status, 200)
        self.assertEqual(downloaded, pdf)

    @unittest.skipUnless(HAVE_PYPDF, "vendored pypdf is unavailable")
    def test_pdf_scanned_marked_no_extractable_text(self) -> None:
        pdf = make_pdf([""])
        file = self._upload_and_get("scanned.pdf", pdf)
        self.assertEqual(file["status"], "no_extractable_text")
        self.assertEqual(file["kind"], "pdf")
        self.assertEqual(file["page_count"], 1)
        self.assertEqual(file["chunk_count"], 0)
        self.assertIn("OCR", file["error"])
        self.assertIn("scanned", file["error"].lower())

    def test_pdf_missing_dependency_reports_unsupported(self) -> None:
        real_import = __import__

        def blocked_import(name, *args, **kwargs):
            if name == "pypdf":
                raise ImportError("simulated missing vendored pypdf")
            return real_import(name, *args, **kwargs)

        with mock.patch("builtins.__import__", side_effect=blocked_import):
            with self.assertRaises(ws.UnsupportedFormat) as context:
                ws.extract_pdf(self.tmp_path / "not-needed.pdf")
        self.assertIn("pypdf", str(context.exception).lower())
        self.assertTrue((SERVER_DIR / "vendor" / "pypdf" / "LICENSE").is_file())

    def test_unsupported_docx_marked(self) -> None:
        status, _headers, data, raw = self.upload_file(
            "report.docx", b"PK\x03\x04 fake docx bytes"
        )
        self.assertEqual(status, 200, raw)
        file = data["file"]
        self.assertEqual(file["status"], "unsupported")
        self.assertEqual(file["chunk_count"], 0)
        self.assertEqual(file["page_count"], 0)
        self.assertIsNone(file["chunk_settings"])
        self.assertIn(".docx", file["error"])
        self.assertIn("supported", file["error"].lower())

    def test_retrieval_selection_determinism_and_top_k(self) -> None:
        first = self._upload_and_get(
            "a.txt", "apples bananas sharedterm. " * 20
        )
        second = self._upload_and_get(
            "b.txt", "quantum physics sharedterm. " * 20
        )
        query = urllib.parse.urlencode({"q": "sharedterm", "top_k": "1"})
        status, _headers, one, raw = self.json_request(
            "GET", "/api/debian/retrieval?" + query
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(len(one["sources"]), 1)
        status, _headers, two, raw = self.json_request(
            "GET", "/api/debian/retrieval?" + query
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(
            [(s["chunk_id"], s["score"]) for s in one["sources"]],
            [(s["chunk_id"], s["score"]) for s in two["sources"]],
        )
        self.assertGreater(one["sources"][0]["score"], 0)
        self.assertEqual(
            one["sources"][0]["file_sha256"],
            first["sha256"] if one["sources"][0]["file_id"] == first["id"] else second["sha256"],
        )

        query = urllib.parse.urlencode(
            {"q": "apples", "file_ids": second["id"]}
        )
        status, _headers, none, raw = self.json_request(
            "GET", "/api/debian/retrieval?" + query
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(none["sources"], [])
        self.assertIn("No relevant chunks", none["note"])

        query = urllib.parse.urlencode(
            {"q": "apples", "file_ids": first["id"]}
        )
        status, _headers, selected, raw = self.json_request(
            "GET", "/api/debian/retrieval?" + query
        )
        self.assertEqual(status, 200, raw)
        self.assertTrue(selected["sources"])
        self.assertTrue(
            all(s["file_id"] == first["id"] for s in selected["sources"])
        )
        self.assertTrue(
            all(s["file_name"] == "a.txt" and s["page"] == 1 for s in selected["sources"])
        )

        query = urllib.parse.urlencode({"q": "zzzzunmatchedterm"})
        status, _headers, unmatched, raw = self.json_request(
            "GET", "/api/debian/retrieval?" + query
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(unmatched["sources"], [])

        query = urllib.parse.urlencode({"q": "x", "file_ids": "../../etc/passwd"})
        status, _headers, bad, raw = self.json_request(
            "GET", "/api/debian/retrieval?" + query
        )
        self.assertEqual(status, 422, raw)
        self.assertEqual(bad["error"]["code"], "INVALID_PARAMETER")

        query = urllib.parse.urlencode({"q": "x", "top_k": "999"})
        status, _headers, bad, raw = self.json_request(
            "GET", "/api/debian/retrieval?" + query
        )
        self.assertEqual(status, 422, raw)

    def test_delete_and_clear_chunks_semantics(self) -> None:
        file = self._upload_and_get("delete-me.txt", "delete me uniquezebra. " * 30)
        row = self.server.app.documents.get_file(file["id"])
        original = self.server.app.documents._original_path(row)
        self.assertTrue(original.is_file())

        status, _headers, data, raw = self.json_request(
            "DELETE", f"/api/debian/files/{file['id']}/chunks", csrf=True
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(data["file"]["status"], "uploaded")
        self.assertEqual(data["file"]["chunk_count"], 0)
        self.assertTrue(original.is_file())
        status, _headers, downloaded = self.download_file(file["id"])
        self.assertEqual(status, 200)
        self.assertEqual(downloaded, b"delete me uniquezebra. " * 30)

        status, _headers, processed, raw = self.json_request(
            "POST", f"/api/debian/files/{file['id']}/process", csrf=True
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(processed["file"]["status"], "processed")

        status, _headers, data, raw = self.json_request(
            "DELETE",
            f"/api/debian/files/{file['id']}?delete_original=false",
            csrf=True,
        )
        self.assertEqual(status, 200, raw)
        self.assertFalse(data["deleted_original"])
        self.assertEqual(data["file"]["status"], "uploaded")
        self.assertTrue(original.is_file())

        status, _headers, processed, raw = self.json_request(
            "POST", f"/api/debian/files/{file['id']}/process", csrf=True
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(processed["file"]["status"], "processed")

        status, _headers, data, raw = self.json_request(
            "DELETE",
            f"/api/debian/files/{file['id']}?delete_original=true",
            csrf=True,
        )
        self.assertEqual(status, 200, raw)
        self.assertTrue(data["deleted_original"])
        self.assertIsNone(data["file"])
        self.assertFalse(original.exists())
        status, _headers, data, raw = self.json_request(
            "GET", f"/api/debian/files/{file['id']}"
        )
        self.assertEqual(status, 404, raw)

        status, _headers, data, raw = self.json_request(
            "DELETE", f"/api/debian/files/{file['id']}/chunks", csrf=True
        )
        self.assertEqual(status, 404, raw)

        file2 = self._upload_and_get("bad-delete.txt", "another file")
        status, _headers, data, raw = self.json_request(
            "DELETE",
            f"/api/debian/files/{file2['id']}?delete_original=maybe",
            csrf=True,
        )
        self.assertEqual(status, 422, raw)

    def test_rag_chat_nonstream_and_no_sources(self) -> None:
        document = "The project codename is zephyrquartz and nothing else."
        file = self._upload_and_get("project.md", document)

        messages = [
            {"role": "system", "content": "Be concise."},
            {"role": "user", "content": "What is the project codename zephyrquartz?"},
        ]
        status, _headers, data, raw = self.json_request(
            "POST",
            "/api/debian/chat",
            {
                "messages": messages,
                "file_ids": [file["id"]],
                "top_k": 4,
                "temperature": 0,
                "max_tokens": 32,
                "stream": False,
            },
            csrf=True,
        )
        self.assertEqual(status, 401, raw)
        self.assertEqual(data["error"]["code"], "SESSION_TOKEN_REQUIRED")

        self.configure_session()
        status, headers, data, raw = self.json_request(
            "POST",
            "/api/debian/chat",
            {
                "messages": messages,
                "file_ids": [file["id"]],
                "top_k": 4,
                "temperature": 0,
                "max_tokens": 32,
                "stream": False,
            },
            csrf=True,
        )
        self.assertEqual(status, 200, raw)
        self.assertTrue(data["ok"])
        self.assertEqual(data["answer"], "fake answer")
        self.assertEqual(len(data["sources"]), 1)
        self.assertEqual(data["sources"][0]["file_id"], file["id"])
        self.assertEqual(data["sources"][0]["page"], 1)
        self.assertIn("usage", data)
        self.assertIn("mali", data)
        self.assertEqual(headers["x-mali-retrieval"], "found")
        header_sources = self._decode_sources(headers["x-mali-sources"])
        self.assertEqual(header_sources[0]["file_id"], file["id"])
        self.assertEqual(header_sources[0]["page"], 1)

        with self.android.state.lock:
            sent = self.android.state.chat_bodies[-1]
        sent_messages = sent["messages"]
        self.assertEqual(sent_messages[0]["role"], "system")
        self.assertIn("document_excerpt", sent_messages[0]["content"])
        self.assertIn("zephyrquartz", sent_messages[0]["content"])
        self.assertIn("project.md", sent_messages[0]["content"])
        self.assertEqual(sent_messages[1], messages[0])
        self.assertEqual(sent_messages[2], messages[1])
        self.assertNotIn("file_ids", sent)
        self.assertNotIn("top_k", sent)

        status, headers, data, raw = self.json_request(
            "POST",
            "/api/debian/chat",
            {
                "messages": [
                    {"role": "user", "content": "zzzzunmatchedterm999"}
                ],
                "file_ids": [file["id"]],
                "stream": False,
            },
            csrf=True,
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(data["sources"], [])
        self.assertEqual(headers["x-mali-retrieval"], "none")
        self.assertEqual(self._decode_sources(headers["x-mali-sources"]), [])
        with self.android.state.lock:
            sent = self.android.state.chat_bodies[-1]
        self.assertTrue(
            all("document_excerpt" not in str(message.get("content")) for message in sent["messages"])
        )

    def test_rag_chat_streaming_headers_and_incremental(self) -> None:
        file = self._upload_and_get(
            "stream.md", "zephyrstream is the streaming codename. " * 20
        )
        self.configure_session()
        self.android.state.sse_slow = True
        self.android.state.sse_release.clear()
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5.0)
        body = json.dumps(
            {
                "messages": [
                    {"role": "user", "content": "Tell me about zephyrstream."}
                ],
                "file_ids": [file["id"]],
                "stream": True,
                "max_tokens": 8,
            }
        ).encode("utf-8")
        try:
            connection.request(
                "POST",
                "/api/debian/chat",
                body=body,
                headers={
                    "Content-Type": "application/json",
                    "X-CSRF-Token": self.csrf,
                },
            )
            response = connection.getresponse()
            self.assertEqual(response.status, 200)
            self.assertTrue(
                response.getheader("Content-Type", "").startswith("text/event-stream")
            )
            self.assertEqual(response.getheader("X-Mali-Retrieval"), "found")
            sources = self._decode_sources(response.getheader("X-Mali-Sources"))
            self.assertTrue(sources)
            self.assertEqual(sources[0]["file_id"], file["id"])
            self.assertEqual(sources[0]["page"], 1)
            self.assertIn("text", sources[0])
            self.assertIn("preview", sources[0])

            buffer = b""
            while b'"one"' not in buffer:
                line = response.readline()
                self.assertTrue(line, "RAG stream ended before the first content chunk")
                buffer += line
            self.android.state.sse_release.set()
            rest = response.read()
            complete = buffer + rest
            self.assertIn(b'"two"', complete)
            self.assertIn(b"data: [DONE]", complete)
        finally:
            self.android.state.sse_release.set()
            connection.close()

        with self.android.state.lock:
            sent = self.android.state.chat_bodies[-1]
        self.assertEqual(sent["messages"][0]["role"], "system")
        self.assertIn("zephyrstream", sent["messages"][0]["content"])
        self.assertIn("stream.md", sent["messages"][0]["content"])
        self.assertEqual(sent["messages"][1]["role"], "user")

    def test_conversation_crud_and_safe_ids(self) -> None:
        messages = [
            {
                "role": "user",
                "content": "hello conversation",
                "attachments": [{"id": "file_0123456789abcdef"}],
                "sources": [],
                "metrics": {"tokens": 3},
            },
            {
                "role": "assistant",
                "content": "hi",
                "documents": [],
                "retrieval": {"sources": []},
                "error": None,
                "finish_reason": "stop",
            },
        ]
        status, _headers, data, raw = self.json_request(
            "POST",
            "/api/debian/conversations",
            {
                "id": None,
                "title": "First chat",
                "messages": messages,
                "model_id": "model_fake",
                "settings": {"temperature": 0, "max_tokens": 32},
            },
            csrf=True,
        )
        self.assertEqual(status, 200, raw)
        conversation = data["conversation"]
        conversation_id = conversation["id"]
        self.assertRegex(conversation_id, r"^conv_[0-9a-f]{16}$")
        self.assertEqual(conversation["messages"], messages)
        self.assertEqual(conversation["title"], "First chat")
        conversation_file = self.data_dir / "conversations" / f"{conversation_id}.json"
        self.assertTrue(conversation_file.is_file())
        persisted = json.loads(conversation_file.read_text(encoding="utf-8"))
        self.assertEqual(persisted["messages"], messages)

        status, _headers, data, raw = self.json_request(
            "GET", "/api/debian/conversations"
        )
        self.assertEqual(status, 200, raw)
        summaries = data["conversations"]
        self.assertEqual(len(summaries), 1)
        self.assertEqual(summaries[0]["id"], conversation_id)
        self.assertEqual(summaries[0]["message_count"], 2)

        status, _headers, data, raw = self.json_request(
            "GET", f"/api/debian/conversations/{conversation_id}"
        )
        self.assertEqual(status, 200, raw)
        self.assertEqual(data["conversation"]["messages"], messages)

        status, _headers, data, raw = self.json_request(
            "POST",
            "/api/debian/conversations",
            {"id": conversation_id, "title": "Renamed chat", "model_id": "model_two"},
            csrf=True,
        )
        self.assertEqual(status, 200, raw)
        updated = data["conversation"]
        self.assertEqual(updated["title"], "Renamed chat")
        self.assertEqual(updated["model_id"], "model_two")
        self.assertEqual(updated["messages"], messages)
        self.assertEqual(updated["created_at"], conversation["created_at"])

        status, _headers, data, raw = self.json_request(
            "POST",
            "/api/debian/conversations",
            {"id": "conv_0000000000000000", "title": "missing"},
            csrf=True,
        )
        self.assertEqual(status, 404, raw)
        status, _headers, data, raw = self.json_request(
            "POST",
            "/api/debian/conversations",
            {"id": "../escape", "title": "bad id", "messages": []},
            csrf=True,
        )
        self.assertEqual(status, 404, raw)
        self.assertFalse((self.data_dir / "escape.json").exists())

        for bad_path in (
            "/api/debian/conversations/..%2F..%2Fescape",
            "/api/debian/conversations/conv_0000000000000000",
        ):
            status, _headers, data, raw = self.json_request("GET", bad_path)
            self.assertEqual(status, 404, raw)

        status, _headers, data, raw = self.json_request(
            "DELETE", f"/api/debian/conversations/{conversation_id}", csrf=True
        )
        self.assertEqual(status, 200, raw)
        self.assertFalse(conversation_file.exists())
        status, _headers, data, raw = self.json_request(
            "GET", f"/api/debian/conversations/{conversation_id}"
        )
        self.assertEqual(status, 404, raw)

        # Invalid conversation payloads are rejected rather than stored.
        status, _headers, data, raw = self.json_request(
            "POST",
            "/api/debian/conversations",
            {"title": "bad", "messages": "not-a-list"},
            csrf=True,
        )
        self.assertEqual(status, 422, raw)

    def test_legacy_files_and_upload_alias(self) -> None:
        status, _headers, data, raw = self.upload_file(
            "legacy.txt", "legacy upload content", path="/api/upload"
        )
        self.assertEqual(status, 200, raw)
        file = data["file"]
        self.assertEqual(data["name"], "legacy.txt")
        self.assertEqual(data["size"], len(b"legacy upload content"))
        self.assertEqual(file["status"], "processed")

        status, _headers, data, raw = self.json_request("GET", "/api/files")
        self.assertEqual(status, 200, raw)
        self.assertEqual(len(data["files"]), 1)
        self.assertEqual(
            set(data["files"][0].keys()), {"id", "name", "size", "status"}
        )
        self.assertEqual(data["files"][0]["name"], "legacy.txt")
        self.assertEqual(data["files"][0]["status"], "processed")

        status, _headers, data, raw = self.json_request("GET", "/api/debian/files")
        self.assertEqual(status, 200, raw)
        self.assertEqual(data["files"][0]["id"], file["id"])

    @staticmethod
    def _decode_sources(value: str | None) -> list:
        if not value:
            return []
        padding = "=" * (-len(value) % 4)
        raw = base64.urlsafe_b64decode(value + padding)
        parsed = json.loads(raw.decode("utf-8"))
        return parsed if isinstance(parsed, list) else []


# ---------------------------------------------------------------------------
# Python client tests
# ---------------------------------------------------------------------------

class ClientTests(StackTestCase):
    def test_client_requires_session_and_env_flow(self) -> None:
        with mock.patch.dict(os.environ, {"MALI_ANDROID_TOKEN": ""}, clear=False):
            client = MaliAIClient(base_url=self.base_url)
            with self.assertRaises(MaliSessionRequired):
                client.status()

        with mock.patch.dict(
            os.environ, {"MALI_ANDROID_TOKEN": FAKE_TOKEN}, clear=False
        ):
            client = MaliAIClient(base_url=self.base_url)
            health = client.status()
            self.assertTrue(health["ok"])
            self.assertEqual(health["engine"]["state"], "loaded")
            status = client.session_status()
            self.assertTrue(status["configured"])
            self.assertEqual(status["android"], "online")
            models = client.models()
            self.assertEqual(models["selected_model_id"], "model_fake")
            engine = client.engine_status()
            self.assertEqual(engine["state"], "loaded")
            self.assertEqual(engine["model_loaded"]["context_length"], 2048)

            nonstream = client.chat("hello")
            self.assertEqual(nonstream["answer"], "fake answer")
            stream = client.chat("hello", stream=True)
            text = "".join(stream.iter_text())
            self.assertEqual(text, "onetwo")
            self.assertTrue(stream.request_id)

    def test_client_chat_streaming_sources(self) -> None:
        with mock.patch.dict(
            os.environ, {"MALI_ANDROID_TOKEN": FAKE_TOKEN}, clear=False
        ):
            client = MaliAIClient(base_url=self.base_url)
            client.status()
            document = self._upload_via_client(
                client, "client-doc.md", "clientzephyr is the codename. " * 20
            )
            stream = client.chat(
                "What is clientzephyr?", file_ids=[document["id"]], stream=True
            )
            self.assertEqual(stream.retrieval, "found")
            self.assertTrue(stream.sources)
            self.assertEqual(stream.sources[0]["file_id"], document["id"])
            self.assertEqual(stream.sources[0]["page"], 1)
            text = "".join(stream.iter_text())
            self.assertEqual(text, "onetwo")
            nonstream = client.chat(
                "What is clientzephyr?", file_ids=[document["id"]], stream=False
            )
            self.assertTrue(nonstream["sources"])
            self.assertEqual(nonstream["sources"][0]["file_id"], document["id"])

    def _upload_via_client(
        self, client: MaliAIClient, name: str, content: str
    ) -> dict:
        path = self.tmp_path / name
        path.write_text(content, encoding="utf-8")
        response = client.upload(path)
        self.assertEqual(response["file"]["status"], "processed")
        return response["file"]

    def test_client_upload_without_session(self) -> None:
        with mock.patch.dict(os.environ, {"MALI_ANDROID_TOKEN": ""}, clear=False):
            client = MaliAIClient(base_url=self.base_url)
            path = self.tmp_path / "local-upload.md"
            path.write_text("uploaded with no android token. " * 20, encoding="utf-8")
            response = client.upload(path)
            self.assertEqual(response["file"]["status"], "processed")
            self.assertEqual(response["name"], "local-upload.md")
            status = client.session_status()
            self.assertFalse(status["configured"])

    def test_client_benchmark_median_and_missing_metrics(self) -> None:
        with mock.patch.dict(
            os.environ, {"MALI_ANDROID_TOKEN": FAKE_TOKEN}, clear=False
        ):
            client = MaliAIClient(base_url=self.base_url)
            client.status()
            self.clear_fake_calls()
            result = client.benchmark(lengths=(8,), repeats=2, warmup=1)
            self.assertTrue(result["ok"])
            self.assertEqual(len(result["lengths"]), 1)
            entry = result["lengths"][0]
            self.assertEqual(entry["max_tokens"], 8)
            self.assertEqual(entry["runs"], 2)
            self.assertEqual(len(entry["samples"]), 2)
            self.assertEqual(entry["median"]["generation_tokens_per_second"], 5.0)
            self.assertEqual(entry["median"]["generated_tokens"], 5.0)
            self.assertEqual(entry["median"]["ttft_ms"], 120.0)
            with self.android.state.lock:
                chat_calls = [call for call in self.android.state.calls if call[0] == "POST"]
                chat_bodies = list(self.android.state.chat_bodies)
            self.assertEqual(len(chat_bodies), 3)  # one warm-up + two measured runs
            self.assertTrue(any(path.endswith("/chat/completions") for _m, path in chat_calls))

            self.android.state.omit_mali = True
            with self.assertRaises(MaliAIError) as context:
                client.benchmark(lengths=(8,), repeats=1, warmup=0)
            self.assertEqual(context.exception.code, "BENCHMARK_METRICS_MISSING")

    def test_client_logs(self) -> None:
        with mock.patch.dict(
            os.environ, {"MALI_ANDROID_TOKEN": FAKE_TOKEN}, clear=False
        ):
            client = MaliAIClient(base_url=self.base_url)
            client.status()
            logs = client.logs(limit=10)
            self.assertTrue(logs["ok"])
            self.assertEqual(logs["logs"][0]["message"], "fake android log line")

            model = client.current_model()
            self.assertEqual(model["model"]["name"], FAKE_MODEL_NAME)
            loaded = client.load(gpu_layers=8)
            self.assertEqual(loaded["state"], "loaded")
            unloaded = client.unload()
            self.assertEqual(unloaded["state"], "selected")
            cancelled = client.cancel_generation()
            self.assertTrue(cancelled["cancelled"])


# ---------------------------------------------------------------------------
# CLI wrapper tests
# ---------------------------------------------------------------------------

class CliTests(StackTestCase):
    def test_cli_upload_without_session(self) -> None:
        path = self.tmp_path / "cli-upload.md"
        path.write_text("uploaded from the CLI without asking for a token. " * 10, encoding="utf-8")
        result = self.run_cli("upload", str(path))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("File ID:", result.stdout)
        self.assertIn("cli-upload.md", result.stdout)
        self.assertNotIn(FAKE_TOKEN, result.stdout + result.stderr)

    def test_cli_status_reuses_server_session(self) -> None:
        self.configure_session()
        result = self.run_cli("status")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("State: loaded", result.stdout)
        self.assertIn("Android: online", result.stdout)
        self.assertIn("FakeModel", result.stdout)
        self.assertNotIn(FAKE_TOKEN, result.stdout + result.stderr)

    def test_cli_chat_streams(self) -> None:
        self.configure_session()
        result = self.run_cli("chat", "hello")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("onetwo", result.stdout)
        self.assertIn("Finish reason: stop", result.stderr)
        self.assertNotIn(FAKE_TOKEN, result.stdout + result.stderr)

    def test_cli_benchmark_json(self) -> None:
        self.configure_session()
        result = self.run_cli(
            "--json", "benchmark", "--lengths", "8", "--repeats", "1", "--warmup", "0"
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        payload = json.loads(result.stdout)
        self.assertTrue(payload["ok"])
        self.assertEqual(payload["lengths"][0]["median"]["generation_tokens_per_second"], 5.0)
        self.assertNotIn(FAKE_TOKEN, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
