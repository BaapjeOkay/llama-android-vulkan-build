# Mali AI Workstation M4 — Honest Feature Table

Legend: **Working** = implemented and exercised by the build/local tests
(device validation still required for Android runtime items); **Partial** =
implemented with a documented limitation; **Unavailable** = not implemented or
not advertised. CI compile success and the M2/Vulkan probe are not proof of
on-device M4 inference.

## Android engine / runtime

| Capability | Status | Notes |
| --- | --- | --- |
| Persistent model load/unload without rebuilding llama.cpp | Working (build) / device validation pending | Reuses pinned b11913 Android libraries. |
| Explicit Mali-G615 MC2 Vulkan device selection | Working (build) / device validation pending | Matches device by registry/name/description; reports missing Vulkan. |
| Actual GPU layer reporting (requested vs actual, repeating/output/CPU) | Working (build) / device validation pending | Loader denominator is total layers + output layer. |
| NGL user control (0..layers+1, presets, recommended heuristic) | Working (build) / device validation pending | CPU-only is explicit; reload required for changes. |
| Explicit CPU-only mode | Working (build) / device validation pending | Empty device list + no KQV/op offload; never reported as GPU. |
| SAF model selection + metadata inspection | Working (build) / device validation pending | URI permission persisted; no storage permission. |
| Model registry, metadata, per-model settings | Working | SharedPreferences; legacy M3 selection migrated. |
| Short/long text generation, greedy and sampling | Working (build) / device validation pending | Greedy at temperature 0; top-k/p/min-p/temp/penalty/seed. |
| Context reset | Working (build) | Per-request KV clear plus explicit reset endpoint. |
| Cancel generation and next request | Working (build) / device validation pending | Native atomic, token-boundary unwind; no use-after-free. |
| Streaming incremental token output | Working (build) / device validation pending | SSE; UTF-8 boundary handled; stop-sequence holdback. |
| Temporary streaming metrics (TTFT, prompt/generation t/s) | Working (build) / device validation pending | Live rolling view separated from final average. |
| Stop service / unload safe cleanup | Working (build) | Ordered shutdown; waits for in-flight work. |
| Auth API, rate limits, body/field validation | Working (build) | Bearer/constant-time; structured errors. |
| Standalone Android UI | **Partial** | Packaged offline WebView UI served by the app's own loopback API; not a pure Android-Views implementation. Works without Debian/internet. |
| Android-side document attachments | Partial | Plain-text file attachment only; PDF/retrieval is Debian-side. |
| OpenAI-compatible full API | **Partial** | Documented text-only subset; unsupported fields/vision rejected. |
| Vision/audio/embeddings/reranking | **Unavailable** | Capability interfaces reserved; not advertised or claimed. |
| Automatic model load on service start | **Unavailable by design** | Requires explicit user load; service restart does not auto-load. |
| Prefix KV-cache reuse | **Unavailable** | Full history is evaluated per request for correctness/cancellation safety. |

## Debian workstation / control plane

| Capability | Status | Notes |
| --- | --- | --- |
| Token held server-side; browser never receives it after submission | Working | Process memory only; not disk/logged; UI re-entry on restart. |
| Allowlisted Android proxy with SSE pass-through | Working | Tests cover auth/401/offline/streaming/allowlist. |
| Model manage/load/unload/current/metadata | Working | New SAF models must be registered on Android. |
| Chat streaming with stop/cancel and metrics | Working | Uses Android engine; SSE. |
| Document upload/list/rename/delete | Working | Streamed upload, 25 MB default, internal IDs; originals preserved. |
| Text extraction | Working | TXT/MD/CSV/TSV/JSON/LOG/HTML/XML/YAML; encoding fallback. |
| PDF page extraction | Working if pypdf vendored | Vendored pure-Python pypdf 7.4.2; otherwise marked unsupported. |
| Page-aware chunking with stable IDs/provenance | Working | Re-chunking preserves originals; page/heading metadata. |
| Retrieval with source/page provenance | Working | Deterministic local scoring; no embeddings/cloud. |
| Document-assisted chat with source display | Working | Uses selected chunks; says when none found. |
| DOCX/XLSX extraction | **Unavailable** | Explicitly marked unsupported; not pretended. |
| Scanned PDF OCR | **Unavailable** | Marked no_extractable_text; OCR is not silently run. |
| Conversation records/export (Debian) | Working | Server-side safe-ID JSON files + browser export. |
| CLI and reusable Python client | Working | Secure token entry; tested with fake Android. |
| Benchmark harness/policy | Working (harness) / device numbers pending | Warm-up, fixed prompts, 32/64/128 lengths, median; engine must be device-tested. |
| LAN exposure / cloud / external telemetry | **Unavailable by design** | Loopback only; no cloud dependency. |

## Regression / platform

| Capability | Status |
| --- | --- |
| M1 Vulkan loader/instance/device proof | Preserved |
| M2 GGML Vulkan/CPU plugins, Vulkan0/Mali enumeration | Preserved |
| M3 real model inference proof and M3 diagnostic path | Preserved; M3 test refused while M4 has a loaded model |
| M3 rollback (branch/commit/APK) | Preserved |
| Android CI compile + packaged asset/JNI checks | Enforced by workflow |
| Local Debian orchestration tests | 40 tests pass |
| On-device M4 acceptance | **Not yet run in this environment; requires user** |
| Real on-device M4 token/s, TTFT, sustained benchmark values | **Not claimed** until user runs the APK |
