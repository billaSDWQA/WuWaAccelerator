# Android frame-pipeline reference audit

Date: 2026-12-22
Scope: source-level research only. This branch preserves upstream projects as pinned Git submodules; it does not merge their implementations into the application.

## Upstream revisions pinned

| Local path | Upstream | Pinned commit | Role |
|---|---|---|---|
| `reference/ZeroFG-Android` | [sos19941015/zeroFG-Andriod](https://github.com/sos19941015/zeroFG-Andriod) | `866025de4823af4fa0106a2b8e0836ae33273cda` | Rootless MediaProjection capture + Vulkan frame-generation host |
| `reference/Bloodframe` | [ducvd89/bloodframe](https://github.com/ducvd89/bloodframe) | `f4ac713aef58d9403a136e179b3b0d163d85eb66` | Native Android Vulkan frame-generation library with AHardwareBuffer / sync-file handoff |
| `reference/raw_cast` | [shiyori/raw_cast](https://github.com/shiyori/raw_cast) | `a07f206046777cfd281283c5ef820d1dc04ed48e` | ADB Shell SurfaceControl / HardwareBuffer screen-capture experiment |

The three repositories are deliberately kept as submodules rather than flattened copies. This preserves each upstream history, commit pin, and license boundary. Clone with `git clone --recurse-submodules` or run `git submodule update --init --recursive`.

## Findings from the source

### 1) ZeroFG Android: capture host, frame worker, and presenter

Important files:
- `app/src/main/java/com/lsfg/android/session/CaptureEngine.kt`
- `app/src/main/java/com/lsfg/android/session/PrivilegedScreenCapture.kt`
- `app/src/main/java/com/lsfg/android/session/ShizukuCaptureUserService.kt`
- `app/src/main/cpp/lsfg_render_loop.cpp`
- `app/src/main/cpp/android_vk_session.cpp`
- `app/src/main/cpp/ahb_image_bridge.cpp`

**Normal MediaProjection path**
- Builds an `ImageReader` at `PixelFormat.RGBA_8888`, `maxImages = 5`, and usage flags `GPU_SAMPLED_IMAGE | GPU_COLOR_OUTPUT | CPU_READ_OFTEN`.
- The image listener calls `acquireLatestImage()`, obtains `Image.hardwareBuffer`, and forwards the buffer and `Image.timestamp` to JNI.
- On API 33+, that listener waits on `Image.fence` for up to 100 ms before calling the native bridge. This is a CPU-side wait in the capture callback; it is a candidate latency/backpressure point, not a pattern to copy blindly.
- The `VirtualDisplay` is retargeted to the reader surface. The implementation specifically avoids creating a second VirtualDisplay from the same MediaProjection token on Android 14+ OEM builds.
- It closes both the HardwareBuffer wrapper and Image in a `finally`-protected callback path.

**Shizuku / privileged capture path**
- Uses Shizuku Binder permission checks, a Shizuku user service, and AIDL callbacks.
- The user service launches a capture loop and calls `PrivilegedScreenCapture.captureHardwareBuffer()`.
- That helper reflectively accesses hidden `android.window.ScreenCapture` / `android.view.SurfaceControl` APIs, builds `DisplayCaptureArgs`, applies a target-UID filter, and retrieves a `HardwareBuffer`.
- It searches display tokens through hidden `DisplayManagerGlobal`, `IDisplayManager`, `DisplayControl`, and `SurfaceControl` methods.
- The service timestamps a frame with `System.nanoTime()` after the screenshot call, forwards it over Binder, then sleeps to meet a requested period. Therefore its timestamp is capture-completion time, not the game's original Vulkan render timestamp. The screenshot call and Binder callback are synchronous work in the loop.
- This is a promising **A55 experiment** because it can use Shizuku's shell-UID service without rooting the phone, but it is still a SurfaceFlinger/display-capture path, not a Vulkan Swapchain hook. Android 17 / One UI 9 compatibility and the actual cost must be measured on the device.

**Native scheduling / ownership**
- `pushFrame()` hashes image content through `AHardwareBuffer_lock()` in the non-anime path before queuing; this is CPU work on the capture thread.
- The pending input queue is bounded (configurable depth clamped to 2..6). When full, the implementation drops the oldest pending frame to prefer freshness over presenting stale content.
- A worker imports the captured AHardwareBuffer as a Vulkan image, copies the real frame into an internally owned slot, then releases the ImageReader AHardwareBuffer before doing interpolation/presentation work.
- The producer-side `pushFrame()` waits on a promise until this source copy has completed. It does not wait for the full frame-generation/presentation path, but it is not a completely non-blocking capture callback either.
- Frame generation runs on a worker separate from `presentThread`. The presenter owns the presentation queue and does not force the capture callback to wait for each generated frame.
- The presentation queue is bounded at 16; on overflow it prefers to evict generated frames. Generated frames whose deadline has passed are discarded rather than displayed late.
- It optionally uses `VK_GOOGLE_display_timing` to schedule desired presentation time and inspect actual presentation timing. Its WSI path uses `VK_PRESENT_MODE_FIFO_KHR`; test FIFO queue depth and actual presentation timing on the target driver rather than assuming FIFO is always lowest latency.

**Important measurement lesson**
- The project's own comments explain that ImageReader callbacks can run at display refresh (for example 120 Hz) rather than the game's actual render rate, and that worker drops make callback counts misleading.
- It therefore measures unique capture content and frames actually posted to the output separately. MotionStride should likewise report source callbacks, unique source frames, accepted frames, generated frames, and presented frames as separate counters.

**Vulkan / Android APIs observed**
- Android: `MediaProjection`, `VirtualDisplay`, `ImageReader`, `Image`, `Image.getFence()`, `HardwareBuffer`, `HandlerThread`, `SystemClock`.
- Privileged path: Shizuku Binder, AIDL, `android.window.ScreenCapture`, `android.view.SurfaceControl`, `DisplayCaptureArgs`, `DisplayManagerGlobal`, `IDisplayManager`, `DisplayControl`.
- Native interop: `AHardwareBuffer_allocate/describe/acquire/release/lock/unlock`, Android HardwareBuffer Vulkan import, Vulkan queue submit / swapchain WSI, `VK_GOOGLE_display_timing`, optional `VK_KHR_global_priority`, and external memory/semaphore extensions when advertised by the device.

### 2) Bloodframe: asynchronous AHardwareBuffer + sync-file contract

Important files:
- `android/bb_lsfg.h`
- `android/bb_lsfg.cpp`
- `src/context.cpp`
- `src/mini/semaphore.cpp`
- `framegen/src/core/semaphore.cpp`
- `src/layer_android.cpp`

**Core design**
- Bloodframe is not a Vulkan Layer and does not inject into another app. It is a native library loaded by a host that deliberately integrates it.
- The host supplies real frames as `AHardwareBuffer` objects; Bloodframe creates/imports Vulkan images and gives generated frames back as AHardwareBuffers. The host retains presentation control.
- Its C API includes `bb_lsfg_init`, `bb_lsfg_create_context`, `bb_lsfg_present`, `bb_lsfg_wait`, and context/runtime teardown.
- The host passes an input sync-file FD to `bb_lsfg_present()`. When the driver's external sync-file semaphore path works, the library imports that FD as a Vulkan semaphore wait and returns output-ready FDs plus a batch-complete FD without waiting on the CPU.
- The implementation uses `VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT`, `vkImportSemaphoreFdKHR`, `vkGetSemaphoreFdKHR`, temporary semaphore imports, and Android HardwareBuffer Vulkan interop.
- Up to three batches may be in flight in the documented asynchronous path. A host can wait explicitly as a fallback/diagnostic path.

**What transfers to MotionStride**
- The sync-file ownership contract, explicit FD lifetime, import/export capability checks, and separate output-ready vs input-retirement fences are reusable ideas.
- Do not transplant the library as a drop-in replacement: it expects host integration, a host-provided Vulkan function resolver/physical device, and compatible AHardwareBuffers.
- Published hardware results are Snapdragon/Adreno 740 and 830. Xclipse 530 is not among the verified devices. Treat extension availability and actual external semaphore behavior on the A55 as unproven until tested.

### 3) raw_cast: alternative display-capture mechanism, not an internal game hook

Important files:
- `app/src/main/java/com/shiyori/raw_cast/ScreenCaptor.kt`
- `docs/zh/INTEGRATION.md`
- `docs/zh/PERFORMANCE.md`

**Capture route**
- Runs through ADB `app_process` as Shell, without installing an APK or requiring root.
- Uses reflection on non-SDK APIs: `android.window.ScreenCapture` on newer Android builds or `android.view.SurfaceControl` on older builds, `DisplayCaptureArgs.Builder`, `captureDisplay()`, and display-token helpers.
- Retrieves the screenshot HardwareBuffer and ColorSpace, then wraps it with `Bitmap.wrapHardwareBuffer()`. The tool then converts/encodes/transports pixels (Raw TCP, ADB stdout, or HTTP debug stream).
- It captures the system display after composition. It does not get the game's original Vulkan swapchain image and is not a direct zero-copy Vulkan input path.
- Its docs warn that private APIs and device restrictions can prevent capture. Its published benchmark is on a MuMu Android 12 emulator, not an A55. The README documents a maximum tested/declared SDK range below this device's SDK 37, so Android 17 behavior is not established.
- The project is useful as a comparison/diagnostic source for SurfaceControl capture, but not yet a production replacement for MotionStride's MediaProjection feed.

## Initial MotionStride audit (based on previously verified v1.9.28 build notes; source/device not re-opened in this run)

Last-known installed version: **1.9.28 (versionCode 48)**. Last-known APK: `MotionStride-1.9.28-async-producer-fence.apk`.

Known v1.9.28 changes:
- Removed CPU per-frame pixel hashing.
- Added fixed 33.333 ms timestamp admission (nominal 30 FPS).
- Passes Android Image producer fence FD into the native Vulkan input wait path instead of explicitly waiting up to 75 ms on the CPU.
- Kept Java queue depth 2 and raised WSI admission depth to 2.

**Priority issue:** the fixed 33.333 ms admission gate can discard input frames from 45/60 FPS sources. This is a proven code-path behavior from the prior v1.9.28 change notes; it does not by itself prove that the game's own render FPS falls to 30. Replace it with source-rate-aware/adaptive admission before judging throughput.

**Not yet verified in the currently installed source/device**
- Whether the ImageReader callback uses `acquireLatestImage()` or `acquireNextImage()`.
- `ImageReader.maxImages` and whether every Image/HardwareBuffer is promptly closed on success, exception, drop, and cancellation.
- Whether capture callback waits for native work or for the GPU copy to finish.
- Whether a stale frame can pass through JNI/native queues after a newer frame has arrived.
- Whether Producer Fence FD import is supported by the Samsung Xclipse 530 driver, and whether all duplicated FDs are closed exactly once on every fallback/error path.
- Whether WSI / Presenter can queue old frames, wait on fences, or overrun the display deadline.
- Whether timestamps across Android Image, JNI, and Vulkan scheduling use a consistent clock domain.

## Recommended staged adaptation plan

1. **Measure before changing:** add monotonic timestamps/counters at ImageReader callback, frame acquired, fence observed, JNI enqueue, native worker dequeue, source-copy submitted/completed, framegen submitted/completed, present queued, present submitted, and actual-present feedback when available.
2. **Remove the universal 30 FPS gate:** replace fixed 33.333 ms admission with source-cadence-aware logic. Preserve adjacent real-frame pairs when possible; when overloaded, drop stale work and record the reason.
3. **Bound every queue:** adopt a deliberate freshness policy for capture and generated-frame queues. Keep the capture path from blocking on interpolation or presentation. Release the ImageReader Image as soon as an owned/imported source buffer is safely retained.
4. **Audit sync-file handling:** check `Image.getFence()`, FD duplication/ownership/close, `vkImportSemaphoreFdKHR` support, and distinct input-retirement/output-ready fences. Fall back explicitly and report the active path.
5. **Separate worker and presenter:** borrow ZeroFG's independent worker/presenter split and deadline-aware drop policy, but avoid its 100 ms CPU wait on Image.getFence without A55 measurements.
6. **Benchmark a Shizuku SurfaceControl capture prototype:** compare it against MediaProjection on the A55. Measure screenshot-call time, callback/Binder time, delivered FPS, source game FPS, frame age, and total input-to-display latency. This is a system-capture alternative, not a Vulkan swapchain hook.
7. **Validate on Xclipse 530:** enumerate required/optional Vulkan extensions and test AHardwareBuffer import plus sync-file semaphore import/export. Adreno results from Bloodframe are not transferable proof for Xclipse.

## License notes

| Project | License note | Handling |
|---|---|---|
| ZeroFG Android | Repository declares GPL-3.0; it also incorporates/acknowledges upstream LSFG-Android and ZeroFG components with their own license terms. | Keep as a submodule; inspect every component's license before copying code. |
| Bloodframe | Core code is MIT; the optional MAKO-FG model assets are CC BY-NC 4.0. | Do not vendor model files; preserve code license and model attribution/restrictions if separately obtained. |
| raw_cast | AGPL-3.0-only. | Keep isolated as a submodule/tool; review AGPL obligations before linking, copying, or distributing a combined derivative. |

## Boundary / status

This branch is a reference workspace in `billaSDWQA/WuWaAccelerator`, not the MotionStride source repository. The connected GitHub account did not expose a MotionStride remote repository. The development PC was offline when this audit ran, so no fresh ADB query, APK hash check, runtime log inspection, or live-game measurement was performed. The MotionStride section above is an evidence-based preliminary audit from the last-known v1.9.28 change/build record, not a claim that the current phone was checked on 2026-12-22.

## Upstream source entry points

- [ZeroFG Android capture engine](https://github.com/sos19941015/zeroFG-Andriod/blob/866025de4823af4fa0106a2b8e0836ae33273cda/app/src/main/java/com/lsfg/android/session/CaptureEngine.kt)
- [ZeroFG Android privileged capture](https://github.com/sos19941015/zeroFG-Andriod/blob/866025de4823af4fa0106a2b8e0836ae33273cda/app/src/main/java/com/lsfg/android/session/PrivilegedScreenCapture.kt)
- [ZeroFG Android Shizuku user service](https://github.com/sos19941015/zeroFG-Andriod/blob/866025de4823af4fa0106a2b8e0836ae33273cda/app/src/main/java/com/lsfg/android/session/ShizukuCaptureUserService.kt)
- [ZeroFG Android native render loop](https://github.com/sos19941015/zeroFG-Andriod/blob/866025de4823af4fa0106a2b8e0836ae33273cda/app/src/main/cpp/lsfg_render_loop.cpp)
- [Bloodframe C API](https://github.com/ducvd89/bloodframe/blob/f4ac713aef58d9403a136e179b3b0d163d85eb66/android/bb_lsfg.h)
- [Bloodframe Android semaphore bridge](https://github.com/ducvd89/bloodframe/blob/f4ac713aef58d9403a136e179b3b0d163d85eb66/src/mini/semaphore.cpp)
- [raw_cast ScreenCaptor](https://github.com/shiyori/raw_cast/blob/a07f206046777cfd281283c5ef820d1dc04ed48e/app/src/main/java/com/shiyori/raw_cast/ScreenCaptor.kt)
