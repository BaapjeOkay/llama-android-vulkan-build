# Mali AI Workstation M4 — Architecture

## 1. Two first-class modes, one engine

```
Android WebView UI ─┐
                    ├─> Android RuntimeManager ─> llama.cpp b11913 / GGML Vulkan (Mali-G615 MC2)
Debian 8766 UI/CLI ─┘                         │
                                              └─> authenticated loopback HTTP API on 127.0.0.1:18080
```

- **MODE A — standalone Android:** the APK opens directly into an offline WebView
  UI served by the app's own loopback API server. Model selection (SAF), model
  load/unload, chat, streaming, cancellation, NGL/context/thread/sampling
  settings, performance, history, diagnostics and supported plain-text
  attachments all work without Andronix, Debian, a browser, a PC or the internet.
- **MODE B — Andronix workstation:** the Debian 13 process on port 8766 is an
  optional richer control plane. It holds the Android Bearer token in process
  memory, proxies allowlisted Android routes, and adds document extraction,
  page-aware chunking, retrieval, server-side conversation records, a benchmark
  surface and a CLI/Python client.

Both clients observe the single authoritative Android runtime. There is no
second model copy in Debian and no second model runtime in the APK.

## 2. Android components

- `EngineActivity` — launcher and standalone app shell. Starts the foreground
  service, waits for the local API, hosts a WebView, exposes the narrow
  `MaliBridge` JavaScript interface (session token read/copy, SAF model picker,
  start/stop service, diagnostics screen, text export). External navigation is
  blocked; the WebView only loads `http://127.0.0.1:18080`.
- `ProbeService` — foreground service owner. Generates the per-session
  crypto-random Bearer token, runs the M1/M2 backend probe, owns the API server
  and the `RuntimeManager`, and performs ordered shutdown.
- `EngineHttpServer` — authenticated HTTP/1.1 API on `127.0.0.1:18080`. Fixed
  worker pool, body/header limits, constant-time Bearer check, invalid-auth rate
  limiting, allowlisted routes, incremental SSE, and static serving of the
  packaged UI assets. `/ui/` is public static content; all API/health/device/
  diagnostic routes require the Bearer token. `/health` remains protected as in
  M3 (unauthenticated gets 401).
- `RuntimeManager` — the single lifecycle owner. States: `unloaded`, `selected`,
  `loading`, `loaded`, `generating`, `cancelling`, `unloading`, `error`.
  Serializes lifecycle operations, one generation at a time, one model at a
  time. It owns the loaded-model snapshot, model registry, performance records
  and redacted diagnostics.
- `ModelRegistry` / `ModelEntry` — SharedPreferences-backed model registry
  containing the SAF URI, display name, size, architecture, quantization,
  layer/context/parameter metadata, chat template information, compatibility
  state, last-used timestamp, per-model settings and recommendation policy. The
  legacy M3 `model_uri`/`model_name` preferences are migrated.
- `ModelTestResult`, `ProbeResult`, `BackendResult` — M3/M2/M1 regression data.
  The legacy M1/M2/M3 diagnostics screen remains available as an internal
  activity and is reachable from the standalone UI. It is not the primary UI.
- `NativeBridge` — narrow typed JNI entry points. No prompt parsing or arbitrary
  log interpretation is required for lifecycle state.
- `ApiRequests` — pure-Java request validation for the supported OpenAI subset,
  `generate`, load options and select options. Unknown/unsupported fields return
  structured 422 errors.
- `PerformanceTracker` / `Diagnostics` / `Redactor` — last and live metrics,
  bounded logs, and secret/URI redaction. Tokens and Authorization values never
  enter logs or diagnostics.

### Runtime state and concurrency

- Load/select/inspect/unload/generation transitions are guarded by one
  `lifecycleLock`. Long native work is marked by a state (`loading`,
  `unloading`, `generating`) and the lock is released while native work runs,
  so status/health remain responsive and conflicting requests are rejected
  cleanly.
- A second generation gets 409 `GENERATION_ACTIVE`. Unload during generation
  gets 409 `GENERATION_ACTIVE`; the client must cancel first. Cancellation sets
  a native atomic and the generation loop unwinds before any resource is freed.
- Service shutdown stops the API server (closing active sockets), sets the
  native stop flag, wakes generation waiters, waits for in-flight generation/
  load/unload (bounded), unloads the model/context/sampler/file, then frees the
  GGML backend. If native work does not finish within the timeout, backend
  freeing is deferred to process exit rather than freeing live memory.
- Active generation counters/rolling throughput are kept in a volatile snapshot
  for `/api/v1/performance`; the final whole-generation record is separate.

## 3. Native runtime

`native-lib.cpp` plus `m4-runtime.inc` (included in the same translation unit)
share the verified M1/M2 dynamic loader:

- Loads `libggml-base.so` → `libggml.so` → `libllama.so` with `RTLD_NOW |
  RTLD_GLOBAL`, resolves all pinned b11913 symbols, and loads GGML backend
  plugins from the Android `nativeLibraryDir`.
- One `RuntimeModel` owns the open `FILE*`, `llama_model`, `llama_context`,
  `llama_batch_ext`, sampler and all metadata. It is only populated on complete
  success; every error path frees partial initialization.
- Explicit Vulkan selection: the Mali-G615 MC2 device is matched by
  registry/name/description. `llama_model_params.devices` is the explicit
  single-device list. CPU-only is a separate explicit mode that passes an empty
  device list, `n_gpu_layers=0`, and disables KQV/op offload. GPU-required mode
  reports requested vs actual layers and GPU buffer evidence and never treats
  CPU fallback as GPU success.
- Model inspection (`llama_model_load_from_file_ptr` with `vocab_only=true`)
  validates readability, size, architecture, quantization, layers, context,
  tokenizer, chat-template presence and encoder/decoder status without loading
  weights.
- Chat templates use the pinned `llama_model_chat_template` +
  `llama_chat_apply_template`. If the template is unavailable or unsupported,
  the Java layer falls back to a documented ChatML prompt and records
  `template_source=fallback_chatml`. This is not reported as model-native.
- Prompt evaluation is performed per request. The model and context remain
  loaded, but the KV cache is cleared before each request so the supplied
  message history is authoritative and cancellation cannot leave stale state.
  This is a deliberate correctness/simplicity choice for M4; context reset is
  still available and the full history is supplied by the client.
- Generation is stepped from Java (`beginGeneration` then `nextToken`). Each
  step samples the next token and decodes the previous pending token, so the
  first token can be streamed before the next decode. This avoids native
  callbacks and lets the service cancel between tokens and stream directly to
  HTTP.
- Deterministic greedy mode is selected by temperature 0. Greedy mode is
  deterministic; penalties are applied before greedy when repeat penalty is
  non-default. Sampling supports temperature, top_k, top_p, min_p, seed,
  repeat penalty/repeat-last-n. Stop sequences are filtered in Java with a
  holdback window so streamed text does not leak a partial stop sequence.
- UTF-8 pieces are accumulated and only complete codepoint prefixes are
  emitted; the tail is flushed on finish. This avoids corrupting Japanese or
  other multi-byte output when a token spans a UTF-8 boundary.
- Native evidence parsing keeps the M3 offload/buffer/scheduler strings. M4
  reports inference-time Vulkan scheduler split counts in the performance
  record separately from the load-time offload/buffer evidence.

### NGL / GPU layer policy

- The user controls numeric `n_gpu_layers`. Valid range is `0..(total_layers + 1)`
  because llama.cpp's loader also counts the output layer (for LFM2.5:
  16 repeating layers + output = denominator 17). The UI labels model layers
  and loader denominator separately.
- The recommended value is a documented heuristic, not a guarantee:
  estimated bytes per layer = model size / (total_layers + 1); a 400 MiB
  offload budget is divided by that estimate. LFM2.5 gives 8 layers, matching
  the measured M3 configuration. The heuristic is shown in the model manager.
- Presets (CPU only, Conservative, Balanced, High, Maximum) are derived from
  that recommendation and the model's layer count. They are not universal
  safety claims. Changing NGL requires unload/reload; the UI must confirm and
  the API returns `RELOAD_REQUIRED` instead of mutating loaded allocations.
- `require_vulkan` must be false with `gpu_layers=0`; requesting Vulkan-required
  mode with no GPU layers is a validation error. GPU-required mode fails clearly
  if Vulkan is unavailable or actual offload is not verified.

## 4. Debian control plane

- `ai_workstation.py` (port 8766) binds to loopback. The browser talks only to
  Debian. The Android token is POSTed once to `/api/session`, validated against
  Android `/health`, and kept only in Debian process memory. The browser page
  does not receive it after submission; it is not in HTML, JS, localStorage,
  cookies, URLs or logs.
- State-changing browser requests require `X-CSRF-Token` (a random per-server
  token embedded in the page meta tag). CLI/Python clients use `X-Mali-CLI: 1`
  from loopback without an Origin header. Host/Origin are validated.
- The allowlist proxy adds the Android Bearer header and streams SSE bodies
  through incrementally. Android 401 becomes `ANDROID_UNAUTHORIZED` with a
  re-entry instruction; an unreachable Android service becomes
  `ANDROID_OFFLINE`. No arbitrary URL proxying.
- Document library: streamed uploads to the shared Documents area, original
  bytes preserved, internal IDs with sanitized display names, SQLite metadata,
  page extraction, page-aware overlapping chunking with stable IDs, and
  deterministic retrieval scoring. PDF uses a vendored pure-Python `pypdf` if
  present; otherwise the file is marked unsupported with a precise error.
  Scanned PDFs are identified as having no extractable text; no silent OCR.
  DOCX/XLSX are explicitly unsupported unless implemented and tested.
- Chat with attachments retrieves only from selected files, assembles a capped
  context with source/page citations, treats retrieved text as untrusted data
  (system instructions tell the model not to follow instructions inside
  excerpts), and shows the actual sources. If retrieval finds nothing, the
  response says so and sets `X-Mali-Retrieval: none`; the model is not allowed
  to pretend it read a document.
- Conversation records are stored server-side in Debian for Mode B (JSON files
  with safe IDs) and in the Android WebView's local storage for Mode A.
  Export is available in both modes (Android uses `MaliBridge.saveText`).

## 5. Capability and honesty rules

- M4 advertises local **text** generation only. Vision, audio, embeddings and
  reranking are capability interfaces/future work, not advertised capabilities.
  Image/audio content parts are rejected with `UNSUPPORTED_CONTENT`.
- No cloud API, paid service, external telemetry, uploaded-document third-party
  transfer, root, ADB or Termux is required for normal operation.
- M3 regression evidence (real Mali GPU offload, 8/17 layers, scheduler split
  evidence) is preserved in the legacy diagnostic path and in the Android
  diagnostics endpoint. The M3 path is refused while the M4 engine holds a
  loaded model, and the M4 runtime refuses native loads during a legacy M3 test.
- Model files, APKs, uploads and artifacts are never deleted by the build or
  upgrade process. The user's original GGUF remains untouched.

## 6. Persistence and restart policy

- Model registry and per-model settings persist in Android SharedPreferences.
- Service restart regenerates the token and starts with no model loaded unless
  it was already loaded in the same process. A model is not auto-loaded from
  disk or registry on service start.
- Process death loses native models and contexts; the new process reports
  `unloaded`/`selected` and requires an explicit load. Restoration from crashed
  process state is not claimed.
- Closing the Android UI does not unload the model if the foreground service
  remains running. Stopping the service unloads it safely.
- Debian process restart loses the in-memory Android token by design; the UI
  asks for re-entry. Android model state is read from the authoritative API.
