# Mali AI Workstation M4 — Installation and Operation

## 1. Android APK

The M4 APK is built by GitHub Actions on branch `milestone-4-local-ai-engine`
from the existing fork. The build reuses the pinned llama.cpp b11913 Android
libraries and does not rebuild Vulkan or download a model.

The artifact is named `mali-vulkan-probe-m4-debug-apk` and contains
`mali-vulkan-probe-m4-debug.apk` plus its `.sha256`. Copy both to
`/home/gabbar/Android/Download/` (Android-visible
`/storage/emulated/0/Download/Andronix/`) after the build.

### Install / update

1. On the phone, open **Files → Downloads → Andronix**.
2. Install `mali-vulkan-probe-m4-debug.apk`.
3. If Android rejects the update because the previous M2/M3 debug APK was
   signed by a different ephemeral CI debug key, uninstall the old **Mali AI
   Workstation / Mali Vulkan Probe** app first, then install M4. The package
   name remains `com.gabbar.malivulkanprobe`; model files and the SAF-selected
   URI are not deleted by uninstalling the app, but the app will ask for the
   model again if its permission is lost.
4. Open **Mali AI Workstation**. The app starts the foreground engine service
   on launch, requests notification permission for the required foreground
   notification, and opens the standalone UI at
   `http://127.0.0.1:18080/ui/`.

### Standalone Android quick start

1. Open the app and wait for the header to show the engine online.
2. Open **Models**. Tap **Select GGUF via SAF** and choose
   `Documents/Andronix/LFM2.5-1.2B-JP-202606-Q5_K_M.gguf`.
   The app inspects GGUF metadata and registers the model.
3. Choose NGL, context, batch, micro-batch, threads and require-Vulkan flags,
   then **Load**. The first load can take several seconds while the model is
   mapped and GPU buffers are allocated.
4. Check **Runtime** for requested vs actual GPU layers, CPU-resident layers and
   the selected Mali-G615 MC2 device.
5. Open **Chat**, send a prompt, watch streamed tokens, use **Stop** to cancel,
   and check **Performance** for TTFT, prompt speed and generation speed.
6. Use **New chat**, conversation history, **Copy** and **Export** as needed.
   The conversation history is stored in the WebView's local storage in Mode A.
7. **Unload** releases the model/context/sampler/file. Changing NGL while a
   model is loaded requires an explicit unload/reload confirmation.
8. The **Diagnostics / Logs** area shows redacted M1/M2/M3 regression evidence
   and native logs. **Open legacy diagnostics** opens the M1/M2/M3 probe screen;
   the legacy M3 test is refused while the M4 engine has a loaded model.

**Persistence:** closing the Android UI does not unload the model while the
foreground service keeps running. Stopping the service unloads it. Process
death loses the model/context; the next launch reports unloaded/selected and
requires an explicit load. The model is never auto-loaded from the registry on
service start.

**Standalone scope:** the Android UI is a packaged offline WebView served by
the app's own loopback API server. It does not load the Debian dashboard or any
external resource. Android-side document attachment is plain text only; PDF,
DOCX and page-aware retrieval are Debian-workstation features.

## 2. Debian 13 workstation (optional Mode B)

The Debian server is the implementation in `debian/ai_workstation.py` in this
repository. The live entry point `/home/gabbar/AI/llama-vulkan/ai_workstation.py`
is a thin launcher for it. It listens on `127.0.0.1:8766`.

### Start / restart

```bash
# Stop the old 8766 process first if it is running.
python3 /home/gabbar/AI/llama-vulkan/ai_workstation.py
```

Then open `http://127.0.0.1:8766/` in the Debian browser. The page asks for the
**current Android session token** (shown/copied from the Android app). Submit
it once; Debian validates it against Android `/health` and keeps it only in
process memory. The browser does not receive it again. After Debian restarts,
re-enter the current Android token. After the Android service restarts, the
token changes; the UI shows an unauthorized state and asks for re-entry.

Environment variables:

| Variable | Default |
| --- | --- |
| `MALI_ANDROID_URL` | `http://127.0.0.1:18080` |
| `MALI_WORKSTATION_HOST` | `127.0.0.1` |
| `MALI_WORKSTATION_PORT` | `8766` |
| `MALI_UPLOAD_DIR` | `/home/gabbar/Android/Documents/MaliWorkstationUploads` |
| `MALI_DATA_DIR` | `/home/gabbar/AI/llama-vulkan/m4_workspace` |
| `MALI_WEB_DIR` | `<repo>/web` |
| `MALI_MAX_UPLOAD_MB` | `25` |

The server binds to loopback by default. Do not expose it to the LAN. The old
`ai_ui.py` port 8765 page is a legacy alias/redirect to the primary 8766
station; it is not a second control plane.

### Mode B workflow

1. Start the Android engine and load a model (the SAF picker must be used in
   the Android app; Debian cannot open Android's SAF UI for a new file).
2. Open the Debian station, submit the Android token, and verify **Overview**
   shows the engine online, the Mali-G615 MC2 device, and the loaded model.
3. Use **Models** to select/load/unload previously registered models and to
   choose NGL/context/thread settings. Requested vs actual values and the
   loader denominator are shown separately.
4. Use **Chat** for streamed chat. With attached files, Debian retrieves the
   top chunks, puts only those excerpts in the context, and shows the source
   file/page provenance. If no relevant chunk is found it says so.
5. Use **Documents** to upload, extract, view, reprocess, rename, delete or
   delete only the derived index. Original bytes are preserved unless the
   delete-original confirmation is used.
6. Use **Retrieval**, **Benchmark**, **Logs/Diagnostics**, **API** and
   **Settings/About** for the remaining workstation surfaces.

### CLI and Python client

The CLI is `debian/mali-ai` in the repository. It talks to the Debian server;
the Android token is entered through a secure prompt and stored in the Debian
server session, never in shell history or command-line arguments.

```bash
/home/gabbar/AI/llama-vulkan/llama-android-vulkan-build/debian/mali-ai connect
/home/gabbar/AI/llama-vulkan/llama-android-vulkan-build/debian/mali-ai status
/home/gabbar/AI/llama-vulkan/llama-android-vulkan-build/debian/mali-ai models
/home/gabbar/AI/llama-vulkan/llama-android-vulkan-build/debian/mali-ai load --gpu-layers 8
/home/gabbar/AI/llama-vulkan/llama-android-vulkan-build/debian/mali-ai chat "Explain Vulkan offloading."
/home/gabbar/AI/llama-vulkan/llama-android-vulkan-build/debian/mali-ai benchmark
/home/gabbar/AI/llama-vulkan/llama-android-vulkan-build/debian/mali-ai upload ./paper.pdf
/home/gabbar/AI/llama-vulkan/llama-android-vulkan-build/debian/mali-ai logs
```

`debian/mali_ai_client.py` provides the reusable `MaliAIClient` Python class
for StudyHub and local applications. Construct it with the Debian base URL; it
uses the server-side session (or an explicit token supplied to the constructor
for direct use). Do not pass tokens as command-line arguments.

## 3. Tests

- Local Debian orchestration tests (fake Android HTTP server, no device):
  ```bash
  cd /home/gabbar/AI/llama-vulkan/llama-android-vulkan-build
  python3 debian/tests/test_m4.py
  ```
- Shared web JavaScript syntax: `node --check web/app.js`
- Android APK: CI run builds, runs the above checks, verifies packaged libraries
  and JNI entry points, and publishes the APK + checksum.
- On-device acceptance must still be performed by the user; see
  `docs/M4_TESTS.md` and the M4 execution report. CI success is not proof of
  on-device model inference.

## 4. Rollback

M3 remains at branch `milestone-1-android-vulkan-probe`, commit
`75c71a041adb68d2b9d4e9dc0094b4626e4a4141`. The M3 APK and checksum are kept in
the shared Downloads area. The M4 branch does not rewrite or force-push M3.
M1/M2/M3 diagnostics remain reachable from the M4 Android app.
