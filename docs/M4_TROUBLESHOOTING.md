# Mali AI Workstation M4 — Troubleshooting

## Android

### The app shows "Engine offline" / HTTP server did not start

- The engine binds to `127.0.0.1:18080`. Another process may already hold the
  port. Stop the other process or stop/restart the Android service.
- The foreground service requires Android 13+ notification permission for its
  notification. The app requests it on launch; the service can still run if it
  is denied, but the notification may be hidden. Long inference should keep the
  service in the foreground.
- Open **Settings → About → Start/Stop engine** or use the offline screen's
  Retry. The legacy diagnostics screen can show the M1/M2 backend probe state.

### The selected model is missing after an update

- The package name is unchanged, but a debug APK signed by a different CI key
  requires uninstall/reinstall, which can lose the app's SAF permission.
  Re-select the GGUF with **Select GGUF via SAF**.
- The original GGUF is not deleted by the app. The staged file is under
  `Documents/Andronix/` on shared storage.

### Model inspection fails or the model is marked unsupported

- The registry shows the architecture/quantization/layer/context/template
  metadata when inspection succeeds. A model with an architecture not compiled
  into the pinned llama.cpp b11913 libraries cannot be used; the app reports the
  architecture gate as unsupported rather than silently loading a different
  model.
- Encoder-decoder models are not supported by the M4 text chat runtime and are
  rejected during inspection/load. Rebuilds or model downloads are not performed
  automatically.
- A non-seekable/cloud document provider may not support native mmap. Use a
  locally available file provider (the staged shared Documents file is the
  intended path) and read the exact error in Diagnostics/Logs.

### NGL / GPU-layer requests

- Valid numeric range is `0..(total_layers + 1)`. The denominator includes the
  output layer (LFM2.5: 16 repeating layers + output = 17).
- `gpu_layers=0` and `require_vulkan=false` is the explicitly chosen CPU-only
  mode. `require_vulkan=true` with `gpu_layers=0` is rejected.
- If Vulkan is required but unavailable, the API returns a clear 503
  `VULKAN_REQUIRED`/`VULKAN_UNAVAILABLE`; it never reports CPU-only generation
  as GPU success.
- Requested and actual offload values are reported separately. If actual is
  less than requested, inspect the error/warning and `/api/v1/logs`. Changing
  NGL on a loaded model returns `RELOAD_REQUIRED`: unload and reload with
  confirmation.
- GPU memory is unified/shared on Mali. Do not interpret backend free-memory
  fields as dedicated VRAM. Lower context and NGL if the phone is under memory
  pressure.

### Generation stops, is empty, or context is rejected

- The engine evaluates the full supplied message history on every request and
  clears the KV cache first, so a cancelled request cannot poison the next one.
- If the prompt plus `max_tokens` does not fit the loaded context, the API
  returns 422 `CONTEXT_OVERFLOW` with token counts. Reduce max tokens, start a
  new chat, or trim history/attached excerpts. Chat may drop oldest non-system
  messages and reports `messages_trimmed`.
- An immediate end-of-generation token is a real empty model response; no text
  is fabricated. Inspect the prompt/chat template and model.
- Cancellation is safest at token boundaries. The service stops native decode
  on a best-effort basis; the model/context are not freed until native work
  unwinds.
- Temperature 0 selects deterministic greedy mode. Sampling filters are not
  applied in greedy mode except an explicitly non-default repeat penalty.

### Legacy M3 diagnostic test is refused

The M4 engine and the legacy M3 one-shot test cannot hold models at the same
time. Unload the M4 model (or wait for the active generation to finish) before
running the legacy M3 test. The M3 test itself is preserved for regression and
is not the primary M4 UI.

### Token changed / 401

The Android token is regenerated every time the service session starts. Copy
the current token from the Android app's token area. The token is never put in
diagnostics or logs.

## Debian workstation

### Debian says Android offline vs unauthorized

- **Offline** (503 `ANDROID_OFFLINE`): the Android engine is not running or
  port 18080 is not reachable from Debian. Start the Android app/engine.
- **Unauthorized** (401 `ANDROID_UNAUTHORIZED`): the Android service restarted
  and issued a new token. Re-enter the current Android token in the Debian
  session panel. Debian does not persist the old token.
- **No session** (401 `SESSION_TOKEN_REQUIRED`): enter the Android token on the
  Debian page. The browser never receives it back after submission.
- After Debian restart the token is intentionally gone; re-entry is required.

### Port 8766 / 18080 conflicts

Only one listener can bind `127.0.0.1:8766` (Debian) and
`127.0.0.1:18080` (Android). Stop the old process or choose a different
workstation port with `MALI_WORKSTATION_PORT`. The Android port is fixed by the
current engine/UI design.

### Document upload/extraction issues

- Upload limit defaults to 25 MB. Large uploads are streamed to the shared
  upload directory; do not exceed free storage.
- Supported text formats: TXT, MD/Markdown, CSV/TSV, JSON, LOG, HTML/HTM, XML,
  YAML. PDF is supported page by page only when the vendored pure-Python `pypdf`
  is available; otherwise the file is marked unsupported with a precise error.
- DOCX/XLSX and other binary formats are marked unsupported until implemented
  and tested. Embedded macros, scripts and active content are never executed.
- Image-only/scanned PDFs are identified as `no_extractable_text`; OCR is not
  silently run. Install/use an OCR pipeline explicitly if needed.
- If extraction or retrieval fails, inspect the file's status/error and the
  Debian log/diagnostics. Original bytes and source names are preserved.
- Deleting a file with `delete_original=false` removes derived extraction and
  chunks only; use the explicit delete-original confirmation to remove the
  original bytes.

### Retrieval finds nothing

Retrieval only searches selected files (or processed files for the Retrieval
tab). If chunks are not found, the UI says so and the chat prompt tells the
model not to pretend it read a document. Check file status, page extraction and
the query; do not attach a file that is still `unsupported`/`error`.

### CLI/client

Use `debian/mali-ai connect` to establish the Debian server-side token session;
do not put tokens in shell history or command-line arguments. The reusable
client is `debian/mali_ai_client.py`. The CLI needs the Debian server running
for its server-side session.

## Logs and redaction

- Android `/api/v1/logs` and `/api/v1/diagnostics` are authenticated and redact
  Bearer/Authorization values, content/file URIs and the native library path.
- Debian logs redact tokens and sensitive values; prompt content is not logged
  by default.
- Do not paste bearer tokens into bug reports. The Android app's own token
  screen is the only place the current session token is intentionally shown.

## Rollback to M3

The M3 branch/commit is preserved. Check out
`milestone-1-android-vulkan-probe` at `75c71a0` (or use the preserved M3 APK) to
roll back. No force-push or destructive rewrite of M3 is performed by M4.
