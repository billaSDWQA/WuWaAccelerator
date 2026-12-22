# ZeroFG Android Shizuku capture path — source review

Reviewed upstream commit: `866025de4823af4fa0106a2b8e0836ae33273cda`.

## Exact source path

- `app/src/main/java/com/lsfg/android/session/ShizukuCaptureEngine.kt`
- `app/src/main/java/com/lsfg/android/session/ShizukuCaptureUserService.kt`
- `app/src/main/java/com/lsfg/android/session/PrivilegedScreenCapture.kt`
- `app/src/main/aidl/com/lsfg/android/shizuku/IShizukuCaptureService.aidl`
- `app/src/main/aidl/com/lsfg/android/shizuku/IShizukuFrameCallback.aidl`

## What it does

1. The app checks `Shizuku.pingBinder()` and `Shizuku.checkSelfPermission()`, binds a Shizuku user service, and uses AIDL to start/stop capture.
2. The service receives the target app UID, resolution, and requested FPS.
3. It creates `PrivilegedScreenCapture`, which reflectively tries `android.window.ScreenCapture` first and `android.view.SurfaceControl` second.
4. It constructs `DisplayCaptureArgs`, sets the requested size and RGBA format when those methods exist, applies a target-UID filter, and calls `captureDisplay()`.
5. It extracts `ScreenshotHardwareBuffer.getHardwareBuffer()`, then calls the app-side AIDL callback with the HardwareBuffer and a timestamp.
6. The callback interface does **not** declare `oneway`, so these Binder calls are synchronous by AIDL default. A slow receiver can therefore delay the capture loop.
7. The service timestamps after `captureHardwareBuffer()` returns using `System.nanoTime()`; it is not the game's render timestamp or the original SurfaceFlinger latch timestamp.
8. The loop measures the screenshot+callback duration and sleeps the remaining part of a requested period (FPS clamped to 15..120).

## Why it is worth testing on the A55

This is a genuine non-root *candidate* when launched under Shizuku's shell UID. It avoids the continuously running MediaProjection `VirtualDisplay -> ImageReader` stream and attempts a direct UID-filtered SurfaceControl/ScreenCapture request that yields a HardwareBuffer. It may also isolate the target app's layer from unrelated display layers.

However, it is **not** an internal Vulkan Swapchain capture:
- the capture is still performed by the Android display-composition / screenshot subsystem;
- it is a synchronous per-frame screenshot call rather than a GPU callback from the game renderer;
- reflection targets hidden/non-SDK APIs and Samsung Android 17 method/permission behavior is unknown;
- Binder transfer of each HardwareBuffer and screenshot latency may be more expensive than the MediaProjection stream;
- timestamping after screenshot completion obscures source-frame age.

## A55 benchmark needed before porting

Run the same repeatable 30/45/60 FPS test scene with MediaProjection and Shizuku capture, separately:
- game FPS with capture disabled;
- game FPS with each capture backend enabled;
- capture calls/successes per second;
- p50/p95 duration of `captureDisplay()`;
- time in Binder callbacks;
- time from screenshot return to native enqueue;
- accepted unique-frame rate, queue age, generated rate, and displayed rate;
- end-to-end latency, using a visible external high-speed camera or a controlled timestamp/photodiode method if available.

Do not compare FPS counters alone: the Shizuku code's `System.nanoTime()` is recorded after the capture call and the callback count can diverge from unique game-rendered frames.

## Porting recommendation

Treat this as an optional experimental capture backend, not the default. Add capability detection and a user-granted Shizuku path; fail closed to MediaProjection if the hidden API, UID filter, or HardwareBuffer extraction fails. Keep it isolated behind the same frame-source interface so both sources feed the existing native AHardwareBuffer pipeline. Do not add hidden-API bypasses or system permission changes to the normal app.
