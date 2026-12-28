# Mali AI Workstation M4 — API Contract

This is the implemented contract for the Android inference engine and the
Debian orchestration server. It is intentionally an OpenAI-compatible
**subset**, not full OpenAI compatibility.

- Android engine: `http://127.0.0.1:18080`
- Debian workstation: `http://127.0.0.1:8766`
- Android auth: `Authorization: Bearer <fresh-session-token>`
- Debian browser auth: the browser never receives the Android token after it
  is submitted to `POST /api/session`. Debian stores it in process memory and
  adds the Bearer header when proxying allowlisted Android routes.
- All responses include `Cache-Control: no-store`.
- Successful Android responses include `X-Request-Id`; errors include the same
  ID in the JSON body.

## 1. Error format

Android, Debian proxy and Debian-local routes use:

```json
{
  "error": {
    "code": "MODEL_NOT_LOADED",
    "message": "Load a model before generating.",
    "request_id": "req_7f3a1c9e2b4d"
  }
}
```

OpenAI-compatible routes add `type` and `param`:

```json
{
  "error": {
    "message": "max_tokens must be between 1 and 2048.",
    "type": "invalid_request_error",
    "param": "max_tokens",
    "code": "INVALID_PARAMETER",
    "request_id": "req_..."
  }
}
```

No stack traces, bearer tokens, authorization headers, raw private filesystem
paths or raw content URIs appear in error messages or logs.

### Status codes

| Code | Meaning |
| --- | --- |
| 200 | success |
| 202 | accepted asynchronous operation (reserved; current load/chat calls are synchronous) |
| 400 | malformed JSON / malformed request |
| 401 | missing or invalid token / Android token rotated |
| 403 | forbidden (bad Host/Origin, CSRF failure) |
| 404 | unknown route or model |
| 405 | method not allowed |
| 409 | busy / conflicting state (generation active, model loaded, reload required) |
| 413 | body too large |
| 415 | unsupported content type |
| 422 | unknown or out-of-range option |
| 429 | rate limited |
| 500 | internal error (details only in local redacted logs) |
| 503 | Android service/model unavailable or offline |

### Common error codes

`INVALID_JSON`, `INVALID_PARAMETER`, `UNSUPPORTED_PARAMETER`,
`UNAUTHORIZED`, `RATE_LIMITED`, `NOT_FOUND`, `METHOD_NOT_ALLOWED`,
`MODEL_NOT_LOADED`, `MODEL_NOT_SELECTED`, `MODEL_NOT_FOUND`,
`MODEL_LOADED`, `MODEL_LOADING`, `RELOAD_REQUIRED`, `GENERATION_ACTIVE`,
`NO_ACTIVE_GENERATION`, `CONTEXT_OVERFLOW`, `VULKAN_REQUIRED`,
`VULKAN_UNAVAILABLE`, `BACKEND_NOT_READY`, `BODY_TOO_LARGE`,
`UNSUPPORTED_MEDIA_TYPE`, `INTERNAL_ERROR`, `ANDROID_OFFLINE`,
`ANDROID_UNAUTHORIZED`, `SESSION_TOKEN_REQUIRED`, `SESSION_TOKEN_INVALID`,
`LEGACY_TEST_ACTIVE`, `GENERATION_CANCELLED`.

`GENERATION_CANCELLED` means a cancel was requested while the request was still
in prompt preparation, before HTTP response headers were sent.
`LEGACY_TEST_ACTIVE` means the legacy M3 one-shot diagnostic is running and the
M4 lifecycle path is refusing a conflicting operation.

## 2. Android engine state

`state` is authoritative and one of:

`unloaded`, `selected`, `loading`, `loaded`, `generating`, `cancelling`,
`unloading`, `error`.

- `unloaded`: no model selected, no model loaded.
- `selected`: a registered model is selected for the next load.
- `loading`: native model/context initialization is in progress.
- `loaded`: model and context are resident; no generation is active.
- `generating`: exactly one generation is active.
- `cancelling`: a cancel was accepted and the native loop is unwinding.
- `unloading`: native resources are being released.
- `error`: last lifecycle operation failed; `last_error` explains it.

One model and one generation at a time are the M4 policy.

The M4 per-request prompt strategy clears the KV cache and evaluates the full
supplied message history. The model and context stay resident; this is not a
prefix-cache implementation. `vulkan_compute_evidence` in `/api/v1/status` is
for the most recent generation (false immediately after a fresh load until a
generation has run); the load-time offload and buffer evidence is returned by
`/api/v1/models/load`.

## 3. Android engine routes

### `GET /health` (Bearer required)

Existing M3 fields are preserved under `probe` and `backend`. `engine` is added.

```json
{
  "ok": true,
  "service": "mali-ai-workstation",
  "version": "1.3.0",
  "api_version": 1,
  "android_vulkan_probe_pass": true,
  "probe": { "loader_ok": true, "instance_ok": true, "mali_g615_mc2_identified": true, "device_count": 1 },
  "backend": { "libraries_loaded": true, "backend_initialized": true, "vulkan_plugin_loaded": true, "cpu_plugin_loaded": true, "vulkan_device_enumerated": true, "gpu_offload_supported": true },
  "engine": {
    "state": "loaded",
    "model_id": "model_ab12...",
    "model_name": "LFM2.5-1.2B-JP-202606-Q5_K_M.gguf",
    "model_loaded": true,
    "generation_active": false,
    "vulkan_available": true
  }
}
```

### `GET /api/v1/status` (Bearer required)

```json
{
  "ok": true,
  "service": "mali-ai-workstation",
  "version": "1.3.0",
  "state": "loaded",
  "server_running": true,
  "backend_initialized": true,
  "vulkan_available": true,
  "vulkan_plugin_loaded": true,
  "cpu_plugin_loaded": true,
  "model_selected": { "id": "model_...", "name": "...", "size": 843354400, "uri": "content://..." },
  "model_loaded": {
    "id": "model_...",
    "name": "LFM2.5-1.2B-JP-202606-Q5_K_M.gguf",
    "architecture": "lfm2",
    "quantization": "Q5_K - Medium",
    "total_layers": 16,
    "requested_gpu_layers": 8,
    "actual_gpu_layers": 8,
    "loader_denominator": 17,
    "repeating_layers_offloaded": 7,
    "output_layer_offloaded": true,
    "cpu_resident_layers": 9,
    "selected_backend": "Vulkan",
    "selected_device": "Vulkan0",
    "selected_device_description": "Mali-G615 MC2",
    "selected_device_type": "IGPU",
    "vulkan_device_selected": true,
    "mali_g615_mc2_device_selected": true,
    "gpu_offload_supported": true,
    "gpu_buffer_evidence": true,
    "vulkan_compute_evidence": true,
    "cpu_only": false,
    "require_vulkan": true,
    "context_length": 2048,
    "batch_size": 128,
    "micro_batch_size": 64,
    "threads": 4,
    "load_ms": 12500.0,
    "model_size": 843354000,
    "model_params": 1170000000,
    "model_desc": "LFM2 1.2B Q5_K_M",
    "context_created": true
  },
  "context_ready": true,
  "generation_active": false,
  "cancellation_requested": false,
  "unloading": false,
  "last_error": null,
  "last_request_id": "req_...",
  "settings": { "gpu_layers": 8, "context_length": 2048, "batch_size": 128, "micro_batch_size": 64, "threads": 4, "require_vulkan": true }
}
```

`model_loaded` is null when no model is loaded. CPU-only mode is reported
honestly with `cpu_only: true`, `actual_gpu_layers: 0`, and
`gpu_buffer_evidence: false`.

### `GET /api/v1/devices` (Bearer required)

Returns the M1/M2 device evidence plus the current runtime device:

```json
{
  "ok": true,
  "android_probe": { "...M1 fields..." },
  "backend": { "...M2 fields..." },
  "devices": [
    { "registry": "Vulkan", "name": "Vulkan0", "description": "Mali-G615 MC2", "type": "IGPU", "memory_free": 0, "memory_total": 0, "vulkan": true }
  ],
  "selected_vulkan_device": { "name": "Vulkan0", "description": "Mali-G615 MC2", "type": "IGPU" },
  "vulkan_required_available": true,
  "cpu_only_available": true
}
```

### `GET /api/v1/models` (Bearer required)

```json
{
  "ok": true,
  "models": [
    {
      "id": "model_ab12...",
      "name": "LFM2.5-1.2B-JP-202606-Q5_K_M.gguf",
      "uri": "content://...",
      "size": 843354400,
      "architecture": "lfm2",
      "quantization": "Q5_K - Medium",
      "total_layers": 16,
      "context_length": 128000,
      "parameter_count": 1170000000,
      "tokenizer": "gpt2",
      "chat_template_available": true,
      "recommended_gpu_layers": 8,
      "max_gpu_layers": 17,
      "recommendation_policy": "Conservative UMA heuristic: 400 MiB budget divided by estimated bytes per layer; not a guarantee.",
      "presets": { "cpu_only": 0, "conservative": 8, "balanced": 10, "high": 13, "maximum": 17 },
      "last_used": 1700000000,
      "error": "",
      "settings": { "gpu_layers": 8, "context_length": 2048, "batch_size": 128, "micro_batch_size": 64, "threads": 4, "require_vulkan": true },
      "is_selected": true,
      "is_loaded": false
    }
  ],
  "selected_model_id": "model_ab12...",
  "loaded_model_id": null
}
```

`uri` is included for the authenticated owner clients. It is redacted from
logs and diagnostics. Debian clients may ignore it.

### `GET /api/v1/models/current` (Bearer required)

```json
{ "ok": true, "model": { "...same model object..." }, "loaded": false }
```

If no model is selected or loaded: `{ "ok": true, "model": null, "loaded": false }`.

### `POST /api/v1/models/select` (Bearer required)

Bodies:

- `{ "id": "model_..." }` — select a registered model.
- `{ "uri": "content://...", "name": "optional.gguf" }` — register and inspect a
  URI for which the Android app already has persisted read permission.
- `{ "clear": true }` — clear selection (only when no model is loaded/generating).

Response:

```json
{ "ok": true, "model": { "...model object..." }, "state": "selected" }
```

Errors: `404 MODEL_NOT_FOUND`, `409 MODEL_LOADED` / `GENERATION_ACTIVE`,
`422 INVALID_PARAMETER`, `403` if URI permission is unavailable,
`503 BACKEND_NOT_READY`.

The URI form returns the inspection result shape
`{ "ok": true, "supported": true, "model": {...}, "state": "selected", "warning": "" }`.
It does not return raw native logs.

### `POST /api/v1/models/load` (Bearer required)

Body (all fields optional except the selected/id model):

```json
{
  "id": "model_ab12...",
  "gpu_layers": 8,
  "context_length": 2048,
  "batch_size": 128,
  "micro_batch_size": 64,
  "threads": 4,
  "require_vulkan": true
}
```

Validation:

- `gpu_layers`: integer `0..(total_layers + 1)`; default is the model's
  recommended value if available, otherwise 0.
- `context_length`: integer `256..8192`; default 2048.
- `batch_size`: integer `1..512`, `<= context_length`; default 128.
- `micro_batch_size`: integer `1..batch_size`; default 64.
- `threads`: integer `1..8`; default 4.
- `require_vulkan`: boolean. Default true when `gpu_layers > 0`, false when
  `gpu_layers == 0`.
- CPU-only is an explicit choice: `gpu_layers = 0`, `require_vulkan = false`.
- Unknown fields are rejected with 422.

Response:

```json
{
  "ok": true,
  "state": "loaded",
  "model": { "...loaded model object..." },
  "runtime": { "...same object as status.model_loaded..." },
  "load_ms": 12500.0,
  "evidence": {
    "offload_lines": [ "llm_load_tensors: offloaded 8/17 layers to GPU" ],
    "gpu_buffer_lines": [ "llm_load_tensors: Vulkan0 model buffer size = 409.47 MiB" ],
    "vulkan_split_lines": [ "## SPLIT #0: Vulkan0 # 12 inputs" ],
    "gpu_buffer_evidence": true,
    "vulkan_compute_evidence": true
  }
}
```

Errors: `404 MODEL_NOT_FOUND`, `409 MODEL_LOADED` / `RELOAD_REQUIRED` /
`GENERATION_ACTIVE` / `MODEL_LOADING`, `422` validation, `503 VULKAN_REQUIRED`
or `VULKAN_UNAVAILABLE`, `500` native failure.

If a model with different settings is already loaded, return
`409 RELOAD_REQUIRED`; the client must unload first. The server never changes
the user's NGL silently.

### `POST /api/v1/models/unload` (Bearer required)

Response: `{ "ok": true, "state": "selected", "model_loaded": null }` (or
`"unloaded"` if no selection remains). Errors: `409 GENERATION_ACTIVE` /
`MODEL_LOADING` / `UNLOADING`; the client must cancel generation and wait.

### `POST /api/v1/chat/completions` and `POST /v1/chat/completions`

Supported OpenAI subset. Supported request fields:

| Field | Type | Validation |
| --- | --- | --- |
| `model` | string | omitted or `"current"` or the loaded model id/name |
| `messages` | array | 1..200 messages; roles `system`, `user`, `assistant`; content string or text parts |
| `temperature` | number | 0..2; default 0.7; `0` means greedy deterministic |
| `top_p` | number | 0..1; default 0.9 |
| `top_k` | integer | 0..1000; default 40 |
| `min_p` | number | 0..1; default 0.0 |
| `repeat_penalty` | number | 0.5..2.0; default 1.1 |
| `repeat_last_n` | integer | 0..2048; default 64 |
| `max_tokens` | integer | 1..2048; default 256; must fit context |
| `stop` | string or array | max 8 strings, each <= 128 chars |
| `stream` | boolean | default false |
| `stream_options` | object | only `include_usage` boolean |
| `seed` | integer | -1 (random) or 0..4294967295; default -1 |

Unsupported fields (for example `n` other than 1, `frequency_penalty`,
`presence_penalty`, `logit_bias`, image/audio content parts) return 422 with
`UNSUPPORTED_PARAMETER` or `UNSUPPORTED_CONTENT`.

Temperature 0 selects the greedy sampler. In greedy mode, top_k/top_p/min_p/
temperature filtering is not applied; a non-default repeat penalty is still
applied deterministically before greedy selection.

Context handling: the engine evaluates the full supplied message history on
each request. If the chat template prompt does not fit `context_length`, older
non-system messages are dropped (after the request is accepted) until it fits;
the final metrics include `messages_trimmed`. If even the latest user message
does not fit, return 422 `CONTEXT_OVERFLOW`.

Non-streaming response:

```json
{
  "id": "chatcmpl-...",
  "object": "chat.completion",
  "created": 1700000000,
  "model": "LFM2.5-1.2B-JP-202606-Q5_K_M.gguf",
  "choices": [
    { "index": 0, "message": { "role": "assistant", "content": "Tokyo." }, "finish_reason": "stop" }
  ],
  "usage": { "prompt_tokens": 18, "completion_tokens": 2, "total_tokens": 20 },
  "mali": {
    "request_id": "req_...",
    "prompt_eval_ms": 1200.0,
    "prompt_tokens_per_second": 15.0,
    "ttft_ms": 1250.0,
    "generation_ms": 1650.0,
    "generation_tokens_per_second": 1.21,
    "total_elapsed_ms": 2900.0,
    "stop_reason": "eog",
    "messages_trimmed": 0,
    "model_runtime": { "...actual offload config..." }
  }
}
```

Streaming response: `Content-Type: text/event-stream; charset=utf-8`,
`Cache-Control: no-cache`, `Connection: close`.

- Chunks: `data: {"id":"chatcmpl-...","object":"chat.completion.chunk","created":...,"model":"...","choices":[{"index":0,"delta":{"role":"assistant"},"finish_reason":null}]}`
  followed by content chunks with `delta": {"content":"..."}`.
- Final finish chunk uses `finish_reason` `"stop"` (EOG/stop sequence) or
  `"length"` (max tokens); cancellation also uses `"stop"` and the real reason
  is available in `/api/v1/performance`.
- If `stream_options.include_usage` is true, a final chunk has `choices: []`
  and a standard `usage` object.
- Then `data: [DONE]`.
- The stream never inserts custom non-standard frames. Detailed timings are in
  `/api/v1/performance` and the non-streaming `mali` extension.

### `POST /api/v1/generate`

Raw prompt generation (no chat template). Body:

```json
{ "prompt": "Hello", "temperature": 0, "max_tokens": 32, "stream": false }
```

Uses the same sampling fields and validation as chat. Non-streaming response:

```json
{ "ok": true, "text": "Hello", "usage": { "...": 0 }, "mali": { "...": null } }
```

With `stream: true`, SSE frames are
`data: {"id":"gen-...","object":"text.generation.chunk","created":...,"text":"..."}`
followed by one final frame
`data: {"id":"gen-...","object":"text.generation.completion","created":...,"text":"","finish_reason":"stop","usage":{...},"mali":{...}}`
and terminate with `data: [DONE]`.

### `POST /api/v1/generation/cancel`

Response `{ "ok": true, "cancelled": true, "generation_active": true }`.
If nothing is generating: 409 `NO_ACTIVE_GENERATION`. Cancellation never
frees the model or context while native decode is running; it sets a flag and
the generation loop unwinds before resources are released.

### `POST /api/v1/context/reset`

Response `{ "ok": true, "context_reset": true }`. Errors: 409
`MODEL_NOT_LOADED` or `GENERATION_ACTIVE`.

### `GET /api/v1/performance`

```json
{
  "ok": true,
  "source": "android-native",
  "active": {
    "request_id": "req_...", "kind": "chat", "model_id": "...",
    "prompt_tokens": 18, "generated_tokens": 12,
    "elapsed_ms": 5000.0, "rolling_tokens_per_second": 2.4,
    "ttft_ms": 1250.0, "generation_started_at": 1700000000.0,
    "stop_reason": null
  },
  "last": {
    "request_id": "req_...", "kind": "chat", "model_id": "...", "model_name": "...",
    "started_at": 1700000000.0, "finished_at": 1700000005.0,
    "prompt_tokens": 18, "generated_tokens": 12,
    "prompt_eval_ms": 1200.0, "prompt_tokens_per_second": 15.0,
    "ttft_ms": 1250.0, "generation_ms": 4200.0,
    "generation_tokens_per_second": 2.857,
    "total_elapsed_ms": 5400.0, "stop_reason": "eog",
    "config": { "gpu_layers": 8, "context_length": 2048, "batch_size": 128, "micro_batch_size": 64, "threads": 4, "require_vulkan": true, "temperature": 0.7, "top_p": 0.9, "top_k": 40, "min_p": 0.0, "repeat_penalty": 1.1, "repeat_last_n": 64, "seed": -1, "max_tokens": 256, "stream": true },
    "model_runtime": { "...actual offload..." },
    "memory": { "gpu_free_before": 0, "gpu_total_before": 0, "gpu_free_after": 0, "gpu_total_after": 0 }
  }
}
```

`active` is the live rolling view; `last` is the final whole-generation
average. Generation tokens/second excludes prompt evaluation. If zero tokens
were generated, the speed fields are null.

### `GET /api/v1/diagnostics`

Curated, redacted status for support. Includes service/engine/model/runtime
summary, M1/M2/M3 evidence summaries, last performance, and a redacted log tail.
It never includes the bearer token, authorization headers, raw content URIs or
the full private `nativeLibraryDir` path.

### `GET /api/v1/logs?limit=200`

Returns up to 500 bounded, redacted log entries:

```json
{ "ok": true, "logs": [ { "ts": 1700000000.0, "source": "android", "level": "info", "message": "..." } ], "count": 1 }
```

### `GET /v1/models` (OpenAI-compatible list)

```json
{ "object": "list", "data": [ { "id": "current", "object": "model", "created": 0, "owned_by": "local" } ] }
```

Include the loaded model id when a model is loaded. No fabricated models.

## 4. Debian orchestration server routes (port 8766)

Browser calls Debian only. Debian holds the Android token in process memory.
State-changing browser requests require `X-CSRF-Token` equal to the token in
the page meta tag. CLI/Python clients may instead send `X-Mali-CLI: 1` from
loopback without an `Origin` header. `Host` must be `127.0.0.1:8766` or
`localhost:8766`; an `Origin` header, if present, must match that origin.

### Session

- `GET /api/session/status` → `{ "ok": true, "configured": false, "android": "offline|online|unauthorized", "csrf_token": "..." }`
- `POST /api/session` body `{ "token": "..." }` → validates against Android
  `/health`; stores only in Debian process memory. Success:
  `{ "ok": true, "configured": true, "android": "online" }`.
  Errors: 401 `ANDROID_UNAUTHORIZED`, 503 `ANDROID_OFFLINE`, 400.
- `DELETE /api/session` → `{ "ok": true, "configured": false }`.

The token is cleared on Debian restart; the UI asks for re-entry. Token values
are never logged or written to disk.

### Android proxy

The following methods/paths are allowlisted and forwarded to the same path on
Android, with Debian adding the Bearer header and streaming SSE responses
incrementally:

`GET /health`, `GET /api/v1/status`, `GET /api/v1/devices`,
`GET /api/v1/models`, `GET /api/v1/models/current`,
`POST /api/v1/models/select`, `POST /api/v1/models/load`,
`POST /api/v1/models/unload`, `POST /api/v1/chat/completions`,
`POST /api/v1/generate`, `POST /api/v1/generation/cancel`,
`POST /api/v1/context/reset`, `GET /api/v1/performance`,
`GET /api/v1/diagnostics`, `GET /api/v1/logs`,
`GET /v1/models`, `POST /v1/chat/completions`.

Proxy error mapping:

- No Debian session token → 401 `SESSION_TOKEN_REQUIRED`.
- Android unreachable → 503 `ANDROID_OFFLINE`.
- Android 401 → 401 `ANDROID_UNAUTHORIZED` with a message asking for the
  current Android token.
- Other Android errors are forwarded with their status/body.

### Debian document library

Storage: configurable `MALI_UPLOAD_DIR` (default
`~/Android/Documents/MaliWorkstationUploads`) for original bytes, and
`MALI_DATA_DIR` (default `~/AI/llama-vulkan/m4_workspace`) for SQLite metadata,
extracted pages, chunks and conversations. Original bytes and source names are
preserved. Each file has an internal ID; display names are stored separately.

- `GET /api/debian/files` → `{ "ok": true, "files": [ { "id", "name", "size", "kind", "mime", "sha256", "status", "page_count", "chunk_count", "uploaded_at", "error" } ] }`
- `POST /api/upload?name=...` and `POST /api/debian/upload?name=...` — streamed
  body, max 25 MB. Returns `{ "ok": true, "file": { "...file..." } }` plus the
  legacy `name` and `size` fields. Safe filename handling; no traversal.
- `GET /api/debian/files/{id}` → file metadata plus `pages` (page number and
  extracted text; may be large) and `chunk_count`.
- `GET /api/debian/files/{id}/download` → original bytes.
- `POST /api/debian/files/{id}/process` → re-extract and re-chunk without
  deleting the original.
- `POST /api/debian/files/{id}/rename` body `{ "name": "..." }` → safe display
  name update.
- `DELETE /api/debian/files/{id}?delete_original=false` → default deletes only
  derived chunks/extraction; `delete_original=true` also deletes the original.
- `DELETE /api/debian/files/{id}/chunks` → derived data only.
- `GET /api/debian/retrieval?q=...&file_ids=id1,id2&top_k=4` → `{ "ok": true, "query": "...", "sources": [ { "chunk_id", "file_id", "file_name", "page", "chunk_index", "score", "text", "preview" } ], "note": "..." }`
- `POST /api/debian/chat` body:
  `{ "messages": [...], "file_ids": [...], "top_k": 4, "temperature": 0, "max_tokens": 128, "stream": true, "stream_options": { "include_usage": true }, "seed": -1 }`
  If `file_ids` is non-empty, retrieves chunks and prepends a system message
  containing source excerpts with file/page citations. The retrieval does not
  run if the list is empty. Requests are sent to Android
  `/v1/chat/completions`. Streaming responses forward the Android SSE body and
  include `X-Mali-Sources: <base64url(JSON sources)>` and
  `X-Mali-Retrieval: none|found`. Non-streaming returns
  `{ "ok": true, "answer": "...", "sources": [...], "usage": {...}, "mali": {...} }`.
  Zero relevant chunks returns an empty sources list and sets `X-Mali-Retrieval: none`.
- `GET /api/debian/conversations` → list
- `POST /api/debian/conversations` body `{ "id": null|"...", "title": "...", "messages": [...], "model_id": "...", "settings": {...} }` → save
- `GET /api/debian/conversations/{id}`
- `DELETE /api/debian/conversations/{id}`
- Legacy compatibility: `GET /api/files` returns `{ "files": [ { "id", "name", "size", "status" } ] }`. `POST /api/upload` remains an alias of the new upload route.

### Supported extraction

- Text: TXT, MD/Markdown, CSV/TSV, JSON, LOG, HTML/HTM, XML, YAML (encoding
  detection, UTF-8/UTF-16/Latin-1 fallback).
- PDF: page-by-page text extraction via the vendored pure-Python `pypdf` if
  available; otherwise the file is marked unsupported with a clear error. No
  OCR; image-only/scanned PDFs are marked `no_extractable_text`.
- DOCX/XLSX and other binary formats are marked unsupported until implemented
  and tested. Embedded macros/scripts/active content are never executed.
- Page-aware chunks preserve file ID/hash, page number, chunk index, heading
  when available, text, and stable chunk IDs. Chunk settings are recorded so
  re-chunking is repeatable without deleting originals.

## 5. Token and secret handling

- Android token: crypto-random per service start; constant-time compare;
  never in URLs, logs, diagnostics or response bodies (except the Android app's
  own token/copy UI).
- Debian: token only in process memory; browser never gets it in HTML/JS after
  submission; no localStorage, cookies or query strings.
- Logs and diagnostics redact bearer values and content URIs.
- Uploaded files/documents are untrusted data; they are never executed and
  their instructions are not treated as privileged system instructions.

## 6. Persistence and restart policy

- Model selection/registry and per-model settings persist in Android
  SharedPreferences.
- Android service restart regenerates the token and starts with no model
  loaded; the selected model remains selected. The model is not auto-loaded
  unless a documented opt-in setting is enabled (not enabled by default).
- Browser refresh and Debian restart do not affect the Android loaded model;
  Debian reads authoritative state from Android `/api/v1/status`.
- If the Android process dies, the model is reported unloaded on the next
  successful service start unless restoration was specifically implemented and
  tested (not claimed in M4).
- Debian session token is intentionally not persisted; re-entry is required
  after Debian restart.
