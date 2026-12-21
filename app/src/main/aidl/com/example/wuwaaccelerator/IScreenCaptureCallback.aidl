package com.example.wuwaaccelerator;

import android.hardware.HardwareBuffer;

interface IScreenCaptureCallback {
    void onFrame(in HardwareBuffer buffer, long timestampNs);
    void onError(String message);
}
