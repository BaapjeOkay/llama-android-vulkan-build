# Mali AI Workstation M4 — Tests and Acceptance Evidence

## 1. Automated checks in the repository

| Check | Command | Status |
| --- | --- | --- |
| Debian orchestration/document/proxy tests | `python3 debian/tests/test_m4.py` | **40 tests, OK** (18.3 s, local Debian 13/PRoot run) |
| Shared UI JavaScript syntax | `node --check web/app.js` | **OK** |
| Android debug APK build | GitHub Actions `android-vulkan-probe` on branch `milestone-4-local-ai-engine` | CI run/status/APK hash recorded in the M4 execution report |
| Packaged web assets | CI `unzip -l` check for `assets/index.html` | enforced by workflow |
| Packaged JNI entry points | CI `llvm-nm` check for M4 `NativeBridge_*` symbols | enforced by workflow |

The Debian tests cover the Android proxy allowlist, Bearer injection, Android
401/offline mapping, incremental SSE pass-through, session token handling
(no disk/log persistence), CSRF and CLI protections, upload traversal/limits,
text and PDF page extraction, page-aware chunk provenance, stable re-chunking,
retrieval determinism, conversation CRUD, redaction, and the CLI/Python client
with a fake Android server. They do not replace the on-device acceptance below.

The Android build is compile-verified by CI. **CI is not evidence of on-device
inference.** The APK must be installed and exercised on the Vivo T4x.

## 2. On-device acceptance checklist

The user runs these on the phone. Record the results (and the app's
**Copy Full Diagnostics**) with the final validation report.

### A. Install/start/auth

- [ ] Install the M4 APK; if signature conflict, uninstall the old debug app
      first, then install.
- [ ] Open **Mali AI Workstation**; the engine service starts; the UI loads
      from `http://127.0.0.1:18080/ui/`.
- [ ] Copy the token from the app (Settings/About or the header copy button).
- [ ] Unauthenticated `http://127.0.0.1:18080/health` returns HTTP 401 (for
      example `curl -s -o /dev/null -w '%{http_code}'` with no header from
      Debian; no token is placed in a URL).
- [ ] Authenticated status/health succeeds from the Android UI and, if used,
      from Debian after token submission.

### B. Backend and Vulkan

- [ ] Device/Vulkan status shows the Mali-G615 MC2, Vulkan plugin loaded, CPU
      plugin loaded, `Vulkan0`/IGPU, no software fallback.
- [ ] `/api/v1/devices` and the UI show real device evidence.

### C. Persistent model manager

- [ ] Select the LFM2.5 GGUF through Android SAF. Metadata inspection shows
      `lfm2`, Q5_K_M, 16 repeating layers, context/tokenizer/template info.
- [ ] Load with the desired NGL/context/batch/thread settings; load succeeds
      and reports requested vs actual GPU layers, loader denominator (17),
      repeating/output/CPU-resident layers, selected Vulkan device and GPU
      buffer evidence.
- [ ] The model stays loaded after closing/reopening the UI while the service
      is running.
- [ ] Unload releases the model; reload works. Changing NGL on a loaded model
      requires unload/reload and is never silent.
- [ ] `gpu_layers=0, require_vulkan=false` is CPU-only; `require_vulkan=true`
      with `gpu_layers=0` is rejected. A Vulkan-required load fails clearly if
      Vulkan is unavailable and does not report CPU-only generation as GPU
      success.

### D. Generation/streaming/cancel/API

- [ ] Non-streaming chat returns non-empty text with real token counts,
      timings, TTFT and generation speed.
- [ ] Streaming chat delivers incremental chunks and a final finish/USAGE
      frame followed by `[DONE]` (when include_usage is requested).
- [ ] A second generation while one is active is rejected with 409
      `GENERATION_ACTIVE`.
- [ ] Stop/cancel ends generation; the next request works. No native
      crash/leak is observed.
- [ ] Health/status remain responsive during generation.
- [ ] Invalid/unknown fields, malformed JSON, oversized bodies and invalid
      model/mode requests return the documented 4xx errors, never 200.
- [ ] An OpenAI-compatible client (or the Debian UI) can read `/v1/models` and
      use `/v1/chat/completions` with the documented subset.

### E. Document-assisted chat (Debian)

- [ ] Upload a text file and a PDF; extraction status and page numbers are
      shown; scanned/no-text PDFs are identified; unsupported formats are
      identified; originals remain on disk.
- [ ] Chunks are page-aware, stable across reprocess, and retrieval shows
      sources/pages.
- [ ] Chat with selected documents shows exactly which sources were used; if
      nothing relevant is found, it says so rather than pretending.
- [ ] Delete derived chunks without deleting original bytes; delete-original
      requires the explicit confirmation path.

### F. Debian/CLI/security

- [ ] Browser never receives the Android token after session submission; it is
      absent from HTML, JS, localStorage, URLs and logs.
- [ ] Debian restart requires token re-entry; Android restart makes Debian
      show unauthorized and require the new token.
- [ ] Debian UI and CLI can authenticate, load/unload (registered models),
      stream chat, stop, monitor performance, upload/list/attach documents,
      and export conversations.
- [ ] `mali-ai` CLI and `MaliAIClient` work; the token is not in shell history
      or command-line arguments.
- [ ] Upload traversal/oversized bodies/CSRF/host tests pass; no stack traces
      or secrets are exposed.

### G. Reliability/security/regression

- [ ] Interrupted load/generation cleans up safely; service stop unloads
      safely.
- [ ] Malformed/oversized requests are rejected; health remains responsive
      while generating.
- [ ] M1/M2/M3 regression evidence is present in the legacy diagnostics screen
      and `/api/v1/diagnostics`; the original M3 test still passes when no M4
      model is loaded.
- [ ] The standalone APK works with the Debian web server stopped/Andronix
      closed: select/load/chat/stream/stop/settings/unload/reload/history.

## 3. Benchmark

Use the UI **Benchmark** or `mali-ai benchmark`; the policy (warm-up, fixed
prompt, 32/64/128 output lengths, repeated runs, median, configuration recorded)
is in `docs/M4_BENCHMARK.md`. A two-token generation is not a benchmark.

## 4. Honest current status

- Source/build configuration and the Debian/server tests are in this
  repository and pass locally.
- **On-device M4 inference and streaming have not been run in this
  environment.** They require the user to install the APK and perform the
  checklist above.
- CI success, M2 backend enumeration and M3's prior proof are not by themselves
  M4 inference evidence. The final report will distinguish verified items from
  items pending on-device validation.
