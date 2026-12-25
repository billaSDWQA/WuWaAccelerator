# Development checkpoint — 2026-12-26 (Prototype 1.4)

## Background lifecycle fix
- App version 1.4 adds `BoostKeepAliveService`, a foreground service started whenever the GPU boost marker is active.
- The service displays an ongoing notification, uses `START_STICKY`, and is declared with Android's `specialUse` foreground-service type.
- On SM-A5560, pressing Home moved the app out of the foreground while the app process remained alive and `BoostKeepAliveService` remained `isForeground=true`, `startRequested=true`.
- This confirms the tested Home/background case. It does not guarantee survival after force-stop, reboot, or every Samsung memory-management condition.

## Verified current GPU/module state
- Root: `uid=0(root)`; SELinux remains `Enforcing`.
- GPU node: `/sys/class/devfreq/10e00000.sgpu`.
- `min_freq=1025000` kHz.
- `cur_freq=1025000` kHz on the latest idle/background check; this is an instantaneous reading.
- `max_freq=1300000` kHz; governor `sgpu_governor`.
- KernelSU module `boost.active` exists (empty marker file).
- `base_min_freq` contains `450000` kHz.
- These values are consistent: Boost is ON and the saved restore value is 450 MHz. No toggle or frequency rewrite was performed during this verification.

## Important diagnostic correction
- A prior command incorrectly reported the marker/backup as absent because the ADB/PowerShell quoting caused parts of the command to run outside the intended `su -c` context.
- Rechecking with a single correctly quoted root command confirmed UID 0, marker present, and saved base value 450000. No module-state repair was needed.

## Remaining work
1. Test background survival while switching into a game and back, and under longer Samsung memory-management intervals.
2. Capture reliable Android app logs.
3. Run controlled Boost OFF/ON game FPS and frame-time tests; frequency readback alone does not prove performance improvement.
4. Continue investigating supported integration with Samsung Game Booster's native side panel. No panel integration is implemented yet.

## Safety boundaries
- Do not disable thermal management, GOS, or SELinux enforcement.
- Do not alter GPU max frequency, governor, voltage, or unrelated CPU/system policies.
- The current app is a standalone controller, not a Game Booster replacement.
