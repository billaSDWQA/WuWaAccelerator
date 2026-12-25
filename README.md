# A55 GPU Accelerator

KernelSU-based GPU devfreq control prototype for Samsung Galaxy A55 5G (SM-A5560, Xclipse 530).

## Current prototype

- Android app version: **1.3**
- Package: `com.example.perfsdkprobe`
- GPU devfreq node: `/sys/class/devfreq/10e00000.sgpu`
- Boost floor tested on the target device: **1,025,000 kHz (1025 MHz)**
- Reported maximum on the target firmware: **1,300,000 kHz**
- Root access is provided by KernelSU through `/system/bin/su`.

The app can read Root/SELinux/GPU status, enable the KernelSU module's GPU minimum-frequency boost, restore the saved minimum frequency, and launch the Samsung Store or global Wuthering Waves package.

## Safety boundaries

This prototype changes only GPU `min_freq`. It does **not** change GPU `max_freq`, governor, voltage, CPU policy, GOS, or thermal controls. Thermal management remains enabled.

The module saves the original minimum frequency before applying the boost and restores that saved value when toggled off. Its boot service attempts to restore the saved value and clear the boost state after a reboot.

**A successful sysfs write is not proof of higher game FPS or smoother frame pacing.** Performance must be measured in-game with repeatable A/B tests. The 1025 MHz floor may increase power use and heat; stop testing if the device becomes excessively hot or unstable.

## KernelSU module

Module directory: `a55_gpu_sysfs_access/`

- `module.prop`
- `sepolicy.rule`
- `action.sh`
- `service.sh`

The SELinux rule is limited to the `ksu` domain and the GPU sysfs file type:

```
allow ksu sysfs_gpu file { write open getattr }
```

SELinux remains Enforcing. The module is intended for the tested A55 firmware/node layout; do not assume the sysfs path or frequency table is identical on other devices or firmware.

## Build

Open this repository in Android Studio and build the `app` module. The project uses Android Gradle Plugin 9.5.1, Gradle 9.6, compile SDK 37, and Java 11 source compatibility.

## Known limitations / next work

- No verified Samsung Game Booster side-panel integration yet.
- Samsung PerfSDK initialization is not part of this working GPU sysfs path and has not been verified.
- No controlled game FPS/frame-time A/B result has been recorded yet.
- Next development target: collect reliable in-game frame-time and thermal data, then design a reversible adaptive policy rather than permanently forcing a high floor.
