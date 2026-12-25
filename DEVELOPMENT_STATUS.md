# Development checkpoint — 2026-12-26

## Device and access
- Device: Samsung Galaxy A55 5G Taiwan, SM-A5560, Xclipse 530.
- KernelSU Root verified from ADB: `uid=0(root)`.
- SELinux: `Enforcing`.
- GPU devfreq node used by the app: `/sys/class/devfreq/10e00000.sgpu`.
- KernelSU module path: `/data/adb/modules/a55_gpu_sysfs_access`.

## Latest observed state
- Installed app version: 1.3 (`com.example.perfsdkprobe`).
- App process was present during the last check.
- GPU `min_freq`: 1,025,000 kHz.
- GPU `cur_freq`: 1,025,000 kHz.
- GPU `max_freq`: 1,300,000 kHz.
- Governor: `sgpu_governor`.
- Module marker `boost.active`: present.
- Saved original minimum frequency in `base_min_freq`: 450,000 kHz.

This confirms the sysfs floor write and readback at the time of measurement. It does not prove that the GPU stays at this frequency under game load or that FPS/frame pacing improves.

## App and logging notes
- The current app uses `/system/bin/su -c`; older crash records came from earlier code that tried to execute `su` via PATH and failed with `No such file or directory`.
- The latest process exit record was a package-update stop, not an app crash.
- Android log collection was not successfully captured in this session; the exposed `logcat` command resolved to the KernelSU CLI. Use a verified Android log source next time.
- Samsung PerfSDK initialization was not verified and is not required for the current GPU sysfs control path.

## KernelSU module behavior
- `action.sh` toggles Boost ON/OFF.
- ON saves the current `min_freq`, writes 1,025,000 kHz, and verifies readback.
- OFF restores the saved value and verifies readback.
- `service.sh` attempts to restore the saved value after boot and clear the marker.
- Do not run the toggle script without checking `boost.active` first; doing so while Boost is ON will turn it OFF.

## Next session
1. Capture current app logs using a working Android log interface and inspect any fresh crash records.
2. Confirm GPU frequencies during repeatable game load, including thermal state and frequency behavior over time.
3. Run controlled Boost OFF/ON A/B tests using frame-time/FPS measurements; do not infer game performance from frequency alone.
4. Review the fixed 1,025 MHz floor for heat and power cost; design only reversible, thermal-aware control.
5. Continue investigating a supported integration point for Samsung Game Booster's native side panel. No panel integration is implemented yet.

## Scope and safety constraints
- Do not disable thermal management, GOS, or SELinux enforcement.
- Do not alter GPU max frequency, governor, voltage, or unrelated CPU/system policies as part of this prototype.
- The current prototype is a standalone control app, not a Samsung Game Booster replacement.
