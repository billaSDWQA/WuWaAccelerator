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

## Validation boundary

A successful CMake build proves compilation only. The existing Android 15
x86_64 emulator smoke test covers app startup, Shizuku, Binder/UserService,
foreground-service promotion, and basic UI. It does not prove AHardwareBuffer
import, Xclipse Vulkan compatibility, generated-frame correctness, latency,
thermal behavior, or long-duration stability on the Samsung A55.

The next hardening phase must cover asynchronous capture/backpressure, bounded
native shutdown, Kotlin Surface/lifecycle races, and state-file path safety.
The PR remains Draft until those tests and the required emulator validation
are complete. No A55 installation is requested before the emulator gate.
