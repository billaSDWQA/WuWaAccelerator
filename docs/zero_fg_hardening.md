# ZeroFG A55 Native Hardening

Status: **in progress**. This document tracks the A55-specific native hardening
overlay. It is not evidence of Xclipse 530 hardware validation.

## Pinned upstream source

- Repository: https://github.com/sos19941015/zeroFG-Andriod
- Pinned donor commit: `866025de4823af4fa0106a2b8e0836ae33273cda`
- Donor release: `v0.3.0`
- License: GPL-3.0. Keep the donor submodule, its license, and all required
  notices/source available when distributing derived binaries.

The upstream submodule remains pinned and is not edited by hand. The
repository-owned `tools/patch_zero_fg.py` overlay applies exact, fail-closed
source transformations before CMake configures the native library. It aborts
if the donor commit differs or if any expected source block is missing or
ambiguous. The resulting submodule worktree is expected to show modified files
after a build; do not commit a changed submodule gitlink as a substitute for
the patch overlay.

## Current native hardening changes

1. Query `vkGetPhysicalDeviceImageFormatProperties2` with
   `VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID` and
   `VkAndroidHardwareBufferUsageANDROID` before AHB allocation/import.
2. Use only `VK_IMAGE_USAGE_TRANSFER_SRC_BIT` for external capture buffers;
   internal storage images use the Vulkan-recommended AHB usage returned by
   the driver. Reject unsupported external formats and incompatible
   descriptors rather than guessing.
3. Acquire newly allocated AHB images from the foreign queue family to the
   compute queue before first use. Apply the same ownership rule to the GPU
   post-process image.
4. Do not reuse an input/output ring slot if the presenter still owns it after
   the bounded reclaim wait. Drop the frame instead of racing the presenter.
5. Require storage-image and transfer format features before creating the
   frame-generation context.
6. Disable Vulkan WSI swapchain output in the A55 branch until the Xclipse 530
   path is tested. Use the CPU presentation fallback for now.
7. Avoid unconditional `vkDeviceWaitIdle` when no WSI resources exist; when
   WSI resources do exist, serialize teardown with queue operations.
8. Do not return an initialization timeout while a submitted image transition
   may still be in flight and then destroy that image.
9. Copy JNI `int64_t` values into typed `jlong` storage instead of
   reinterpret-casting Java array pointers.
10. Remove the native `open()` mode-argument warning where `O_CREAT` is absent.

## Build integration

- Gradle task: `:app:applyZeroFgHardening`
- Verification task: `:app:verifyZeroFgHardening`
- Every CMake configure/build task depends on the patch task.
- Python 3 and an initialized Git submodule are required.
- Override the Python executable on systems where it is not named `python` or
  `python3`: `-PpythonExecutable=<command>`.

Run:

```bash
python3 -m unittest discover -s tools -p 'test_zero_fg_patcher.py' -v
./gradlew :app:verifyZeroFgHardening
./gradlew :app:assembleDebug :app:assembleRelease
```

The APK artifact checksum manifest uses paths relative to the artifact root and
is checked with `sha256sum -c` before upload, so the downloaded ZIP can be
verified without reconstructing the original build-directory path.

## Validation boundary

A successful CMake build proves compilation only. The Android 15 x86_64
emulator smoke test covers app startup, Shizuku, Binder/UserService,
foreground-service promotion, basic UI, and a native-context init/stop test.
When the emulator reports the frame-generation path ready, the test also
submits a test AHardwareBuffer through the JNI capture entry point. This does
not prove Xclipse 530 Vulkan compatibility, generated-frame correctness,
latency, thermal behavior, or long-duration stability on the Samsung A55.

Phase 2 moves AHardwareBuffer hashing and duplicate detection to the native
worker, makes capture submission nonblocking with a bounded drop-oldest queue,
and coalesces duplicate stop requests. Kotlin Surface changes are serialized on
background threads. Native shutdown first stops and joins both render threads,
then waits a single requested timeout window for all tracked Vulkan fences before
any AHB, image, command-pool, or device resource is released. If initialization
is still running, or either thread/fence fails to complete, the Activity retains
the native resources and exposes a retry path instead of forcing teardown.
The native session destructor refuses to destroy a device while any tracked
fence remains armed; it no longer relies on an unbounded device-idle wait.
The PR remains Draft until those tests and the required emulator validation
are complete. No A55 installation is requested before the emulator gate.
