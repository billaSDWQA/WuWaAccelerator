# Development checkpoint — 2026-12-26 (Prototype 1.4)

## Background lifecycle fix
- App version 1.4 adds a foreground service, `BoostKeepAliveService`, while the GPU boost marker is active.
- The service displays an ongoing notification and uses `START_STICKY`.
- Service declaration uses Android special-use foreground service type.
- Tested on SM-A5560: after pressing Home, app process and foreground service remained present.
- This test confirms Home/background survival in the observed session; it does not prove survival after force-stop, swiping away the task, reboot, or all Samsung app-management policies.

## Latest GPU-state caveat
- A subsequent read showed `min_freq=1025000`, `cur_freq=0` (GPU idle), but the module marker was absent and backup file empty.
- This is an inconsistent module bookkeeping state. Do not run the toggle script until the marker/base file and current min_freq are reconciled.
- Earlier repeated reads had shown 1025000/1025000/1300000 with marker present. Re-check before changing anything.

## Remaining
- Diagnose why the module marker/base file became inconsistent.
- Test background service under actual game switching and Samsung memory management.
- Capture valid app logs and perform Boost OFF/ON game frame-time tests.
- No Game Booster side-panel integration yet.
