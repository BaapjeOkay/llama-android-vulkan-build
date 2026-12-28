# Mali AI Workstation M4 — Benchmark Policy

## Why M3 is not a benchmark

The M3 proof generated two tokens at about 1.21 tokens/second for the prompt
"The capital of Japan is". That is valid one-shot inference evidence, but it is
not a sustained-performance measurement. M4 does not advertise that value as a
benchmark and does not hardcode a token rate.

## M4 benchmark policy

- Use a **warm-up** generation before measured runs.
- Use **fixed, documented prompts** and fixed output lengths. The supported
  preset lengths are **32, 64 and 128 tokens** where the loaded context and
  memory allow.
- Repeat the measurement (default: 3 runs) and report the **median** for:
  - prompt evaluation time and prompt tokens/second;
  - time to first token (TTFT);
  - generation time excluding prompt evaluation;
  - generation tokens/second (whole-generation average);
  - total elapsed time.
- Record the **model identity and actual runtime configuration** with every
  run: model id/name, architecture, quantization, total layers, requested and
  actual GPU layers, loader denominator, CPU-resident layers, selected device,
  context length, batch/micro-batch, threads, require-Vulkan/CPU-only mode, and
  sampling parameters.
- Do not report a two-token run as a benchmark. Do not invent timing, memory or
  thermal data.
- The benchmark is user-initiated only. There are no background benchmark
  loops. Cancel is available by cancelling the active generation.
- Phone heating, thermal throttling, other apps, memory pressure, model,
  quantization, context length, GPU offload and CPU threads all affect results.
  Treat the numbers as measurements for this device/model/configuration, not as
  a promise.

## How to run

- **Android standalone:** open **Benchmark** in the app. The UI runs the fixed
  prompt list through the same engine API, includes a warm-up, reports medians,
  and shows the configuration with the results. Keep the app and service in the
  foreground while it runs.
- **Debian workstation:** open **Benchmark** on port 8766. It uses the same
  engine through the authenticated API and records the same configuration
  fields. The benchmark is deliberately modest in length and repetitions so it
  can be cancelled and does not run indefinitely.
- **CLI:** `mali-ai benchmark` (see `docs/M4_INSTALL.md`) uses the Debian
  session and prints the model/configuration with the median results.

## Interpreting metrics

| Metric | Meaning |
| --- | --- |
| prompt tokens | tokens produced by tokenizing the full prompt (including chat template) |
| prompt eval ms | time spent evaluating the prompt |
| prompt tokens/s | prompt tokens divided by prompt evaluation time |
| TTFT | elapsed time from request start to the first streamed text |
| generation ms | time spent in the token generation loop, excluding prompt evaluation |
| generation tokens/s | generated tokens divided by generation time; `null` when zero tokens were generated |
| total elapsed ms | request start to final token/stop |
| stop reason | `eog`, `stop_sequence`, `max_tokens`, `cancelled`, `client_disconnected` or `error` |

`/api/v1/performance` exposes a live rolling view separately from the final
whole-generation average. A rolling value during generation is not the final
benchmark result.

## Honest scope

The M4 repository ships the benchmark harness and metrics plumbing. Actual
on-device benchmark numbers depend on the user running the APK against the
selected model; they are not claimed from CI or from the M2 backend probe. M1,
M2 and M3 regression evidence is preserved separately in diagnostics.
