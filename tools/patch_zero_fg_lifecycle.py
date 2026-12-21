#!/usr/bin/env python3
"""Apply fail-closed lifecycle/backpressure hardening to the pinned ZeroFG donor."""
from __future__ import annotations
import argparse
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

from patch_zero_fg import PINNED, replace_once, apply as apply_base

RENDER = "app/src/main/cpp/lsfg_render_loop.cpp"
PATCHES = [
    (RENDER, "exact", """    struct PendingFrame {
        AHardwareBuffer *ahb = nullptr;
        Clock::time_point queuedAt{};
        int64_t captureTimestampNs = 0;
        uint64_t sequence;
        bool animeMode;
        AnimeFrameDecision animeDecision;
        std::shared_ptr<std::promise<void>> copied;
    };""", """    struct PendingFrame {
        AHardwareBuffer *ahb = nullptr;
        Clock::time_point queuedAt{};
        int64_t captureTimestampNs = 0;
        uint64_t sequence = 0;
    };""", "Remove cross-thread promise state from queued frames"),
    (RENDER, "exact", """    std::thread worker;
    std::thread presentWorker;""", """    std::thread worker;
    std::thread presentWorker;
    std::mutex shutdownMu;
    std::condition_variable shutdownCv;
    std::mutex shutdownCallMu;
    std::atomic<bool> workerExited{true};
    std::atomic<bool> presentExited{true};""", "Add bounded native thread-shutdown coordination"),
    (RENDER, "exact", """    // Protected by captureHashMu. The worker/capture side updates `lastCaptureHash`;
    // the mutex is cheap because only pushFrame (called from one thread —
    // the ImageReader listener) writes. Kept as a plain struct so the reader
    // can sample without locking if needed.
    std::mutex captureHashMu;
    uint32_t lastCaptureHash = 0;
    bool lastCaptureHashValid = false;
    bool animeMode = false;  // protected by captureHashMu""", """    // Hash/cadence state is worker-thread-owned. The UI only changes animeMode.
    uint32_t lastCaptureHash = 0;
    bool lastCaptureHashValid = false;
    std::atomic<bool> animeMode{false};""", "Move capture hash ownership to the worker thread"),
    (RENDER, "exact", """State g{};

// ImageReader recycles its buffers.""", """State g{};

struct ThreadExitSignal {
    std::atomic<bool> &exited;
    std::condition_variable &cv;
    ~ThreadExitSignal() {
        exited.store(true, std::memory_order_release);
        cv.notify_all();
    }
};

// ImageReader recycles its buffers.""", "Add reliable thread-exit notification"),
    (RENDER, "exact", """void presentThread() {
    DisplayTimingSamples displayTiming;""", """void presentThread() try {
    ThreadExitSignal exitSignal{g.presentExited, g.shutdownCv};
    DisplayTimingSamples displayTiming;""", "Signal present-thread exit on every return path"),
    (RENDER, "exact", """void workerThread() {
    CaptureImports captureImports;""", """void workerThread() try {
    ThreadExitSignal exitSignal{g.workerExited, g.shutdownCv};
    CaptureImports captureImports;""", "Signal worker-thread exit on every return path"),
    (RENDER, "exact", """}

void workerThread() try {
    ThreadExitSignal exitSignal{g.workerExited, g.shutdownCv};""", """} catch (...) {
    LOGE("presentThread aborted by an unexpected exception");
    {
        std::lock_guard<std::mutex> lock(g.presentMu);
        g.presentStopRequested = true;
    }
    g.presentCv.notify_all();
    {
        std::lock_guard<std::mutex> lock(g.mu);
        g.stopRequested = true;
    }
    g.pendingCv.notify_all();
}

void workerThread() try {
    ThreadExitSignal exitSignal{g.workerExited, g.shutdownCv};""", "Catch present-thread exceptions and stop the paired worker"),
    (RENDER, "exact", """}

int initRenderLoop(const RenderLoopConfig &cfg) {""", """} catch (...) {
    LOGE("workerThread aborted by an unexpected exception");
    {
        std::lock_guard<std::mutex> lock(g.mu);
        g.stopRequested = true;
    }
    g.pendingCv.notify_all();
    {
        std::lock_guard<std::mutex> lock(g.presentMu);
        g.presentStopRequested = true;
    }
    g.presentCv.notify_all();
}

int initRenderLoop(const RenderLoopConfig &cfg) {""", "Catch worker-thread exceptions and stop the paired presenter"),
    (RENDER, "exact", """    {
        std::lock_guard<std::mutex> hashLock(g.captureHashMu);
        g.lastCaptureHash = 0;
        g.lastCaptureHashValid = false;
        g.animeCadence.reset();
        g.animeDuplicates.store(0, std::memory_order_relaxed);
    }""", """    g.lastCaptureHash = 0;
    g.lastCaptureHashValid = false;
    g.animeCadence.reset();
    g.animeDuplicates.store(0, std::memory_order_relaxed);""", "Reset worker-owned cadence state before starting threads"),
    (RENDER, "exact", """        AHardwareBuffer *ahb = pendingFrame.ahb;
        if (ahb == nullptr) {
            pendingFrame.copied->set_value();
            continue;
        }

        AhbImage temporaryImport{};""", """        AHardwareBuffer *ahb = pendingFrame.ahb;
        if (ahb == nullptr) continue;

        const bool animeMode = g.animeMode.load(std::memory_order_relaxed);
        const bool animeModeChanged = animeMode != previousAnimeMode;
        if (animeModeChanged) {
            g.animeCadence.reset();
            g.lastCaptureHash = 0;
            g.lastCaptureHashValid = false;
            animeGrid.reset();
            havePrevCaptureTimestamp = false;
            previousAnimeMode = animeMode;
        }

        AnimeFrameDecision frameDecision{};
        bool duplicate = false;
        if (animeMode) {
            frameDecision = g.animeCadence.observe(
                captureAnimeSignature(ahb), pendingFrame.captureTimestampNs);
            if (frameDecision.duplicate) {
                g.animeDuplicates.fetch_add(1, std::memory_order_relaxed);
                duplicate = true;
            }
        } else {
            const uint32_t hash = captureContentHash(ahb);
            if (hash != 0u) {
                if (g.lastCaptureHashValid && hash == g.lastCaptureHash) {
                    duplicate = true;
                } else {
                    g.lastCaptureHash = hash;
                    g.lastCaptureHashValid = true;
                }
            }
        }
        if (duplicate) {
            AHardwareBuffer_release(ahb);
            continue;
        }
        g.uniqueCaptures.fetch_add(1, std::memory_order_relaxed);

        AhbImage temporaryImport{};""", "Move expensive capture hashing off the ImageReader callback"),
    (RENDER, "exact", """        if (!imported) {
            AHardwareBuffer_release(ahb);
            pendingFrame.copied->set_value();
            continue;
        }""", """        if (!imported) {
            AHardwareBuffer_release(ahb);
            continue;
        }""", "Remove callback completion signaling after asynchronous enqueue"),
    (RENDER, "exact", """        AHardwareBuffer_release(ahb);
        pendingFrame.copied->set_value();
        if (!copied) continue;""", """        AHardwareBuffer_release(ahb);
        if (!copied) continue;""", "Remove the worker-to-capture blocking handshake"),
    (RENDER, "exact", "const auto decision = pendingFrame.animeDecision;", "const auto decision = frameDecision;", "Use worker-owned anime cadence decisions"),
    (RENDER, "exact", "const bool validGap = pendingFrame.animeMode", "const bool validGap = animeMode", "Use atomic anime mode snapshot in the worker"),
    (RENDER, "exact", "previousAnimeMode == pendingFrame.animeMode", "!animeModeChanged", "Reset framegen continuity on anime-mode transitions"),
    (RENDER, "exact", "previousAnimeMode = pendingFrame.animeMode;", "previousAnimeMode = animeMode;", "Use worker-owned anime mode snapshot"),
    (RENDER, "exact", "if (runFramegen && pendingFrame.animeMode)", "if (runFramegen && animeMode)", "Use worker-owned anime mode snapshot"),
    (RENDER, "regex", r"void pushFrame\(AHardwareBuffer \*ahb, int64_t timestampNs\) \{.*?\n\}\n\nvoid shutdownRenderLoop\(\)", """void pushFrame(AHardwareBuffer *ahb, int64_t timestampNs) {
    if (ahb == nullptr) return;

    // Java closes its HardwareBuffer as soon as this function returns. Acquire
    // our own reference before enqueueing, then return without waiting for GPU.
    AHardwareBuffer_acquire(ahb);

    const uint32_t pushLogIndex = g.pushLogCount.load(std::memory_order_relaxed);
    if (pushLogIndex < 30) {
        AHardwareBuffer_Desc desc{};
        AHardwareBuffer_describe(ahb, &desc);
        if (g.pushLogCount.fetch_add(1, std::memory_order_relaxed) < 30) {
            LOGW("pushFrame #%u ahb=%ux%u stride=%u fmt=%u usage=0x%llx ts=%lld",
                 pushLogIndex + 1, desc.width, desc.height, desc.stride, desc.format,
                 static_cast<unsigned long long>(desc.usage),
                 static_cast<long long>(timestampNs));
        }
    }

    {
        std::lock_guard<std::mutex> lock(g.mu);
        if (!g.initialized || g.stopRequested) {
            AHardwareBuffer_release(ahb);
            return;
        }
        const int configuredDepth = g.queueDepth.load(std::memory_order_relaxed);
        const size_t maxPending = static_cast<size_t>(std::clamp(configuredDepth, 1, 8));
        // Prefer fresh frames over a stale backlog. A sequence gap is detected
        // by the worker and disables interpolation for that pair.
        while (g.pending.size() >= maxPending) {
            AHardwareBuffer_release(g.pending.front().ahb);
            g.pending.pop_front();
        }
        g.pending.push_back(State::PendingFrame{
            .ahb = ahb,
            .queuedAt = State::Clock::now(),
            .captureTimestampNs = timestampNs,
            .sequence = ++g.nextSequence,
        });
    }
    g.pendingCv.notify_one();
}

bool shutdownRenderLoop(uint32_t timeoutMs)""", "Make frame submission nonblocking and bound capture backpressure"),
    (RENDER, "regex", r"bool shutdownRenderLoop\(uint32_t timeoutMs\) \{.*?\n\}\n\nuint64_t getGeneratedFrameCount\(\)", """bool shutdownRenderLoop(uint32_t timeoutMs) {
    std::lock_guard<std::mutex> shutdownCallLock(g.shutdownCallMu);
    {
        std::lock_guard<std::mutex> lock(g.mu);
        g.stopRequested = true;
    }
    g.pendingCv.notify_all();
    {
        std::lock_guard<std::mutex> pLock(g.presentMu);
        g.presentStopRequested = true;
    }
    g.presentCv.notify_all();

    bool threadsExited = false;
    {
        std::unique_lock<std::mutex> waitLock(g.shutdownMu);
        threadsExited = g.shutdownCv.wait_for(
            waitLock, std::chrono::milliseconds(timeoutMs), [] {
                return g.workerExited.load(std::memory_order_acquire) &&
                       g.presentExited.load(std::memory_order_acquire);
            });
    }
    if (!threadsExited) {
        // Retain every Vulkan/AHB/Surface resource. A late thread must never
        // touch an object that this timeout path has destroyed.
        LOGW("Render-loop shutdown timed out after %u ms; native resources retained",
             timeoutMs);
        return false;
    }

    if (g.worker.joinable()) g.worker.join();
    if (g.presentWorker.joinable()) g.presentWorker.join();

    {
        std::lock_guard<std::mutex> pLock(g.presentMu);
        g.presentQueue.clear();
        g.inSlotRefCount.fill(0);
        g.outSlotRefCount.fill(0);
    }

    {
        std::lock_guard<std::mutex> lock(g.mu);
        for (const auto &pendingFrame : g.pending) {
            if (pendingFrame.ahb != nullptr) AHardwareBuffer_release(pendingFrame.ahb);
        }
        g.pending.clear();
        destroySwapchain();
        g.interpolator.reset();
        for (auto &view : g.frameViews) {
            if (view != VK_NULL_HANDLE) g.vk.fn.vkDestroyImageView(g.vk.device, view, nullptr);
            view = VK_NULL_HANDLE;
        }
        for (auto &o : g.outputs) destroyAhbImage(g.vk, o);
        g.outputs.clear();
        g.gpuPost.reset(g.vk);
        destroyAhbImage(g.vk, g.gpuPostImage);
        for (size_t i = 0; i < State::kInputSlotCount; ++i) destroyAhbImage(g.vk, g.inSlot[i]);

        g.npuPost.reset();
        g.cpuPost.reset();

        // Kotlin detaches the native window only after this function succeeds.
        g.swapWinW = 0;
        g.swapWinH = 0;

        destroy_session(g.vk);
        g.initialized = false;
        g.generatedFrames.store(0, std::memory_order_relaxed);
        g.postedFrames.store(0, std::memory_order_relaxed);
        g.uniqueCaptures.store(0, std::memory_order_relaxed);
        g.lastCaptureHash = 0;
        g.lastCaptureHashValid = false;
        g.animeCadence.reset();
        g.animeDuplicates.store(0, std::memory_order_relaxed);
        g.postRingHead.store(0, std::memory_order_relaxed);
        for (auto &slot : g.postRingTimestamps) {
            slot.store(0, std::memory_order_relaxed);
        }
        g.shizukuSampleTimestampNs.store(0, std::memory_order_relaxed);
        g.shizukuFrameTimeNs.store(0, std::memory_order_relaxed);
        g.shizukuPacingJitterNs.store(0, std::memory_order_relaxed);
    }
    LOGI("Render loop shut down");
    return true;
}

uint64_t getGeneratedFrameCount()""", "Add bounded shutdown and retain resources when worker threads do not exit"),
    (RENDER, "exact", """void setAnimeMode(bool enabled) {
    std::lock_guard<std::mutex> lock(g.captureHashMu);
    if (g.animeMode == enabled) return;
    g.animeMode = enabled;
    g.animeCadence.reset();
    g.lastCaptureHashValid = false;
    LOGI("Anime frame detection %s", enabled ? "enabled" : "disabled");
}""", """void setAnimeMode(bool enabled) {
    const bool previous = g.animeMode.exchange(enabled, std::memory_order_acq_rel);
    if (previous == enabled) return;
    // The worker observes the transition and resets its own cadence/hash state.
    LOGI("Anime frame detection %s", enabled ? "enabled" : "disabled");
}""", "Remove UI-thread access to worker-owned cadence state"),
    (RENDER, "exact", """    g.initialized = true;

    g.stopRequested = false;
    g.presentWorker = std::thread(presentThread);
    g.worker = std::thread(workerThread);""", """    g.initialized = true;

    g.stopRequested = false;
    {
        std::lock_guard<std::mutex> pLock(g.presentMu);
        g.presentStopRequested = false;
    }
    g.workerExited.store(true, std::memory_order_release);
    g.presentExited.store(true, std::memory_order_release);
    try {
        g.presentExited.store(false, std::memory_order_release);
        g.presentWorker = std::thread(presentThread);
        g.workerExited.store(false, std::memory_order_release);
        g.worker = std::thread(workerThread);
    } catch (...) {
        if (!g.presentWorker.joinable()) g.presentExited.store(true, std::memory_order_release);
        if (!g.worker.joinable()) g.workerExited.store(true, std::memory_order_release);
        g.stopRequested = true;
        {
            std::lock_guard<std::mutex> pLock(g.presentMu);
            g.presentStopRequested = true;
        }
        g.pendingCv.notify_all();
        g.presentCv.notify_all();
        lock.unlock();
        shutdownRenderLoop(5000);
        LOGE("Failed to start native render threads");
        return kRenderLoopSessionFailed;
    }""", "Handle partial render-thread startup without leaking native resources"),
    ("app/src/main/cpp/lsfg_render_loop.hpp", "exact", "void shutdownRenderLoop();", "bool shutdownRenderLoop(uint32_t timeoutMs = 5000);", "Expose bounded shutdown completion to JNI"),
    ("app/src/main/cpp/lsfg_jni.cpp", "exact", """extern "C" JNIEXPORT void JNICALL
Java_com_lsfg_android_session_NativeBridge_destroyContext(JNIEnv * /*env*/, jobject /*thiz*/) {
    lsfg_android::shutdownRenderLoop();
}""", """extern "C" JNIEXPORT jboolean JNICALL
Java_com_lsfg_android_session_NativeBridge_destroyContext(JNIEnv * /*env*/, jobject /*thiz*/) {
    return lsfg_android::shutdownRenderLoop(5000) ? JNI_TRUE : JNI_FALSE;
}""", "Return native shutdown success to Kotlin instead of hiding timeout"),
    ("app/src/main/cpp/android_vk_session.cpp", "exact", "#include <algorithm>\n", "#include <algorithm>\n#include <chrono>\n", "Use a monotonic deadline for Vulkan fence draining"),
    ("app/src/main/cpp/android_vk_session.cpp", "regex", r"void destroy_session\(VulkanSession &s\) \{.*?\n\}\n\n\} // namespace lsfg_android", """bool wait_session_idle(VulkanSession &s, uint32_t timeoutMs) {
    if (s.device == VK_NULL_HANDLE) return true;
    if (s.fn.vkWaitForFences == nullptr) {
        for (bool armed : s.ringFenceArmed) if (armed) return false;
        for (bool armed : s.presentFenceArmed) if (armed) return false;
        return true;
    }

    const auto deadline = std::chrono::steady_clock::now() +
                          std::chrono::milliseconds(timeoutMs);
    bool deviceLost = false;
    auto waitRing = [&](auto &fences, auto &armed) -> bool {
        for (size_t i = 0; i < fences.size(); ++i) {
            if (!armed[i] || fences[i] == VK_NULL_HANDLE) continue;
            if (deviceLost) {
                armed[i] = false;
                continue;
            }
            const auto now = std::chrono::steady_clock::now();
            if (now >= deadline) {
                LOGW("Vulkan fence drain exceeded %u ms", timeoutMs);
                return false;
            }
            const auto remainingNs =
                std::chrono::duration_cast<std::chrono::nanoseconds>(deadline - now).count();
            const VkResult result = s.fn.vkWaitForFences(
                s.device, 1, &fences[i], VK_TRUE,
                static_cast<uint64_t>(remainingNs));
            if (result == VK_SUCCESS) {
                armed[i] = false;
            } else if (result == VK_ERROR_DEVICE_LOST) {
                // A lost device cannot execute further queued work; cleanup is
                // the only remaining recovery path.
                deviceLost = true;
                armed[i] = false;
            } else {
                LOGW("Vulkan fence drain failed rc=%d", static_cast<int>(result));
                return false;
            }
        }
        return true;
    };

    if (!waitRing(s.ringFences, s.ringFenceArmed)) return false;
    if (deviceLost) {
        s.ringFenceArmed.fill(false);
        s.presentFenceArmed.fill(false);
        return true;
    }
    if (!waitRing(s.presentFences, s.presentFenceArmed)) return false;
    if (deviceLost) {
        s.ringFenceArmed.fill(false);
        s.presentFenceArmed.fill(false);
        return true;
    }
    for (bool armed : s.ringFenceArmed) if (armed) return false;
    for (bool armed : s.presentFenceArmed) if (armed) return false;
    return true;
}

bool destroy_session(VulkanSession &s) {
    if (s.device != VK_NULL_HANDLE) {
        // The owner must drain all armed fences before releasing images,
        // command pools, or the device. Never perform an unbounded device-idle
        // wait here.
        for (bool armed : s.ringFenceArmed) {
            if (armed) {
                LOGE("destroy_session refused: command fence is still armed");
                return false;
            }
        }
        for (bool armed : s.presentFenceArmed) {
            if (armed) {
                LOGE("destroy_session refused: present fence is still armed");
                return false;
            }
        }
        if (s.fn.vkDestroyFence != nullptr) {
            for (uint32_t i = 0; i < kCommandRingSize; ++i) {
                if (s.ringFences[i] != VK_NULL_HANDLE) {
                    s.fn.vkDestroyFence(s.device, s.ringFences[i], nullptr);
                    s.ringFences[i] = VK_NULL_HANDLE;
                }
                s.ringCommandBuffers[i] = VK_NULL_HANDLE;
            }
            for (uint32_t i = 0; i < kPresentRingSize; ++i) {
                if (s.presentFences[i] != VK_NULL_HANDLE) {
                    s.fn.vkDestroyFence(s.device, s.presentFences[i], nullptr);
                    s.presentFences[i] = VK_NULL_HANDLE;
                }
                s.presentCommandBuffers[i] = VK_NULL_HANDLE;
            }
        }
        if (s.commandPool != VK_NULL_HANDLE && s.fn.vkDestroyCommandPool != nullptr) {
            s.fn.vkDestroyCommandPool(s.device, s.commandPool, nullptr);
            s.commandPool = VK_NULL_HANDLE;
        }
        if (s.presentCommandPool != VK_NULL_HANDLE && s.fn.vkDestroyCommandPool != nullptr) {
            s.fn.vkDestroyCommandPool(s.device, s.presentCommandPool, nullptr);
            s.presentCommandPool = VK_NULL_HANDLE;
        }
        if (s.fn.vkDestroyDevice != nullptr) {
            s.fn.vkDestroyDevice(s.device, nullptr);
        } else {
            vkDestroyDevice(s.device, nullptr);
        }
        s.device = VK_NULL_HANDLE;
    }
    if (s.instance != VK_NULL_HANDLE) {
        vkDestroyInstance(s.instance, nullptr);
        s.instance = VK_NULL_HANDLE;
    }
    s.physicalDevice = VK_NULL_HANDLE;
    s.computeQueue = VK_NULL_HANDLE;
    s.computeFamilyIdx = UINT32_MAX;
    s.deviceUuid = 0;
    s.supportsZeroFG = false;
    s.apiVersion = VK_API_VERSION_1_0;
    s.hasQueueFamilyForeign = false;
    s.hasSwapchain = false;
    s.hasDisplayTiming = false;
    s.hasGlobalPriority = false;
    s.zerofgCaps = {};
    s.ringNext = 0;
    s.ringCommandBuffers.fill(VK_NULL_HANDLE);
    s.ringFences.fill(VK_NULL_HANDLE);
    s.ringFenceArmed.fill(false);
    s.presentRingNext = 0;
    s.presentCommandBuffers.fill(VK_NULL_HANDLE);
    s.presentFences.fill(VK_NULL_HANDLE);
    s.presentFenceArmed.fill(false);
    s.fn = {};
    return true;
}

} // namespace lsfg_android""", "Drain tracked GPU work before destroying any Vulkan resource"),
    ("app/src/main/cpp/android_vk_session.hpp", "exact", "void destroy_session(VulkanSession &s);", "bool wait_session_idle(VulkanSession &s, uint32_t timeoutMs);\nbool destroy_session(VulkanSession &s);", "Expose bounded GPU-fence drain and guarded session destruction"),
    (RENDER, "exact", """    if (g.worker.joinable()) g.worker.join();
    if (g.presentWorker.joinable()) g.presentWorker.join();

    {
        std::lock_guard<std::mutex> pLock(g.presentMu);""", """    if (g.worker.joinable()) g.worker.join();
    if (g.presentWorker.joinable()) g.presentWorker.join();

    // Drain all tracked GPU submissions before destroying AHB images, views,
    // command pools, or the Vulkan device.
    if (!wait_session_idle(g.vk, timeoutMs)) {
        LOGW("GPU fence drain timed out; all native resources retained");
        return false;
    }

    {
        std::lock_guard<std::mutex> pLock(g.presentMu);""", "Wait for GPU completion before releasing frame resources"),
    (RENDER, "exact", """        LOGE("create_session failed rc=%d", rc);
        destroy_session(g.vk);
        return kRenderLoopSessionFailed;""", """        LOGE("create_session failed rc=%d", rc);
        if (!destroy_session(g.vk)) {
            LOGE("Failed to clean up a partially created Vulkan session");
        }
        return kRenderLoopSessionFailed;""", "Check guarded Vulkan session cleanup on initialization failure"),
    (RENDER, "exact", """        destroy_session(g.vk);
        g.initialized = false;""", """        if (!destroy_session(g.vk)) {
            LOGE("Vulkan session teardown refused because GPU work is still armed");
            return false;
        }
        g.initialized = false;""", "Do not report shutdown success if Vulkan session teardown refuses"),


]

def apply(root: Path, verify: bool = False) -> list[str]:
    root = root.resolve()
    if not root.is_dir():
        raise RuntimeError(f"ZeroFG submodule not found: {root}")
    commit = subprocess.check_output(
        ["git", "-C", str(root), "rev-parse", "HEAD"],
        text=True, stderr=subprocess.STDOUT
    ).strip()
    if commit != PINNED:
        raise RuntimeError(f"Wrong donor commit: expected {PINNED}, got {commit}")

    staged: dict[Path, str] = {}
    changed: set[str] = set()
    errors: list[str] = []
    for rel, kind, old, new, reason in PATCHES:
        try:
            target = (root / rel).resolve()
            if root not in target.parents:
                raise RuntimeError(f"Patch path escapes donor: {rel}")
            if target not in staged:
                staged[target] = target.read_text(encoding="utf-8")
            current = staged[target]
            if verify:
                if new not in current:
                    raise RuntimeError(f"{rel}: missing lifecycle patch: {reason}")
            elif kind == "exact":
                updated = replace_once(current, old, new, rel, reason)
                if updated != current:
                    staged[target] = updated
                    changed.add(rel)
            else:
                updated, count = re.subn(old, new, current, count=1, flags=re.DOTALL)
                if count == 0 and new in current:
                    updated = current
                elif count != 1:
                    raise RuntimeError(f"{rel}: expected one regex match for {reason!r}, found {count}")
                if updated != current:
                    staged[target] = updated
                    changed.add(rel)
        except Exception as exc:
            errors.append(str(exc))

    if errors:
        raise RuntimeError("Lifecycle patch preflight failed; no files were changed:\n  - " + "\n  - ".join(errors))

    if not verify:
        temps: list[tuple[Path, Path]] = []
        try:
            for target, content in staged.items():
                fd, name = tempfile.mkstemp(prefix=target.name + ".wuwa-life-", dir=target.parent)
                temp = Path(name)
                with os.fdopen(fd, "w", encoding="utf-8", newline="") as handle:
                    handle.write(content)
                temps.append((temp, target))
            for temp, target in temps:
                os.replace(temp, target)
        except Exception:
            for temp, _ in temps:
                try:
                    temp.unlink(missing_ok=True)
                except OSError:
                    pass
            raise
    return sorted(changed)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--submodule", default="third_party/zeroFG-Android")
    parser.add_argument("--verify", action="store_true")
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[1]
    donor = Path(args.submodule)
    if not donor.is_absolute():
        donor = repo / donor
    try:
        if args.verify:
            apply_base(donor, verify=True)
        changed = apply(donor, verify=args.verify)
    except Exception as exc:
        print(f"ZeroFG lifecycle hardening failed: {exc}", file=sys.stderr)
        return 1
    if args.verify:
        print("ZeroFG lifecycle hardening overlay verified.")
    elif changed:
        print("Applied ZeroFG lifecycle hardening:")
        for item in changed:
            print(f"  - {item}")
    else:
        print("ZeroFG lifecycle hardening already applied.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
