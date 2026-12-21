package com.example.wuwaaccelerator

import android.hardware.HardwareBuffer
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lsfg.android.session.NativeBridge
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ZeroFgNativeSmokeTest {
    @Test
    fun nativeContextAndAhbSubmissionCanStopSafely() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val result = NativeBridge.initContext(
            context.cacheDir.absolutePath,
            320,
            240,
            2,
            1.0f,
            true,
            false,
            true,
            false,
            false, 0, 2, 0.0f, 0.0f, 0.0f, false,
            false, 0, 0.0f, 1.0f, 0.0f, 0.0f,
            false, 0, 0, 1.0f, 0.0f, 0.0f,
            60,
            0.125f, 4.0f, 2.0f,
            2
        )
        Log.i("ZeroFgNativeSmoke", "Native context init result=$result")

        if (result == 0) {
            val usage = HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or
                HardwareBuffer.USAGE_CPU_READ_OFTEN or
                HardwareBuffer.USAGE_CPU_WRITE_OFTEN
            val buffer = HardwareBuffer.create(
                320, 240, HardwareBuffer.RGBA_8888, 1, usage
            )
            assertNotNull("Emulator must create a test AHardwareBuffer", buffer)
            try {
                // pushFrame must acquire its own native reference and return
                // without waiting for the render worker.
                NativeBridge.pushFrame(buffer, System.nanoTime())
                Thread.sleep(100)
            } finally {
                buffer.close()
            }
        }

        assertTrue(
            "Native threads and GPU fences must finish before resources are released",
            NativeBridge.destroyContext()
        )
        NativeBridge.setOutputSurface(null, 0, 0)
        assertTrue(
            "Destroying an already stopped native context must be safe",
            NativeBridge.destroyContext()
        )
    }
}
