# Mali AI Workstation M4 — Debian 13 orchestration plane

This directory is the Debian side of Milestone 4. It contains:

| File | Purpose |
| --- | --- |
| `ai_workstation.py` | Threaded Python 3 stdlib HTTP server on `127.0.0.1:8766`: session/CSRF protection, allowlisted Android proxy, document library, extraction, page-aware chunking, retrieval, RAG chat, conversations, legacy file routes, and the shared web UI. |
| `mali_ai_client.py` | Reusable `MaliAIClient` for StudyHub and other local applications: status, models, load/unload, streaming and non-streaming chat, benchmark, upload, logs. |
| `mali-ai` | Executable CLI wrapper around `MaliAIClient`. |
| `tests/test_m4.py` | Integration tests with an in-process fake Android server (no phone required). |
| `vendor/pypdf/` | Vendored pure-Python pypdf 7.4.2 for PDF text extraction, with its BSD-3-Clause `LICENSE` and dist-info metadata. |

Only the Python standard library plus the optional vendored pypdf is used. No
pip, system packages, Node runtime or cloud service is required.

## Quick start

Start the Android M4 service first (it listens on `http://127.0.0.1:18080`
and shows a fresh Bearer token). Then start Debian:

```bash
cd /home/gabbar/AI/llama-vulkan/llama-android-vulkan-build
python3 debian/ai_workstation.py
```

Open `http://127.0.0.1:8766/` (or `http://127.0.0.1:8766/ui/`) and paste the
current Android token into the session form. Debian validates it with Android
`/health` and keeps it **only in process memory**.

The server prints its URL, Android URL, web directory, upload directory and
data directory at startup. It serves the shared UI `web/index.html`,
`web/app.js` and `web/style.css` and replaces the
`<meta name="mali-csrf" content="{{CSRF_TOKEN}}">` tag with the per-process
CSRF token.

No Android device is needed for the automated tests (they use a fake Android
HTTP server), but real chat/model control requires the Android service.

## Environment variables

| Variable | Default | Meaning |
| --- | --- | --- |
| `MALI_ANDROID_URL` | `http://127.0.0.1:18080` | Android engine base URL. |
| `MALI_WORKSTATION_HOST` | `127.0.0.1` | Bind host. Keep loopback; LAN exposure is not a supported security mode. |
| `MALI_WORKSTATION_PORT` | `8766` | Bind port. |
| `MALI_UPLOAD_DIR` | `~/Android/Documents/MaliWorkstationUploads` (`/home/gabbar/Android/Documents/MaliWorkstationUploads` for the target user) | Original uploaded bytes. |
| `MALI_DATA_DIR` | `~/AI/llama-vulkan/m4_workspace` (`/home/gabbar/AI/llama-vulkan/m4_workspace`) | SQLite metadata, extracted pages, chunks and conversations. |
| `MALI_WEB_DIR` | `<repository>/web` | Shared web UI. If this file is deployed to the live `~/AI/llama-vulkan/ai_workstation.py` location, the sibling repository's `web/` is found automatically. |
| `MALI_MAX_UPLOAD_MB` | `25` | Upload limit in MB. |
| `MALI_CHUNK_SIZE` | `1200` | Chunk target size in characters (64..20000). |
| `MALI_CHUNK_OVERLAP` | `200` | Chunk overlap in characters (must be smaller than chunk size). |
| `MALI_MAX_CHUNKS_PER_FILE` | `20000` | Cap on chunks indexed per file. |
| `MALI_MAX_JSON_MB` | `4` | Cap on non-upload JSON request bodies. |
| `MALI_DEBUG_LOG` | unset/false | If `1`/`true`, also prints the redacted in-memory log to stderr. Access bodies and query strings are still never logged. |

CLI/client-side variables:

| Variable | Default | Meaning |
| --- | --- | --- |
| `MALI_WORKSTATION_URL` | `http://127.0.0.1:8766` | Debian server URL used by `MaliAIClient` and the CLI. |
| `MALI_ANDROID_TOKEN` | unset | Optional one-time token source for the session exchange. Prefer the hidden `getpass` prompt; never put a token in shell history or command-line arguments. |

Useful server flags: `--host`, `--port`, `--android-url`, `--data-dir`,
`--upload-dir`, `--web-dir`, `--max-upload-mb`, `--debug`.

## API routes

The implemented contract is `docs/M4_API.md`. Browser requests go only to
Debian; Debian adds the Android Bearer header when proxying. The allowlisted
Android method/path pairs are exactly those in the API document. Two small
extensions beyond that document:

- The shared UI is also served under `/ui/` (relative asset paths and
  root-relative API paths make both `/` and `/ui/` work).
- `GET /api/debian/logs?limit=200` exposes the bounded, redacted, in-memory
  Debian operational log. It contains no request bodies or query strings.

All responses carry `Cache-Control: no-store` and `X-Request-Id`. Errors use
the structured `{"error": {"code", "message", "request_id"}}` format. Request
bodies for JSON routes are capped by `MALI_MAX_JSON_MB`.

## Security model

- **Loopback by default.** The server binds `127.0.0.1:8766`. Changing the host
  variable is an explicit opt-out of the default network isolation.
- **Host and Origin checks.** The `Host` header must be an allowed local
  host/port; an `Origin` header, if present, must match that host. Cross-origin
  browser access is not enabled (no CORS response headers).
- **CSRF.** State-changing browser requests must carry `X-CSRF-Token` equal to
  the per-process token injected into the page meta tag and returned by
  `GET /api/session/status`. The token is not the Android token.
- **CLI header.** A loopback client with `X-Mali-CLI: 1`, no `Origin` header and
  no CSRF header is accepted for state-changing requests. The CLI uses this
  from loopback.
- **Android token only in server memory.** `POST /api/session` validates the
  submitted token against Android `/health`, then stores it in
  `SessionState` only. It is not written to disk, SQLite, conversations, logs,
  HTML or JavaScript. The browser receives only the CSRF token. On Debian
  restart the token is gone and the UI asks again.
- **Token rotation.** If Android answers 401 to a proxied request, Debian clears
  its stored token, reports `ANDROID_UNAUTHORIZED`, and the UI/CLI asks for the
  current Android token. Android 401 is never confused with "offline".
- **Allowlist only.** The proxy never fetches arbitrary URLs or forwards
  arbitrary methods. Wrong methods on known paths receive 405; unknown paths
  are 404.
- **Redaction and no prompt logging.** Bearer values, `Authorization` headers,
  `content://` URIs, `token=`/`password=` parameters and the current token are
  redacted in logs. Access logging records method, path without query string,
  and status only; request bodies and prompt content are not logged. Debug
  stderr logging is opt-in.
- **Documents are untrusted data.** Extraction never executes uploaded files,
  macros, scripts or active content. HTML script/style/noscript/template
  content is discarded. Retrieved document excerpts are wrapped and labelled
  as untrusted in the RAG system prompt. The server does not add shell, agent or
  tool execution.
- **Upload safety.** Uploads stream to a temporary file and are atomically
  moved into the upload directory. Display names are sanitized to a basename;
  disk names are separate and ID-prefixed. Traversal attempts, hidden files,
  symlink escapes and path-looking file IDs are refused. The original bytes are
  never executed.
- **No cookies, no localStorage token, no query-string token.** The browser
  holds only the CSRF token generated by Debian.

## Document library

Storage layout:

- `MALI_UPLOAD_DIR/<file_id>__<sanitized-name>` — original bytes. The display
  name is stored separately in SQLite.
- `MALI_DATA_DIR/m4.sqlite3` — `files`, `pages` and `chunks` tables (WAL mode).
- `MALI_DATA_DIR/conversations/<conv_id>.json` — conversation records, written
  atomically with a temporary file + `os.replace` (mode 0600).

Upload behavior:

- `POST /api/debian/upload?name=...` and the legacy alias `POST /api/upload`
  accept a streamed body (Content-Length or chunked), with a default 25 MB cap,
  and auto-process synchronously. Pre-existing M3 files in the upload directory
  are registered at startup as `uploaded` and can then be processed with
  `POST /api/debian/files/{id}/process`.
- `GET /api/debian/files` returns `id`, `name`, `size`, `kind`, `mime`,
  `sha256`, `status`, `page_count`, `chunk_count`, `uploaded_at`,
  `processed_at`, `error`, `extractor`, `chunk_settings`.
- `GET /api/debian/files/{id}` returns metadata plus top-level `pages`
  (`{page, text}`) and `chunk_count`.
- `POST /api/debian/files/{id}/process` re-extracts and re-chunks without
  touching the original.
- `POST /api/debian/files/{id}/rename` changes only the display name.
- `DELETE /api/debian/files/{id}` defaults to removing derived pages/chunks and
  resetting to `uploaded`; `?delete_original=true` also removes the original
  and the file record.
- `DELETE /api/debian/files/{id}/chunks` removes only derived data.
- Legacy `GET /api/files` returns `{id, name, size, status}`.

### Supported formats

- **Text (page 1):** TXT, MD/Markdown, CSV/TSV, JSON, LOG, HTML/HTM, XML, YAML
  (`.yaml`/`.yml`). Encoding handling: UTF-8/UTF-16/UTF-32 BOMs, UTF-8, a
  UTF-16 NUL-pattern heuristic without BOM, cp1252 and Latin-1 fallback.
  Binary/NUL content is rejected as an extraction error.
- **HTML/HTM:** text is collected with the standard-library parser; script,
  style, noscript and template content is not returned.
- **PDF:** page-by-page text extraction with the vendored
  `pypdf` 7.4.2 (`debian/vendor/pypdf`, BSD-3-Clause, with `LICENSE`). Page
  boundaries and page numbers are preserved. A PDF with no extractable text on
  any page is marked `no_extractable_text` with an explicit "may be scanned/
  image-only; OCR is not installed" message. No OCR is run silently.
- **Unsupported:** DOCX, XLSX and all other binary/unknown formats are marked
  `unsupported` with a clear error. They are never claimed as supported.
- Extraction errors are recorded as status `error`. Embedded macros/scripts/
  active content are never executed.

### Chunking and stable IDs

- Page-aware: each page is chunked independently and chunks are tagged with the
  1-based page number.
- Defaults are 1200-character target chunks with 200-character overlap,
  preferring sentence boundaries and falling back to word boundaries. Settings
  (`chunk_size_chars`, `overlap_chars`, `boundary`, `version`) are recorded in
  each chunk row and in the file's `chunk_settings`.
- `chunk_index` restarts at 0 on each page.
- Markdown ATX headings (`# ...`) are recorded as chunk `heading` when they
  precede the chunk.
- Chunk ID: `chk_` plus the first 32 hex characters of
  `sha256(file_sha256 + "\x1f" + page + "\x1f" + chunk_index + "\x1f" + text +
  "\x1f" + canonical_settings_json)`. Re-processing the same bytes with the
  same settings produces the same IDs. The original file is never deleted by
  re-chunking.
- Chunk count is capped by `MALI_MAX_CHUNKS_PER_FILE`; when reached, the file
  remains `processed` and the error field records the truncation notice.

### Retrieval and RAG chat

- Retrieval is deterministic Python scoring: token overlap with a BM25-like
  formula (`k1=1.5`, `b=0.75`) over chunks of selected `file_ids`, or over all
  `processed` files when no IDs are given. No embeddings or network dependency
  is used. Latin text is tokenized per word; CJK runs are tokenized per
  character. Results are sorted by score with stable tie-breaks and include
  `chunk_id`, `file_id`, `file_name`, page, chunk index, heading, score, full
  `text`, `preview` and the file hash. `top_k` is 1..50 (default 4).
- `POST /api/debian/chat` validates `messages`, `file_ids`, retrieval `top_k`,
  `stream`, `stream_options`, and Android sampling fields
  `temperature`/`max_tokens`/`seed` etc. It retrieves only when `file_ids` is
  non-empty, using the latest user message as the query.
- Retrieved excerpts are injected as a prepended **system message** that marks
  them as untrusted data, labels each source with file name and page, and tells
  the model to say when the excerpts do not contain the answer. The source
  budget is capped from the loaded Android context length
  (`max(800, min(8000, 2 * context_length))` characters) and only sources that
  actually fit are reported. Prompt injection inside a document is data, not a
  privileged instruction.
- Streaming responses forward the Android SSE body incrementally and carry
  `X-Mali-Sources: <base64url(JSON)>` and
  `X-Mali-Retrieval: found|none`. The streaming header sources are compact
  (`text` capped at 400 characters, plus `preview`) to respect header size
  limits; use `GET /api/debian/retrieval` for full text. Non-streaming responses
  return `{ok, answer, sources, usage, mali, finish_reason}`.
- If no relevant chunks are found, sources are empty and
  `X-Mali-Retrieval: none`; no document context is invented.

### Conversations

- `GET /api/debian/conversations` lists summaries.
- `POST /api/debian/conversations` creates (server-generated
  `conv_<16 hex>` ID when `id` is null) or updates an existing conversation.
  Messages are validated and optional UI metadata (`documents`, `sources`,
  `metrics`, `retrieval`, `error`, `warning`, `finish_reason`, etc.) is
  preserved opaquely. Unknown IDs and malformed IDs are 404.
- `GET /api/debian/conversations/{id}` returns the full record.
- `DELETE /api/debian/conversations/{id}` removes it.

## Python client and CLI

`MaliAIClient` defaults to `http://127.0.0.1:8766` and talks only to Debian:

```python
from mali_ai_client import MaliAIClient

client = MaliAIClient()
client.configure(token)          # one-time token exchange, or set MALI_ANDROID_TOKEN
print(client.status())
print(client.models())
client.load(gpu_layers=8)

answer = client.chat("Explain Vulkan offload.", max_tokens=128)
print(answer["answer"])

stream = client.chat("Stream this.", stream=True)
print("".join(stream.iter_text()))

doc = client.upload("notes.pdf")
result = client.chat("What does the document say?", file_ids=[doc["file"]["id"]], stream=True)
print(result.sources)            # provenance from X-Mali-Sources
print("".join(result.iter_text()))

bench = client.benchmark(lengths=(32, 64), repeats=3, warmup=1)
print(bench["lengths"][0]["median"])
```

Methods include `status`, `engine_status`, `models`, `current_model`, `load`,
`unload`, `select_model`, `cancel_generation`, `performance`, `logs`, `chat`
(streaming `ChatStream` or non-streaming dict), `benchmark`, `upload`, `files`,
`retrieval`, `session_status`, `configure`, `clear_session` and
`ensure_android_session`. Tokens are never accepted as command-line arguments;
the client reads `MALI_ANDROID_TOKEN` for one exchange or uses a hidden
`getpass` prompt via `ensure_android_session(prompt=True)`.

The CLI:

```bash
cd /home/gabbar/AI/llama-vulkan/llama-android-vulkan-build
./debian/mali-ai status
./debian/mali-ai models
./debian/mali-ai load --gpu-layers 8 --context-length 2048
./debian/mali-ai unload
./debian/mali-ai chat "Explain Vulkan offloading."
./debian/mali-ai chat "What does the report say?" --file file_0123456789abcdef
./debian/mali-ai chat "hello" --no-stream
./debian/mali-ai benchmark --lengths 32,64 --repeats 3 --warmup 1
./debian/mali-ai upload ~/Documents/notes.pdf
./debian/mali-ai logs --limit 200
```

The first Android-backed command reuses the Debian server-side session if it
exists; otherwise it exchanges `MALI_ANDROID_TOKEN` or prompts with a hidden
`getpass` input once. That same session is reused by later commands until the
Debian server restarts or the session is cleared. Use `--json` before a command
for raw JSON output. `mali-ai upload` is a Debian-local operation and does not
require an Android session.

Benchmark notes: the client uses a fixed built-in prompt (overridable with
`--prompt`), performs warm-up runs, measures the requested output lengths
(default 32/64/128 tokens), records the Android `mali` metrics block per run,
and reports the median. Missing metrics are an error, not a fabricated number.
A full default run (3 lengths × 3 repeats plus warm-up) can take many minutes
on the phone and can warm/throttle the device; use `--repeats 1 --lengths 32`
for a quick check. These are measured generation metrics, not a promise of
tokens/sec.

To install the CLI without copying the client, symlink it:

```bash
ln -s ~/AI/llama-vulkan/llama-android-vulkan-build/debian/mali-ai ~/.local/bin/mali-ai
```

## Fallbacks and deferrals

- **PDF library unavailable:** if the vendored pypdf cannot be imported, PDF
  files are marked `unsupported` with a precise "vendor/pypdf could not be
  imported" error. The server still runs. The vendor directory is searched
  beside the server, in the repository's `debian/vendor`, and in the sibling
  repository checkout for live-copy deployments.
- **Encrypted/password PDFs:** handled only as far as the pure-Python pypdf
  provider allows; if decryption cannot be performed the file is marked
  `error` with a clear message. No cryptography package is installed or
  vendored.
- **Scanned PDFs:** no OCR. They are marked `no_extractable_text`; OCR is not
  run silently or advertised.
- **DOCX/XLSX:** not implemented; marked unsupported. Other binary formats are
  likewise unsupported.
- **Embeddings/reranking:** not implemented. Retrieval is the deterministic
  BM25-like scorer described above.
- **Model execution:** Debian never loads Android `.so` libraries. All
  inference, GPU layers, cancellation and performance metrics come from the
  Android engine. Debian cannot manufacture a fake loaded model or fake
  tokens/sec.
- **Processing is synchronous.** Uploads/process calls extract and chunk in the
  request; there is no background job queue. The chunk cap and 25 MB upload cap
  bound the work.
- **Network exposure:** no TLS, reverse-proxy integration or LAN authentication
  is provided; the supported deployment is loopback. The `X-Mali-CLI` loopback
  shortcut is deliberately not a remote authentication mechanism.
- **Legacy M3 files** in the upload directory are registered but not
  auto-processed; call the process route or use the UI.
- **OpenAI compatibility:** only the documented subset is supported; unknown
  fields are rejected by Android/Debian, and advanced sampling parameters not
  listed in the contract are not silently forwarded.
- **Browser E2E:** the shared UI is maintained in `web/`. Debian-side tests use
  a fake Android server and verify static serving/CSRF injection and all API
  routes; real device acceptance is performed by the lead against the Android
  service.

## Tests

Run from the repository root:

```bash
cd /home/gabbar/AI/llama-vulkan/llama-android-vulkan-build
python3 -m unittest discover -s debian/tests -v
# equivalent direct invocation used during development:
python3 debian/tests/test_m4.py
```

The suite starts a fresh fake Android server and a fresh Debian server per test
and covers:

- Android proxy allowlist and `Authorization` forwarding;
- session validation, Android 401/token rotation, offline `503` mapping;
- truly incremental SSE pass-through (upstream holds the second chunk until
  the test has read the first);
- CSRF and loopback CLI-header protections, Host/Origin validation;
- session-token non-persistence/non-logging and prompt-redaction checks;
- upload path traversal/safe names, CSRF on upload and oversized-body rejection;
- text extraction (including encoding fallbacks and HTML script stripping),
  vendored-PDF page extraction and scanned/no-text PDF handling;
- page-aware chunk provenance, stable chunk IDs, re-processing without
  deleting originals, deterministic retrieval and file selection;
- RAG prompt assembly, streaming source headers, conversation CRUD;
- the Python client (env token exchange, streaming chat, upload, benchmark
  median and missing-metrics error, logs) and the CLI (session reuse, upload
  without token, streaming chat, JSON benchmark).

At the time of delivery the suite reports **40 tests, all passing**, with no
ResourceWarnings.

## Live deployment (for the lead)

No live file was modified while producing this directory. The M3 live files
`/home/gabbar/AI/llama-vulkan/ai_workstation.py` and `ai_ui.py` remain
untouched. The new server should own port 8766; stop the old server first.

```bash
# Back up the existing live workstation file first.
cp ~/AI/llama-vulkan/ai_workstation.py ~/AI/llama-vulkan/ai_workstation.py.m3-backup

# Deploy the M4 server over the live port-8766 server.
cp ~/AI/llama-vulkan/llama-android-vulkan-build/debian/ai_workstation.py \
   ~/AI/llama-vulkan/ai_workstation.py

# Start it (foreground; use the lead's service manager/background mechanism if preferred).
python3 ~/AI/llama-vulkan/ai_workstation.py
```

The live copy finds the shared UI at the sibling repository's `web/` directory
and the vendored pypdf at its `debian/vendor/` automatically. If the repository
is somewhere else, set `MALI_WEB_DIR` and keep `debian/vendor` accessible, or
run the repository copy in place:

```bash
cd ~/AI/llama-vulkan/llama-android-vulkan-build
MALI_WEB_DIR="$PWD/web" python3 debian/ai_workstation.py
```

Deployment sets no credentials and writes no token to disk. After restart, the
UI asks for the current Android session token; the Android-selected/loaded
model is read from the Android API and is not affected by Debian restart.
