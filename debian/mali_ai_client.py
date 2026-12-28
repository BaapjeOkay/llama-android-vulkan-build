#!/usr/bin/env python3
"""Small reusable client for the Mali AI Workstation M4 Debian server.

The client talks to the Debian orchestration server (default
``http://127.0.0.1:8766``), never directly to Android.  It does not store the
Android bearer token: the token is either read from ``MALI_ANDROID_TOKEN`` for
a one-time ``POST /api/session`` exchange or requested with ``getpass`` by
``ensure_android_session(prompt=True)``.  After that the Debian server keeps
the token in process memory and proxies the allowlisted Android routes.

Example::

    from mali_ai_client import MaliAIClient

    client = MaliAIClient()
    client.configure(token)              # once; or use MALI_ANDROID_TOKEN
    print(client.status())
    for text in client.chat("Hello", stream=True).iter_text():
        print(text, end="", flush=True)
    result = client.benchmark(lengths=(32, 64), repeats=3)
    uploaded = client.upload("notes.pdf")

The command-line wrapper in ``debian/mali-ai`` uses the same class.
"""

from __future__ import annotations

import base64
import getpass
import http.client
import json
import os
import socket
import statistics
import sys
import urllib.parse
from pathlib import Path
from typing import Any, Iterable, Iterator, Optional

DEFAULT_BASE_URL = "http://127.0.0.1:8766"
TOKEN_ENV = "MALI_ANDROID_TOKEN"
URL_ENV = "MALI_WORKSTATION_URL"

DEFAULT_BENCHMARK_PROMPT = (
    "Explain how a local language model generates text, step by step, "
    "in one paragraph."
)

BENCHMARK_METRIC_KEYS = (
    "prompt_tokens",
    "generated_tokens",
    "prompt_eval_ms",
    "prompt_tokens_per_second",
    "ttft_ms",
    "generation_ms",
    "generation_tokens_per_second",
    "total_elapsed_ms",
)


class MaliAIError(Exception):
    """An HTTP error or connection problem from the Debian workstation."""

    def __init__(
        self,
        status: Optional[int],
        code: str,
        message: str,
        request_id: Optional[str] = None,
    ):
        super().__init__(message)
        self.status = status
        self.code = code
        self.message = message
        self.request_id = request_id

    def __str__(self) -> str:  # pragma: no cover - trivial formatting
        prefix = f"HTTP {self.status} " if self.status is not None else ""
        text = f"{prefix}{self.code}: {self.message}"
        if self.request_id:
            text += f" (request_id: {self.request_id})"
        return text


class MaliSessionRequired(Exception):
    """No Android session token is available for a server-side exchange."""


def _default_base_url() -> str:
    url = os.environ.get(URL_ENV)
    if url:
        return url.rstrip("/")
    host = os.environ.get("MALI_WORKSTATION_HOST", "127.0.0.1")
    port = os.environ.get("MALI_WORKSTATION_PORT", "8766")
    return f"http://{host}:{port}"


def decode_sources_header(value: Optional[str]) -> list[dict]:
    """Decode the base64url JSON ``X-Mali-Sources`` header used by streaming RAG."""

    if not value:
        return []
    try:
        padding = "=" * (-len(value) % 4)
        raw = base64.urlsafe_b64decode(value + padding)
        payload = json.loads(raw.decode("utf-8"))
    except Exception:
        return []
    return payload if isinstance(payload, list) else []


def _iter_sse_events(response: Any) -> Iterator[dict]:
    """Yield parsed JSON SSE data frames, stopping at ``[DONE]``.

    Comment/event/id/retry lines are ignored.  Multiple data lines are joined
    per the SSE specification.
    """

    data_lines: list[str] = []

    def flush() -> Optional[Any]:
        if not data_lines:
            return None
        payload = "\n".join(data_lines)
        data_lines.clear()
        if payload.strip() == "[DONE]":
            return "[DONE]"
        try:
            return json.loads(payload)
        except Exception:
            return None

    while True:
        raw_line = response.readline()
        if not raw_line:
            break
        line = raw_line.rstrip(b"\r\n")
        if line == b"":
            event = flush()
            if event == "[DONE]":
                return
            if isinstance(event, dict):
                yield event
            continue
        if line.startswith(b"data:"):
            data_lines.append(line[5:].lstrip(b" ").decode("utf-8", "replace"))
    event = flush()
    if event == "[DONE]":
        return
    if isinstance(event, dict):
        yield event


class ChatStream:
    """Iterable of parsed chat-completion SSE events with source metadata.

    ``sources`` is decoded from the Debian ``X-Mali-Sources`` header and
    ``retrieval`` is ``found`` or ``none``.  ``iter_text()`` yields just the
    incremental assistant text deltas.
    """

    def __init__(
        self,
        *,
        connection: Any = None,
        response: Any = None,
        sources: Optional[list] = None,
        retrieval: Optional[str] = None,
        request_id: Optional[str] = None,
        events: Optional[list[dict]] = None,
    ):
        self._connection = connection
        self._response = response
        self._events = events
        self.sources = sources or []
        self.retrieval = retrieval
        self.request_id = request_id
        self._closed = False

    def __iter__(self) -> Iterator[dict]:
        if self._closed:
            return
        try:
            if self._events is not None:
                for event in self._events:
                    yield event
                return
            yield from _iter_sse_events(self._response)
        finally:
            self.close()

    def iter_text(self) -> Iterator[str]:
        """Yield assistant text deltas suitable for terminal streaming."""

        for event in self:
            choices = event.get("choices")
            if not isinstance(choices, list):
                continue
            for choice in choices:
                if not isinstance(choice, dict):
                    continue
                delta = choice.get("delta")
                if isinstance(delta, dict):
                    content = delta.get("content")
                    if isinstance(content, str) and content:
                        yield content

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        response = self._response
        connection = self._connection
        self._response = None
        self._connection = None
        if response is not None:
            try:
                response.close()
            except Exception:
                pass
        if connection is not None:
            try:
                connection.close()
            except Exception:
                pass

    def __enter__(self) -> "ChatStream":
        return self

    def __exit__(self, exc_type, exc, traceback) -> None:
        self.close()


class MaliAIClient:
    """Client for the Debian M4 orchestration server."""

    def __init__(
        self,
        base_url: Optional[str] = None,
        *,
        timeout: float = 30.0,
        long_timeout: float = 1800.0,
    ):
        self.base_url = (base_url or _default_base_url()).rstrip("/")
        parts = urllib.parse.urlsplit(self.base_url)
        if parts.scheme not in {"http", "https"} or not parts.hostname:
            raise ValueError("base_url must be an http(s) URL with a host.")
        self.scheme = parts.scheme
        self.host = parts.hostname
        self.port = parts.port or (443 if parts.scheme == "https" else 80)
        self.base_path = (parts.path or "").rstrip("/")
        self.timeout = float(timeout)
        self.long_timeout = float(long_timeout)
        self._csrf: Optional[str] = None
        self._session_verified = False
        self.last_request_id: Optional[str] = None

    # -- low-level HTTP -------------------------------------------------
    def _connection(self, timeout: float) -> http.client.HTTPConnection:
        cls = (
            http.client.HTTPSConnection
            if self.scheme == "https"
            else http.client.HTTPConnection
        )
        return cls(self.host, self.port, timeout=timeout)

    def _offline_error(self, exc: BaseException) -> MaliAIError:
        return MaliAIError(
            None,
            "WORKSTATION_OFFLINE",
            f"Could not reach the Debian workstation at {self.base_url}: "
            f"{type(exc).__name__}.",
        )

    def _target(self, path: str) -> str:
        if not path.startswith("/"):
            path = "/" + path
        return (self.base_path + path) if self.base_path else path

    def _headers(
        self,
        *,
        accept: str = "application/json",
        payload: Optional[bytes] = None,
    ) -> dict:
        headers = {
            "Accept": accept,
            "X-Mali-CLI": "1",
            "User-Agent": "MaliWorkstationClient/1.0",
        }
        if self._csrf:
            headers["X-CSRF-Token"] = self._csrf
        if payload is not None:
            headers["Content-Type"] = "application/json"
            headers["Content-Length"] = str(len(payload))
        return headers

    def _open_request(
        self,
        method: str,
        path: str,
        payload: Optional[dict],
        *,
        timeout: Optional[float] = None,
        accept: str = "application/json",
        require_csrf: bool = True,
    ):
        if (
            require_csrf
            and method in {"POST", "DELETE"}
            and not self._csrf
        ):
            self._ensure_csrf()
        body: Optional[bytes] = None
        if payload is not None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers = self._headers(accept=accept, payload=body)
        connection = self._connection(timeout if timeout is not None else self.timeout)
        try:
            connection.request(method, self._target(path), body=body, headers=headers)
            response = connection.getresponse()
        except (OSError, http.client.HTTPException, socket.timeout) as exc:
            try:
                connection.close()
            except Exception:
                pass
            raise self._offline_error(exc) from exc
        return connection, response

    @staticmethod
    def _close(connection: Any, response: Any) -> None:
        if response is not None:
            try:
                response.close()
            except Exception:
                pass
        if connection is not None:
            try:
                connection.close()
            except Exception:
                pass

    def _raise_for_status(
        self,
        status: int,
        headers: Any,
        body: bytes,
        request_id: Optional[str],
    ) -> None:
        if status < 400:
            return
        code = f"HTTP_{status}"
        message = f"The server returned HTTP {status}."
        rid = request_id
        try:
            payload = json.loads(body.decode("utf-8"))
            error = payload.get("error") if isinstance(payload, dict) else None
            if isinstance(error, dict):
                code = str(error.get("code") or code)
                message = str(error.get("message") or message)
                rid = error.get("request_id") or rid
        except Exception:
            text = body.decode("utf-8", "replace").strip()
            if text:
                message = text[:500]
        if code in {"SESSION_TOKEN_REQUIRED", "ANDROID_UNAUTHORIZED"}:
            self._session_verified = False
        raise MaliAIError(status, code, message, rid)

    def _request_json(
        self,
        method: str,
        path: str,
        payload: Optional[dict] = None,
        *,
        timeout: Optional[float] = None,
        require_csrf: bool = True,
    ) -> dict:
        connection, response = self._open_request(
            method, path, payload, timeout=timeout, require_csrf=require_csrf
        )
        try:
            try:
                body = response.read()
            except (OSError, http.client.HTTPException, socket.timeout) as exc:
                raise self._offline_error(exc) from exc
            request_id = response.getheader("X-Request-Id")
            self.last_request_id = request_id
            self._raise_for_status(response.status, response, body, request_id)
            if not body:
                return {}
            try:
                value = json.loads(body.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                raise MaliAIError(
                    response.status,
                    "INVALID_RESPONSE",
                    "The server returned malformed JSON.",
                    request_id,
                ) from exc
            return value if isinstance(value, dict) else {"data": value}
        finally:
            self._close(connection, response)

    # -- session --------------------------------------------------------
    def session_status(self) -> dict:
        status = self._request_json(
            "GET", "/api/session/status", require_csrf=False
        )
        if status.get("csrf_token"):
            self._csrf = str(status["csrf_token"])
        if not status.get("configured"):
            self._session_verified = False
        return status

    def configure(self, token: str) -> dict:
        if not isinstance(token, str) or not token.strip():
            raise ValueError("A non-empty Android session token is required.")
        self._ensure_csrf()
        result = self._request_json("POST", "/api/session", {"token": token.strip()})
        self._session_verified = True
        return result

    def clear_session(self) -> dict:
        result = self._request_json("DELETE", "/api/session")
        self._session_verified = False
        return result

    def _ensure_csrf(self) -> str:
        if not self._csrf:
            self.session_status()
        return self._csrf or ""

    def ensure_android_session(self, prompt: bool = False) -> dict:
        """Ensure the Debian server holds a usable Android session token.

        An already configured server session is reused.  Otherwise a token is
        read from ``MALI_ANDROID_TOKEN`` and exchanged with ``POST /api/session``.
        With ``prompt=True`` and no usable environment token, ``getpass`` asks
        for the token without echoing it.  The token is never written to disk
        or included in command-line arguments.
        """

        status = self.session_status()
        if status.get("configured"):
            self._session_verified = True
            return status

        token = os.environ.get(TOKEN_ENV)
        if token:
            try:
                result = self.configure(token)
                self._session_verified = True
                return result
            except MaliAIError as exc:
                if not (prompt and exc.status == 401):
                    raise
                # A stale environment token: fall through to a hidden prompt.

        if not prompt:
            raise MaliSessionRequired(
                "No Android session token is configured. Provide "
                f"{TOKEN_ENV} for one exchange or call "
                "ensure_android_session(prompt=True) in an interactive terminal."
            )
        if not sys.stdin.isatty():
            raise MaliSessionRequired(
                "No interactive terminal is available to ask for the Android "
                f"token. Set {TOKEN_ENV} in the environment and retry."
            )
        token = getpass.getpass("Android session token (hidden): ").strip()
        if not token:
            raise MaliSessionRequired("No Android session token was entered.")
        result = self.configure(token)
        self._session_verified = True
        return result

    def _require_session(self) -> None:
        if self._session_verified:
            return
        self.ensure_android_session(prompt=False)
        self._session_verified = True

    # -- Android proxy helpers -----------------------------------------
    def status(self) -> dict:
        """Return the authenticated Android ``GET /health`` document."""

        self._require_session()
        return self._request_json("GET", "/health")

    def engine_status(self) -> dict:
        """Return the richer Android ``GET /api/v1/status`` document."""

        self._require_session()
        return self._request_json("GET", "/api/v1/status")

    def models(self) -> dict:
        self._require_session()
        return self._request_json("GET", "/api/v1/models")

    def current_model(self) -> dict:
        self._require_session()
        return self._request_json("GET", "/api/v1/models/current")

    def load(
        self,
        *,
        model_id: Optional[str] = None,
        gpu_layers: Optional[int] = None,
        context_length: Optional[int] = None,
        batch_size: Optional[int] = None,
        micro_batch_size: Optional[int] = None,
        threads: Optional[int] = None,
        require_vulkan: Optional[bool] = None,
    ) -> dict:
        self._require_session()
        payload: dict[str, Any] = {}
        if model_id is not None:
            payload["id"] = model_id
        for key, value in (
            ("gpu_layers", gpu_layers),
            ("context_length", context_length),
            ("batch_size", batch_size),
            ("micro_batch_size", micro_batch_size),
            ("threads", threads),
            ("require_vulkan", require_vulkan),
        ):
            if value is not None:
                payload[key] = value
        return self._request_json(
            "POST", "/api/v1/models/load", payload, timeout=self.long_timeout
        )

    def unload(self) -> dict:
        self._require_session()
        return self._request_json(
            "POST", "/api/v1/models/unload", {}, timeout=self.long_timeout
        )

    def select_model(
        self,
        *,
        model_id: Optional[str] = None,
        uri: Optional[str] = None,
        name: Optional[str] = None,
        clear: bool = False,
    ) -> dict:
        self._require_session()
        payload: dict[str, Any] = {}
        if clear:
            payload["clear"] = True
        if model_id is not None:
            payload["id"] = model_id
        if uri is not None:
            payload["uri"] = uri
        if name is not None:
            payload["name"] = name
        return self._request_json("POST", "/api/v1/models/select", payload)

    def cancel_generation(self) -> dict:
        self._require_session()
        return self._request_json("POST", "/api/v1/generation/cancel", {})

    def performance(self) -> dict:
        self._require_session()
        return self._request_json("GET", "/api/v1/performance")

    def logs(self, limit: int = 200) -> dict:
        self._require_session()
        try:
            limit = max(1, min(500, int(limit)))
        except (TypeError, ValueError) as exc:
            raise ValueError("limit must be an integer.") from exc
        return self._request_json("GET", f"/api/v1/logs?limit={limit}")

    # -- chat -----------------------------------------------------------
    @staticmethod
    def _normalize_messages(messages: Any) -> list[dict]:
        if isinstance(messages, str):
            return [{"role": "user", "content": messages}]
        if not isinstance(messages, list) or not messages:
            raise ValueError("messages must be a non-empty string or list.")
        normalized = []
        for message in messages:
            if not isinstance(message, dict):
                raise ValueError("each message must be an object.")
            normalized.append(message)
        return normalized

    def chat(
        self,
        messages: Any,
        *,
        file_ids: Optional[list[str]] = None,
        top_k: int = 4,
        stream: bool = False,
        model: Optional[str] = None,
        temperature: Optional[float] = None,
        top_p: Optional[float] = None,
        min_p: Optional[float] = None,
        repeat_penalty: Optional[float] = None,
        repeat_last_n: Optional[int] = None,
        max_tokens: Optional[int] = None,
        stop: Optional[Any] = None,
        stream_options: Optional[dict] = None,
        seed: Optional[int] = None,
        timeout: Optional[float] = None,
    ):
        """Chat through the Debian RAG route.

        Returns the parsed non-streaming response dict (``answer``, ``sources``,
        ``usage``, ``mali``) or a :class:`ChatStream` whose ``iter_text()``
        yields incremental text.  ``file_ids`` selects documents for retrieval;
        pass an empty list to skip retrieval.
        """

        self._require_session()
        normalized = self._normalize_messages(messages)
        payload: dict[str, Any] = {
            "messages": normalized,
            "top_k": int(top_k),
            "stream": bool(stream),
        }
        if file_ids is not None:
            payload["file_ids"] = list(file_ids)
        for key, value in (
            ("model", model),
            ("temperature", temperature),
            ("top_p", top_p),
            ("min_p", min_p),
            ("repeat_penalty", repeat_penalty),
            ("repeat_last_n", repeat_last_n),
            ("max_tokens", max_tokens),
            ("stop", stop),
            ("stream_options", stream_options),
            ("seed", seed),
        ):
            if value is not None:
                payload[key] = value

        effective_timeout = timeout if timeout is not None else self.long_timeout
        if not stream:
            return self._request_json(
                "POST", "/api/debian/chat", payload, timeout=effective_timeout
            )

        if not self._csrf:
            self._ensure_csrf()
        connection, response = self._open_request(
            "POST",
            "/api/debian/chat",
            payload,
            timeout=effective_timeout,
            accept="text/event-stream",
        )
        try:
            status = response.status
            content_type = (
                (response.getheader("Content-Type") or "")
                .split(";", 1)[0]
                .strip()
                .lower()
            )
            if response.status >= 400:
                try:
                    body = response.read()
                except (OSError, http.client.HTTPException, socket.timeout) as exc:
                    raise self._offline_error(exc) from exc
                request_id = response.getheader("X-Request-Id")
                self.last_request_id = request_id
                self._raise_for_status(response.status, response, body, request_id)
            request_id = response.getheader("X-Request-Id")
            self.last_request_id = request_id

            if content_type == "text/event-stream":
                sources = decode_sources_header(response.getheader("X-Mali-Sources"))
                retrieval = response.getheader("X-Mali-Retrieval")
                return ChatStream(
                    connection=connection,
                    response=response,
                    sources=sources,
                    retrieval=retrieval,
                    request_id=request_id,
                )

            # Defensive fallback: some intermediary might buffer the response
            # into one JSON document.  Present it as a single synthetic event.
            body = response.read()
        except (OSError, http.client.HTTPException, socket.timeout) as exc:
            self._close(connection, response)
            raise self._offline_error(exc) from exc
        except BaseException:
            self._close(connection, response)
            raise
        # The non-SSE fallback has now read the complete response; release the
        # connection.  The SSE path returned above with the connection open.
        self._close(connection, response)
        try:
            payload_value = json.loads(body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise MaliAIError(
                status,
                "INVALID_RESPONSE",
                "The server returned malformed JSON for the chat request.",
                request_id,
            ) from exc
        if not isinstance(payload_value, dict):
            raise MaliAIError(
                status,
                "INVALID_RESPONSE",
                "The server returned an unexpected chat response.",
                request_id,
            )
        answer = payload_value.get("answer", "")
        finish_reason = payload_value.get("finish_reason")
        event = {
            "choices": [
                {
                    "index": 0,
                    "delta": {"role": "assistant", "content": answer},
                    "finish_reason": finish_reason,
                }
            ],
            "usage": payload_value.get("usage"),
            "mali": payload_value.get("mali"),
        }
        sources = payload_value.get("sources") or []
        return ChatStream(
            events=[event],
            sources=sources if isinstance(sources, list) else [],
            retrieval="found" if sources else "none",
            request_id=request_id,
        )

    # -- benchmark ------------------------------------------------------
    @staticmethod
    def _median(values: Iterable[Any]) -> Optional[float]:
        clean = [
            float(value)
            for value in values
            if isinstance(value, (int, float)) and not isinstance(value, bool)
        ]
        if not clean:
            return None
        return float(statistics.median(clean))

    def benchmark(
        self,
        lengths: Iterable[int] = (32, 64, 128),
        repeats: int = 3,
        warmup: int = 1,
        *,
        prompt: Optional[str] = None,
        prompts: Optional[Iterable[str]] = None,
        file_ids: Optional[list[str]] = None,
        top_k: int = 4,
        timeout: Optional[float] = None,
    ) -> dict:
        """Run a repeatable generation benchmark and report medians.

        Warm-up runs are not measured.  Each measured run records the Android
        ``mali`` metrics block, including real model/configuration details; the
        per-length result is the median of the measured runs.  Nothing is
        fabricated when metrics are missing: an error is raised instead.
        """

        self._require_session()
        clean_lengths: list[int] = []
        for value in lengths:
            if isinstance(value, bool) or not isinstance(value, int):
                raise ValueError("each benchmark length must be an integer.")
            if not (1 <= value <= 2048):
                raise ValueError("benchmark lengths must be between 1 and 2048.")
            clean_lengths.append(value)
        if not clean_lengths:
            raise ValueError("at least one benchmark length is required.")
        if isinstance(repeats, bool) or not isinstance(repeats, int) or repeats < 1:
            raise ValueError("repeats must be a positive integer.")
        if isinstance(warmup, bool) or not isinstance(warmup, int) or warmup < 0:
            raise ValueError("warmup must be a non-negative integer.")
        if prompts is not None:
            prompt_list = [str(item) for item in prompts if str(item).strip()]
        elif prompt is not None:
            prompt_list = [prompt]
        else:
            prompt_list = [DEFAULT_BENCHMARK_PROMPT]
        if not prompt_list:
            raise ValueError("at least one benchmark prompt is required.")

        model_info = None
        try:
            current = self.current_model()
            if isinstance(current, dict):
                model_info = current.get("model")
        except MaliAIError:
            # The measured chat calls will report the authoritative error; the
            # benchmark does not invent model metadata when it is unavailable.
            model_info = None

        results = []
        for length in clean_lengths:
            samples: list[dict] = []
            for prompt_index, prompt_text in enumerate(prompt_list):
                for _ in range(warmup):
                    self.chat(
                        prompt_text,
                        file_ids=file_ids,
                        top_k=top_k,
                        stream=False,
                        max_tokens=length,
                        temperature=0.0,
                        timeout=timeout,
                    )
                for run_index in range(repeats):
                    response = self.chat(
                        prompt_text,
                        file_ids=file_ids,
                        top_k=top_k,
                        stream=False,
                        max_tokens=length,
                        temperature=0.0,
                        timeout=timeout,
                    )
                    mali = response.get("mali") if isinstance(response, dict) else None
                    if not isinstance(mali, dict):
                        raise MaliAIError(
                            None,
                            "BENCHMARK_METRICS_MISSING",
                            "Android returned a chat response without the mali "
                            "metrics block; refusing to fabricate benchmark data.",
                            self.last_request_id,
                        )
                    samples.append(
                        {
                            "prompt_index": prompt_index,
                            "run_index": run_index,
                            "finish_reason": response.get("finish_reason"),
                            "usage": response.get("usage"),
                            "mali": mali,
                        }
                    )
            median = {
                key: self._median(sample["mali"].get(key) for sample in samples)
                for key in BENCHMARK_METRIC_KEYS
            }
            results.append(
                {
                    "max_tokens": length,
                    "runs": len(samples),
                    "median": median,
                    "finish_reasons": sorted(
                        {
                            str(sample.get("finish_reason"))
                            for sample in samples
                            if sample.get("finish_reason") is not None
                        }
                    ),
                    "samples": samples,
                }
            )
        return {
            "ok": True,
            "prompts": prompt_list,
            "warmup": warmup,
            "repeats": repeats,
            "lengths": results,
            "model": model_info,
            "note": (
                "Median values are measured generation metrics. Longer outputs "
                "and thermal throttling can reduce tokens/sec; compare only "
                "runs with the same model and configuration."
            ),
        }

    # -- documents ------------------------------------------------------
    def upload(self, path: Any, name: Optional[str] = None) -> dict:
        """Stream a local file to the Debian document library.

        This route is Debian-local and does not require an Android session
        token.  The file is sent with a Content-Length and is not buffered into
        one large in-memory string.
        """

        file_path = Path(path)
        if not file_path.is_file():
            raise ValueError(f"Not a regular file: {file_path}")
        size = file_path.stat().st_size
        if size <= 0:
            raise ValueError("The file is empty.")
        upload_name = name or file_path.name
        self._ensure_csrf()
        query = urllib.parse.urlencode({"name": upload_name})
        target = self._target(f"/api/debian/upload?{query}")
        connection = self._connection(self.long_timeout)
        try:
            try:
                connection.putrequest("POST", target)
                connection.putheader("Content-Type", "application/octet-stream")
                connection.putheader("Content-Length", str(size))
                connection.putheader("Accept", "application/json")
                connection.putheader("X-Mali-CLI", "1")
                if self._csrf:
                    connection.putheader("X-CSRF-Token", self._csrf)
                connection.putheader("User-Agent", "MaliWorkstationClient/1.0")
                connection.endheaders()
                sent = 0
                with file_path.open("rb") as handle:
                    while sent < size:
                        block = handle.read(min(1024 * 1024, size - sent))
                        if not block:
                            break
                        connection.send(block)
                        sent += len(block)
            except (OSError, http.client.HTTPException, socket.timeout) as exc:
                # The server may have answered early (for example 413 for an
                # oversized file) and closed the connection.  Try to read that
                # response before reporting a transport failure.
                try:
                    response = connection.getresponse()
                except Exception:
                    raise self._offline_error(exc) from exc
            else:
                try:
                    response = connection.getresponse()
                except (OSError, http.client.HTTPException, socket.timeout) as exc:
                    raise self._offline_error(exc) from exc
            try:
                body = response.read()
            except (OSError, http.client.HTTPException, socket.timeout) as exc:
                raise self._offline_error(exc) from exc
            request_id = response.getheader("X-Request-Id")
            self.last_request_id = request_id
            self._raise_for_status(response.status, response, body, request_id)
            try:
                payload = json.loads(body.decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                raise MaliAIError(
                    response.status,
                    "INVALID_RESPONSE",
                    "The server returned malformed JSON for the upload.",
                    request_id,
                ) from exc
            return payload if isinstance(payload, dict) else {"data": payload}
        finally:
            try:
                connection.close()
            except Exception:
                pass

    def files(self) -> dict:
        return self._request_json("GET", "/api/debian/files")

    def retrieval(
        self,
        query: str,
        *,
        file_ids: Optional[list[str]] = None,
        top_k: int = 4,
    ) -> dict:
        params: dict[str, Any] = {"q": query, "top_k": int(top_k)}
        if file_ids:
            params["file_ids"] = ",".join(file_ids)
        return self._request_json(
            "GET", "/api/debian/retrieval?" + urllib.parse.urlencode(params)
        )
