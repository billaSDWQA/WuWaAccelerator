package com.example.wuwaaccelerator

import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.os.IBinder
import android.util.Log
import android.view.Display
import java.lang.reflect.Method

/**
 * Privileged display capture executed inside the Shizuku UserService (shell UID).
 * A UID filter is mandatory: this class never falls back to an unfiltered
 * full-display screenshot.
 */
internal class PrivilegedScreenCapture(
    width: Int,
    height: Int,
    targetUid: Int
) {
    private val captureMethod: Method
    private val captureArgs: Any
    private val getBufferMethod: Method

    init {
        require(width > 0 && height > 0) { "Invalid capture dimensions: ${width}x$height" }
        require(targetUid > 0) { "Invalid target UID: $targetUid" }

        val failures = mutableListOf<String>()
        var selected: Backend? = null
        for (className in listOf("android.window.ScreenCapture", "android.view.SurfaceControl")) {
            try {
                selected = createBackend(className, width, height, targetUid)
                Log.i(TAG, "Using privileged backend $className for uid=$targetUid")
                break
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                failures += "$className: ${cause.javaClass.simpleName}: ${cause.message}"
                Log.w(TAG, "Backend unavailable: $className", t)
            }
        }
        val backend = selected ?: throw IllegalStateException(
            "No UID-filtered screen-capture backend. " + failures.joinToString(" | ")
        )
        captureMethod = backend.capture
        captureArgs = backend.args
        getBufferMethod = backend.getBuffer
    }

    fun captureHardwareBuffer(): HardwareBuffer? {
        val shot = captureMethod.invoke(null, captureArgs) ?: return null
        return getBufferMethod.invoke(shot) as? HardwareBuffer
    }

    private fun createBackend(className: String, width: Int, height: Int, uid: Int): Backend {
        val captureClass = Class.forName(className)
        val builderClass = Class.forName("$className\$DisplayCaptureArgs\$Builder")
        val argsClass = Class.forName("$className\$DisplayCaptureArgs")
        val screenshotClass = Class.forName("$className\$ScreenshotHardwareBuffer")

        val builder = newBuilder(className, builderClass)
        invokeRequiredSetter(builderClass, builder, "setSize", width, height)
        invokeRequiredSetter(builderClass, builder, "setPixelFormat", PixelFormat.RGBA_8888)
        if (!setUid(builderClass, builder, uid)) {
            throw NoSuchMethodException("$className Builder has no usable setUid(int|long); refusing unfiltered capture")
        }

        val build = allMethods(builderClass).firstOrNull {
            it.name == "build" && it.parameterTypes.isEmpty()
        }?.accessible() ?: throw NoSuchMethodException("$builderClass.build()")
        val args = build.invoke(builder) ?: throw IllegalStateException("build() returned null")

        val capture = allMethods(captureClass).firstOrNull {
            it.name == "captureDisplay" && it.parameterTypes.size == 1 &&
                it.parameterTypes[0].isAssignableFrom(argsClass)
        }?.accessible() ?: throw NoSuchMethodException("$className.captureDisplay(DisplayCaptureArgs)")

        val getBuffer = allMethods(screenshotClass).firstOrNull {
            it.name == "getHardwareBuffer" && it.parameterTypes.isEmpty()
        }?.accessible() ?: throw NoSuchMethodException("$screenshotClass.getHardwareBuffer()")
        return Backend(capture, args, getBuffer)
    }

    private fun newBuilder(className: String, builderClass: Class<*>): Any {
        val ctors = builderClass.declaredConstructors
        ctors.forEach { ctor ->
            runCatching {
                ctor.isAccessible = true
                val types = ctor.parameterTypes
                when {
                    types.isEmpty() -> return ctor.newInstance()
                    types.size == 1 && types[0] == Int::class.javaPrimitiveType ->
                        return ctor.newInstance(Display.DEFAULT_DISPLAY)
                    types.size == 1 && IBinder::class.java.isAssignableFrom(types[0]) ->
                        return ctor.newInstance(resolveDisplayToken())
                }
            }.onFailure { Log.w(TAG, "$className builder constructor failed", it) }
        }
        throw NoSuchMethodException("No supported DisplayCaptureArgs.Builder constructor in $className")
    }

    private fun resolveDisplayToken(): IBinder {
        runCatching {
            val cls = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val instance = cls.getMethod("getInstance").invoke(null)
            val method = allMethods(cls).firstOrNull {
                it.name == "getDisplayToken" &&
                    it.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
            }?.accessible()
            method?.invoke(instance, Display.DEFAULT_DISPLAY) as? IBinder
        }.getOrNull()?.let { return it }

        for (name in listOf("android.view.DisplayControl", "android.view.SurfaceControl")) {
            runCatching {
                val cls = Class.forName(name)
                allMethods(cls).firstOrNull {
                    it.name == "getInternalDisplayToken" && it.parameterTypes.isEmpty()
                }?.accessible()?.invoke(null) as? IBinder
            }.getOrNull()?.let { return it }
        }
        throw IllegalStateException("Could not resolve the default display token")
    }

    private fun setUid(cls: Class<*>, target: Any, uid: Int): Boolean {
        val methods = allMethods(cls).filter { it.name == "setUid" && it.parameterTypes.size == 1 }
        for (method in methods) {
            try {
                when (method.parameterTypes[0]) {
                    Int::class.javaPrimitiveType, Int::class.javaObjectType -> method.invoke(target, uid)
                    Long::class.javaPrimitiveType, Long::class.javaObjectType -> method.invoke(target, uid.toLong())
                    else -> continue
                }
                return true
            } catch (t: Throwable) {
                Log.w(TAG, "setUid via ${method.toGenericString()} failed", t)
            }
        }
        return false
    }

    private fun invokeRequiredSetter(cls: Class<*>, target: Any, name: String, vararg values: Int) {
        val method = allMethods(cls).firstOrNull { m ->
            m.name == name && m.parameterTypes.size == values.size &&
                m.parameterTypes.all {
                    it == Int::class.javaPrimitiveType || it == Int::class.javaObjectType
                }
        }?.accessible() ?: throw NoSuchMethodException(
            "${cls.name}.$name(${values.joinToString { "int" }})"
        )
        method.invoke(target, *values.map { it as Any }.toTypedArray())
    }

    private fun allMethods(cls: Class<*>): Sequence<Method> =
        (cls.methods.asSequence() + cls.declaredMethods.asSequence()).distinctBy { it.toGenericString() }

    private fun Method.accessible(): Method = apply { isAccessible = true }

    private data class Backend(val capture: Method, val args: Any, val getBuffer: Method)

    companion object { private const val TAG = "WuWaPrivilegedCapture" }
}
