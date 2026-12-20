# WuWaAccelerator — Frame Generation Edition

This branch replaces the previous accelerator implementation with the upstream LSFG Android frame-generation application and its Vulkan frame-generation engine.

## Source components

- `lsfg-android-app`: FrankBarretta/LSFG-Android-Application, pinned to commit b84754199823615d32d65fe33ea59481dca88dcf
- `lsfg-vk-android`: FrankBarretta/lsfg-vk-android, pinned to commit 3e89e5439a98f55d5acb003d20039426ab24e69c

Both are checked out as Git submodules. Their source and license notices remain intact; initialize them with:

```sh
git clone --recurse-submodules https://github.com/billaSDWQA/WuWaAccelerator.git
cd WuWaAccelerator
```

## Build APK

The Android Studio project is in `lsfg-android-app`. It requires JDK 17, Android SDK 35, NDK 27.0.12077973, and CMake 3.22.1.

```sh
cd lsfg-android-app
./gradlew :app:assembleDebug :app:assembleRelease
```

The APKs are produced under `lsfg-android-app/app/build/outputs/apk/`.

## Important device and runtime requirements

- This is a screen-capture plus overlay frame-generation app, not an in-process game hook. It does not require root for its MediaProjection path.
- The app requires a user-supplied, legally obtained `Lossless.dll`; the DLL is not included or redistributed.
- Vulkan support alone is insufficient. The frame-generation engine requires specific Vulkan extensions, including `VK_EXT_robustness2`. The upstream project documents verified Adreno 7xx-class devices; Xclipse 530 is not in its verified-device list. The app must be tested on the target phone before claiming compatibility.
- MediaProjection introduces capture and presentation latency. This branch does not promise zero-latency or guaranteed 2x/60 FPS output.

## Licensing

The upstream application and frame-generation engine license files are retained in their respective submodules. Review those terms before redistributing modified binaries or source.
