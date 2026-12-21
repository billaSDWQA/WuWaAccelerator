package com.example.wuwaaccelerator;

import com.example.wuwaaccelerator.IScreenCaptureCallback;

interface IAcceleratorService {
    boolean startMonitoring() = 1;
    boolean stopAndRestore() = 2;
    String getStatus() = 3;
    boolean startScreenCapture(int targetUid, int width, int height, int maxFps, IScreenCaptureCallback callback) = 4;
    boolean stopScreenCapture() = 5;
    String getScreenCaptureStatus() = 6;

    // Shizuku UserService destroy transaction (AIDL-side code).
    void destroy() = 16777114;
}
