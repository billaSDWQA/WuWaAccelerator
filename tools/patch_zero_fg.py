#!/usr/bin/env python3
"""Apply the fail-closed A55 hardening overlay to the pinned ZeroFG submodule."""
from __future__ import annotations
import argparse
import os
import subprocess
import sys
import tempfile
from pathlib import Path

PINNED = "866025de4823af4fa0106a2b8e0836ae33273cda"

# Each patch is (relative path, exact old text, exact new text, reason).
PATCHES = [
("app/src/main/cpp/ahb_image_bridge.cpp", """uint32_t vk_to_ahb_format(VkFormat fmt) {
    switch (fmt) {
        case VK_FORMAT_R8G8B8A8_UNORM:        return AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        case VK_FORMAT_R8G8B8_UNORM:          return AHARDWAREBUFFER_FORMAT_R8G8B8_UNORM;
        case VK_FORMAT_R5G6B5_UNORM_PACK16:   return AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM;
        case VK_FORMAT_R16G16B16A16_SFLOAT:   return AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT;
        case VK_FORMAT_A2B10G10R10_UNORM_PACK32: return AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM;
        default: return 0;
    }
}

int wrap_ahb_in_vkimage(VulkanSession &vk, AhbImage &out) {""", """uint32_t vk_to_ahb_format(VkFormat fmt) {
    switch (fmt) {
        case VK_FORMAT_R8G8B8A8_UNORM:        return AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM;
        case VK_FORMAT_R8G8B8_UNORM:          return AHARDWAREBUFFER_FORMAT_R8G8B8_UNORM;
        case VK_FORMAT_R5G6B5_UNORM_PACK16:   return AHARDWAREBUFFER_FORMAT_R5G6B5_UNORM;
        case VK_FORMAT_R16G16B16A16_SFLOAT:   return AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT;
        case VK_FORMAT_A2B10G10R10_UNORM_PACK32: return AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM;
        default: return 0;
    }
}

// Query exact AHB-backed image support before allocating or importing.
// VkAndroidHardwareBufferUsageANDROID returns the allocator usage required
// for this specific Vulkan image usage (including storage-image requirements).
bool query_ahb_image_support(
        VulkanSession &vk,
        VkFormat format,
        VkImageUsageFlags usage,
        VkImageFormatProperties2 &imageProps,
        VkExternalImageFormatProperties &externalProps,
        VkAndroidHardwareBufferUsageANDROID *ahbUsage) {
    if (vk.physicalDevice == VK_NULL_HANDLE ||
            vkGetPhysicalDeviceImageFormatProperties2 == nullptr) return false;

    const VkPhysicalDeviceExternalImageFormatInfo externalInfo{
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO,
        .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID,
    };
    const VkPhysicalDeviceImageFormatInfo2 imageInfo{
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2,
        .pNext = &externalInfo,
        .format = format,
        .type = VK_IMAGE_TYPE_2D,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = usage,
        .flags = 0,
    };
    if (ahbUsage != nullptr) {
        *ahbUsage = {};
        ahbUsage->sType = VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_USAGE_ANDROID;
    }
    externalProps = {};
    externalProps.sType = VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES;
    externalProps.pNext = ahbUsage;
    imageProps = {};
    imageProps.sType = VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2;
    imageProps.pNext = &externalProps;

    const VkResult result = vkGetPhysicalDeviceImageFormatProperties2(
        vk.physicalDevice, &imageInfo, &imageProps);
    if (result != VK_SUCCESS) {
        LOGW("AHB format query failed format=%d usage=0x%x result=%d",
             static_cast<int>(format), static_cast<unsigned>(usage), static_cast<int>(result));
        return false;
    }
    return (externalProps.externalMemoryProperties.externalMemoryFeatures &
            VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT) != 0;
}

int wrap_ahb_in_vkimage(VulkanSession &vk, AhbImage &out) {""", "Add the Vulkan AHB external-image capability and optimal-usage query"),
("app/src/main/cpp/ahb_image_bridge.cpp", """int wrap_ahb_in_vkimage(VulkanSession &vk, AhbImage &out) {
    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(out.ahb, &desc);""", """int wrap_ahb_in_vkimage(VulkanSession &vk, AhbImage &out) {
    if (out.ahb == nullptr) return kErrAhbAllocate;
    AHardwareBuffer_Desc desc{};
    AHardwareBuffer_describe(out.ahb, &desc);
    if (desc.width == 0 || desc.height == 0 || desc.layers != 1) {
        LOGE("Invalid AHB descriptor %ux%u layers=%u", desc.width, desc.height, desc.layers);
        return kErrAhbProperties;
    }""", "Reject invalid AHardwareBuffer descriptors"),
("app/src/main/cpp/ahb_image_bridge.cpp", """    // Pick the Vulkan format. The driver may report VK_FORMAT_UNDEFINED for
    // AHBs whose pixel layout isn't natively expressible (typically YCbCr
    // camera/video buffers). For those we'd need a VkSamplerYcbcrConversion
    // and the externalFormat path — that's not currently wired, so refuse
    // and let the caller decide what to do.
    VkFormat effectiveFormat = fmtProps.format;
    if (effectiveFormat == VK_FORMAT_UNDEFINED) {
        if (out.format != VK_FORMAT_UNDEFINED) {
            // Caller-allocated buffer: trust the format we asked AHardwareBuffer_allocate
            // for. Some drivers leave fmtProps.format UNDEFINED even for plain RGBA.
            effectiveFormat = out.format;
        } else {
            LOGE("AHB has no Vulkan format and no caller hint (externalFormat=0x%llx) — YCbCr path not implemented",
                 (unsigned long long)fmtProps.externalFormat);
            return kErrAhbImageCreate;
        }
    }""", """    // This pipeline does not implement sampler YCbCr conversion. Never
    // reinterpret an external-format buffer as RGBA because of a caller hint.
    if (fmtProps.externalFormat != 0) {
        LOGE("AHB externalFormat=0x%llx is unsupported", (unsigned long long)fmtProps.externalFormat);
        return kErrAhbImageCreate;
    }
    VkFormat effectiveFormat = fmtProps.format;
    if (effectiveFormat == VK_FORMAT_UNDEFINED) effectiveFormat = out.format;
    if (effectiveFormat == VK_FORMAT_UNDEFINED ||
            (out.format != VK_FORMAT_UNDEFINED && effectiveFormat != out.format)) {
        LOGE("AHB Vulkan format mismatch: driver=%d hint=%d",
             static_cast<int>(fmtProps.format), static_cast<int>(out.format));
        return kErrAhbImageCreate;
    }

    // External capture buffers are only copied from. Do not impose STORAGE
    // or TRANSFER_DST requirements on buffers allocated by SurfaceFlinger.
    const VkImageUsageFlags imageUsage = out.ownsAhb
        ? (VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT |
           VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)
        : VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    VkImageFormatProperties2 imageProps{};
    VkExternalImageFormatProperties externalProps{};
    VkAndroidHardwareBufferUsageANDROID optimalAhbUsage{};
    if (!query_ahb_image_support(
            vk, effectiveFormat, imageUsage, imageProps, externalProps,
            out.ownsAhb ? &optimalAhbUsage : nullptr)) {
        LOGE("AHB format/usage is not importable: format=%d usage=0x%x",
             static_cast<int>(effectiveFormat), static_cast<unsigned>(imageUsage));
        return kErrAhbImageCreate;
    }
    const auto &limits = imageProps.imageFormatProperties;
    if (desc.width > limits.maxExtent.width || desc.height > limits.maxExtent.height ||
            limits.maxMipLevels < 1 || limits.maxArrayLayers < 1 ||
            (limits.sampleCounts & VK_SAMPLE_COUNT_1_BIT) == 0) {
        LOGE("AHB dimensions/sample count exceed Vulkan image limits");
        return kErrAhbImageCreate;
    }
    if (out.ownsAhb) {
        const uint64_t requiredUsage = optimalAhbUsage.androidHardwareBufferUsage;
        if (requiredUsage == 0 ||
                ((imageUsage & VK_IMAGE_USAGE_STORAGE_BIT) != 0 &&
                 (requiredUsage & AHARDWAREBUFFER_USAGE_GPU_DATA_BUFFER) == 0) ||
                (desc.usage & requiredUsage) != requiredUsage) {
            LOGE("AHB usage 0x%llx does not satisfy Vulkan usage 0x%llx",
                 (unsigned long long)desc.usage, (unsigned long long)requiredUsage);
            return kErrAhbProperties;
        }
    } else {
        constexpr uint64_t gpuUsageMask =
            AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE |
            AHARDWAREBUFFER_USAGE_GPU_FRAMEBUFFER |
            AHARDWAREBUFFER_USAGE_GPU_DATA_BUFFER;
        if ((desc.usage & gpuUsageMask) == 0) {
            LOGE("Imported capture AHB has no GPU usage flag: 0x%llx",
                 (unsigned long long)desc.usage);
            return kErrAhbProperties;
        }
    }""", "Validate format, importability, dimensions and per-buffer usage"),
("app/src/main/cpp/ahb_image_bridge.cpp", """.usage = VK_IMAGE_USAGE_SAMPLED_BIT
               | VK_IMAGE_USAGE_STORAGE_BIT
               | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
               | VK_IMAGE_USAGE_TRANSFER_DST_BIT,""", """.usage = imageUsage,""", "Use only TRANSFER_SRC for imported capture buffers"),
("app/src/main/cpp/ahb_image_bridge.cpp", """    // CPU_READ_OFTEN (instead of RARELY) tells the driver we will lock these
    // AHBs frequently for CPU read — true on Adreno because blitOutputToWindow
    // locks every output AHB ~30-90 times/sec to memcpy into the overlay
    // ANativeWindow. With RARELY, each AHardwareBuffer_lock incurs a heavy
    // GPU→CPU cache flush; with OFTEN the driver picks a CPU-cached layout
    // and the lock cost drops by an order of magnitude. Tradeoff: GPU writes
    // through this memory may use a less optimal cache hierarchy, but for
    // our access pattern (one vkCmdCopyImage / vkCmdBlitImage per frame
    // followed by a CPU read) the savings outweigh the GPU-side cost.
    // On the WSI GPU-only path, avoid CPU_READ_OFTEN so Adreno/Mali can keep
    // UBWC/AFBC compression and GPU-optimal tiling; CPU_READ_RARELY still allows
    // a safe CPU blit fallback if swapchain creation fails.
    const uint64_t cpuReadUsage = vk.hasSwapchain
        ? AHARDWAREBUFFER_USAGE_CPU_READ_RARELY
        : AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN;
    AHardwareBuffer_Desc desc{
        .width = w,
        .height = h,
        .layers = 1,
        .format = ahbFormat,
        .usage = AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE
               | AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT
               | cpuReadUsage,
        .stride = 0,
        .rfu0 = 0,
        .rfu1 = 0,
    };
    if (AHardwareBuffer_allocate(&desc, &out.ahb) != 0 || out.ahb == nullptr) {
        LOGE("AHardwareBuffer_allocate(%ux%u, fmt=%u) failed", w, h, ahbFormat);
        return kErrAhbAllocate;
    }""", """    const VkImageUsageFlags imageUsage =
        VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT |
        VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    VkImageFormatProperties2 imageProps{};
    VkExternalImageFormatProperties externalProps{};
    VkAndroidHardwareBufferUsageANDROID optimalAhbUsage{};
    if (!query_ahb_image_support(
            vk, fmt, imageUsage, imageProps, externalProps, &optimalAhbUsage)) {
        LOGE("Vulkan does not support AHB allocation for format=%d usage=0x%x",
             static_cast<int>(fmt), static_cast<unsigned>(imageUsage));
        return kErrAhbAllocate;
    }
    const uint64_t gpuUsage = optimalAhbUsage.androidHardwareBufferUsage;
    if (gpuUsage == 0 ||
            (gpuUsage & AHARDWAREBUFFER_USAGE_GPU_DATA_BUFFER) == 0) {
        LOGE("AHB usage query omitted GPU_DATA_BUFFER for storage image: 0x%llx",
             (unsigned long long)gpuUsage);
        return kErrAhbAllocate;
    }

    // The A55 build uses CPU presentation until Xclipse WSI is validated.
    AHardwareBuffer_Desc desc{
        .width = w,
        .height = h,
        .layers = 1,
        .format = ahbFormat,
        .usage = gpuUsage | AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,
        .stride = 0,
        .rfu0 = 0,
        .rfu1 = 0,
    };
    if (AHardwareBuffer_allocate(&desc, &out.ahb) != 0 || out.ahb == nullptr) {
        desc.usage = gpuUsage | AHARDWAREBUFFER_USAGE_CPU_READ_RARELY;
        if (AHardwareBuffer_allocate(&desc, &out.ahb) != 0 || out.ahb == nullptr) {
            LOGE("AHardwareBuffer_allocate(%ux%u, fmt=%u, usage=0x%llx) failed",
                 w, h, ahbFormat, (unsigned long long)desc.usage);
            return kErrAhbAllocate;
        }
        LOGW("AHB allocation fell back to CPU_READ_RARELY");
    }""", "Allocate storage AHBs with Vulkan-recommended Android usage flags"),
("app/src/main/cpp/lsfg_render_loop.cpp", "constexpr bool kEnableWsiSwapchain = true;", "constexpr bool kEnableWsiSwapchain = false;", "Disable unvalidated Xclipse WSI until device-level validation"),
("app/src/main/cpp/lsfg_render_loop.cpp", """void destroySwapchain() {
    // Must drain every in-flight ring submission before touching the images
    // — the swapchain images are referenced by recorded CBs via barriers and
    // destroying them while those CBs are still executing = SIGSEGV on some
    // drivers (observed on Qualcomm). vkDeviceWaitIdle is the sledgehammer.
    if (g.vk.device != VK_NULL_HANDLE && g.vk.fn.vkDeviceWaitIdle != nullptr) {
        g.vk.fn.vkDeviceWaitIdle(g.vk.device);
    }

    if (g.vk.fn.vkDestroySemaphore != nullptr) {""", """void destroySwapchain() {
    // Avoid a device-wide stall when WSI was never created. If WSI resources
    // exist, serialize idle/destruction against all queue submissions/presents.
    const bool hasWsiResources =
        g.swap.swapchain != VK_NULL_HANDLE ||
        g.swap.surface != VK_NULL_HANDLE ||
        !g.swap.acquireSems.empty() ||
        !g.swap.renderSems.empty();
    std::unique_lock<std::mutex> queueLock(g.queueMu, std::defer_lock);
    if (hasWsiResources) {
        queueLock.lock();
        if (g.vk.device != VK_NULL_HANDLE && g.vk.fn.vkDeviceWaitIdle != nullptr) {
            const VkResult idleResult = g.vk.fn.vkDeviceWaitIdle(g.vk.device);
            if (idleResult != VK_SUCCESS) {
                LOGW("vkDeviceWaitIdle before swapchain destruction returned %d",
                     static_cast<int>(idleResult));
            }
        }
    }

    if (g.vk.fn.vkDestroySemaphore != nullptr) {""", "Serialize WSI teardown and avoid unconditional vkDeviceWaitIdle"),
("app/src/main/cpp/lsfg_render_loop.cpp", """// Transition a freshly-created AHB-backed inSlot image UNDEFINED→GENERAL
// and release ownership to VK_QUEUE_FAMILY_EXTERNAL. This must be called once
// per inSlot after createAhbImage so that every subsequent copyAhbImage can
// acquire with oldLayout=GENERAL, preserving Mali AFRC state across frames.
void initInSlotImageLayout(VkImage image) {
    VkCommandBufferAllocateInfo cbai{
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = g.vk.commandPool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1,
    };
    VkCommandBuffer cb = VK_NULL_HANDLE;
    if (g.vk.fn.vkAllocateCommandBuffers(g.vk.device, &cbai, &cb) != VK_SUCCESS) {
        LOGE("initInSlotImageLayout: vkAllocateCommandBuffers failed");
        return;
    }
    const VkCommandBufferBeginInfo bi{
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    g.vk.fn.vkBeginCommandBuffer(cb, &bi);
    // Transition UNDEFINED→GENERAL and release to EXTERNAL in one barrier.
    const VkImageMemoryBarrier barrier{
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = 0,
        .dstAccessMask = 0,
        .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = image,
        .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
    };
    g.vk.fn.vkCmdPipelineBarrier(cb,
        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
        0, 0, nullptr, 0, nullptr, 1, &barrier);
    g.vk.fn.vkEndCommandBuffer(cb);
    const VkSubmitInfo si{
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount = 1,
        .pCommandBuffers = &cb,
    };
    g.vk.fn.vkQueueSubmit(g.vk.computeQueue, 1, &si, VK_NULL_HANDLE);
    g.vk.fn.vkQueueWaitIdle(g.vk.computeQueue);
    g.vk.fn.vkFreeCommandBuffers(g.vk.device, g.vk.commandPool, 1, &cb);
    LOGI("initInSlotImageLayout: image=%p initialized to GENERAL/EXTERNAL", (void*)image);
}""", """// AHardwareBuffer allocations begin under foreign/external ownership.
// Acquire each internal ring image once and keep it owned by the compute queue.
bool initInSlotImageLayout(VkImage image) {
    if (image == VK_NULL_HANDLE || g.vk.device == VK_NULL_HANDLE ||
            g.vk.computeFamilyIdx == UINT32_MAX) return false;

    VkCommandBufferAllocateInfo cbai{
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = g.vk.commandPool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1,
    };
    VkCommandBuffer cb = VK_NULL_HANDLE;
    if (g.vk.fn.vkAllocateCommandBuffers(g.vk.device, &cbai, &cb) != VK_SUCCESS) {
        LOGE("initInSlotImageLayout: vkAllocateCommandBuffers failed");
        return false;
    }
    const VkCommandBufferBeginInfo bi{
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    VkResult result = g.vk.fn.vkBeginCommandBuffer(cb, &bi);
    if (result != VK_SUCCESS) {
        g.vk.fn.vkFreeCommandBuffers(g.vk.device, g.vk.commandPool, 1, &cb);
        LOGE("initInSlotImageLayout: vkBeginCommandBuffer failed: %d", static_cast<int>(result));
        return false;
    }

    const uint32_t foreignFamily = g.vk.hasQueueFamilyForeign
        ? VK_QUEUE_FAMILY_FOREIGN_EXT : VK_QUEUE_FAMILY_EXTERNAL;
    const VkImageMemoryBarrier barrier{
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = 0,
        .dstAccessMask = 0,
        .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_GENERAL,
        .srcQueueFamilyIndex = foreignFamily,
        .dstQueueFamilyIndex = g.vk.computeFamilyIdx,
        .image = image,
        .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
    };
    g.vk.fn.vkCmdPipelineBarrier(cb,
        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        0, 0, nullptr, 0, nullptr, 1, &barrier);

    result = g.vk.fn.vkEndCommandBuffer(cb);
    if (result == VK_SUCCESS) {
        const VkSubmitInfo si{
            .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
            .commandBufferCount = 1,
            .pCommandBuffers = &cb,
        };
        std::lock_guard<std::mutex> qLock(g.queueMu);
        result = g.vk.fn.vkQueueSubmit(g.vk.computeQueue, 1, &si, VK_NULL_HANDLE);
        if (result == VK_SUCCESS) result = g.vk.fn.vkQueueWaitIdle(g.vk.computeQueue);
    }
    g.vk.fn.vkFreeCommandBuffers(g.vk.device, g.vk.commandPool, 1, &cb);
    if (result != VK_SUCCESS) {
        LOGE("initInSlotImageLayout: foreign ownership acquire failed: %d",
             static_cast<int>(result));
        return false;
    }
    return true;
}""", "Acquire initial foreign ownership and validate Vulkan command results"),
("app/src/main/cpp/lsfg_render_loop.cpp", """.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = image,
        .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
    };
    g.vk.fn.vkCmdPipelineBarrier(cb,
        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,""", """.srcQueueFamilyIndex = g.vk.hasQueueFamilyForeign
            ? VK_QUEUE_FAMILY_FOREIGN_EXT : VK_QUEUE_FAMILY_EXTERNAL,
        .dstQueueFamilyIndex = g.vk.computeFamilyIdx,
        .image = image,
        .subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1},
    };
    g.vk.fn.vkCmdPipelineBarrier(cb,
        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,""", "Acquire the GPU post-process AHB image from foreign ownership"),
("app/src/main/cpp/lsfg_render_loop.cpp", """    g.vk.fn.vkCmdPipelineBarrier(cb,
        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        0, 0, nullptr, 0, nullptr, 1, &barrier);
    if (g.vk.fn.vkEndCommandBuffer(cb) != VK_SUCCESS) return false;
    const VkSubmitInfo si{
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount = 1,
        .pCommandBuffers = &cb,
    };
    {
        std::lock_guard<std::mutex> qLock(g.queueMu);
        if (g.vk.fn.vkQueueSubmit(g.vk.computeQueue, 1, &si, fence) != VK_SUCCESS) return false;
    }
    markPresentFenceArmed(g.vk, fence);
    return g.vk.fn.vkWaitForFences(g.vk.device, 1, &fence, VK_TRUE, 500ULL * 1'000'000ULL) == VK_SUCCESS;""", """    g.vk.fn.vkCmdPipelineBarrier(cb,
        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        0, 0, nullptr, 0, nullptr, 1, &barrier);
    if (g.vk.fn.vkEndCommandBuffer(cb) != VK_SUCCESS) return false;
    const VkSubmitInfo si{
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount = 1,
        .pCommandBuffers = &cb,
    };
    {
        std::lock_guard<std::mutex> qLock(g.queueMu);
        if (g.vk.fn.vkQueueSubmit(g.vk.computeQueue, 1, &si, fence) != VK_SUCCESS) return false;
    }
    markPresentFenceArmed(g.vk, fence);
    // The caller destroys this image on failure. Never return a timeout while
    // the submitted layout/ownership transition may still be using the image.
    return g.vk.fn.vkWaitForFences(
        g.vk.device, 1, &fence, VK_TRUE, UINT64_MAX) == VK_SUCCESS;""", "Prevent destruction of an image while its init command remains in flight"),
("app/src/main/cpp/lsfg_render_loop.cpp", """void reclaimSlotIfBusy(bool isGenerated, size_t slotIndex) {
    std::unique_lock<std::mutex> lock(g.presentMu);
    auto &refCount = isGenerated ? g.outSlotRefCount[slotIndex] : g.inSlotRefCount[slotIndex];
    if (refCount == 0) return;

    // First evict any unpresented items still waiting in the queue for this slot.
    for (auto it = g.presentQueue.begin(); it != g.presentQueue.end(); ) {
        if (it->isGenerated == isGenerated && it->slotIndex == slotIndex) {
            if (refCount > 0) --refCount;
            it = g.presentQueue.erase(it);
        } else {
            ++it;
        }
    }
    if (refCount == 0) return;

    // If refCount > 0 now, presentThread is actively blitting this exact slot.
    // Wait briefly until the blit finishes (typically < 1 ms).
    g.presentCv.wait_for(lock, std::chrono::milliseconds(100), [&] {
        return refCount == 0 || g.presentStopRequested;
    });
}""", """bool reclaimSlotIfBusy(bool isGenerated, size_t slotIndex) {
    std::unique_lock<std::mutex> lock(g.presentMu);
    auto &refCount = isGenerated ? g.outSlotRefCount[slotIndex] : g.inSlotRefCount[slotIndex];
    if (refCount == 0) return true;

    for (auto it = g.presentQueue.begin(); it != g.presentQueue.end(); ) {
        if (it->isGenerated == isGenerated && it->slotIndex == slotIndex) {
            if (refCount > 0) --refCount;
            it = g.presentQueue.erase(it);
        } else {
            ++it;
        }
    }
    if (refCount == 0) return true;

    // A timeout is not permission to overwrite a slot still owned by the presenter.
    g.presentCv.wait_for(lock, std::chrono::milliseconds(100), [&] {
        return refCount == 0 || g.presentStopRequested;
    });
    return refCount == 0;
}""", "Return failure on slot-reclaim timeout instead of allowing a data race"),
("app/src/main/cpp/lsfg_render_loop.cpp", """        reclaimSlotIfBusy(false, static_cast<size_t>(newSlot));
        const bool copied = processRealFrameIntoSlot(ahb, temporaryImport, imported, newSlot);""", """        if (!reclaimSlotIfBusy(false, static_cast<size_t>(newSlot))) {
            destroyAhbImage(g.vk, temporaryImport);
            AHardwareBuffer_release(ahb);
            continue;
        }
        const bool copied = processRealFrameIntoSlot(ahb, temporaryImport, imported, newSlot);""", "Drop an input frame rather than overwrite an actively presented slot"),
("app/src/main/cpp/lsfg_render_loop.cpp", """                        reclaimSlotIfBusy(true, outIdx);
                        const bool generated = generateSingleFrame(prevSlot, newSlot, outIdx, midpointTs);""", """                        if (!reclaimSlotIfBusy(true, outIdx)) {
                            g.lateMidpointsTotal.fetch_add(1, std::memory_order_relaxed);
                            continue;
                        }
                        const bool generated = generateSingleFrame(prevSlot, newSlot, outIdx, midpointTs);""", "Skip an anime-mode output frame if its slot is still in use"),
("app/src/main/cpp/lsfg_render_loop.cpp", """                reclaimSlotIfBusy(true, outIdx);
                const bool generated = generateSingleFrame(prevSlot, newSlot, outIdx, midpointTs);""", """                if (!reclaimSlotIfBusy(true, outIdx)) {
                    g.lateMidpointsTotal.fetch_add(1, std::memory_order_relaxed);
                    continue;
                }
                const bool generated = generateSingleFrame(prevSlot, newSlot, outIdx, midpointTs);""", "Skip a normal output frame if its slot is still in use"),
("app/src/main/cpp/lsfg_render_loop.cpp", """    constexpr VkFormatFeatureFlags required =
        VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT |
        VK_FORMAT_FEATURE_BLIT_DST_BIT | VK_FORMAT_FEATURE_BLIT_SRC_BIT;""", """    constexpr VkFormatFeatureFlags required =
        VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT |
        VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT |
        VK_FORMAT_FEATURE_TRANSFER_SRC_BIT | VK_FORMAT_FEATURE_TRANSFER_DST_BIT |
        VK_FORMAT_FEATURE_BLIT_DST_BIT | VK_FORMAT_FEATURE_BLIT_SRC_BIT;""", "Check storage and transfer format support before framegen init"),
("app/src/main/cpp/lsfg_render_loop.cpp", """        initInSlotImageLayout(g.inSlot[i].image);
    }
    // Allocate a ring of output buffers so the decoupled present thread can""", """        if (!initInSlotImageLayout(g.inSlot[i].image)) {
            LOGE("initInSlotImageLayout(input %zu) failed", i);
            lock.unlock();
            shutdownRenderLoop();
            return kRenderLoopBufferAlloc;
        }
    }
    // Allocate a ring of output buffers so the decoupled present thread can""", "Fail initialization when input AHB ownership cannot be established"),
("app/src/main/cpp/lsfg_render_loop.cpp", """        initInSlotImageLayout(output.image);
        g.outputs.push_back(output);""", """        if (!initInSlotImageLayout(output.image)) {
            destroyAhbImage(g.vk, output);
            if (!g.outputs.empty()) break;
            LOGE("initInSlotImageLayout(output) failed");
            lock.unlock();
            shutdownRenderLoop();
            return kRenderLoopBufferAlloc;
        }
        g.outputs.push_back(output);""", "Fail or reduce output-ring initialization when ownership setup fails"),
("app/src/main/cpp/lsfg_jni.cpp", """#include <string>""", """#include <array>
#include <new>
#include <string>
#include <vector>""", "Add typed temporary storage for JNI long-array conversion"),
("app/src/main/cpp/lsfg_jni.cpp", """    jlong *buf = env->GetLongArrayElements(outArray, nullptr);
    if (buf == nullptr) return 0;
    static_assert(sizeof(jlong) == sizeof(int64_t), "jlong must be int64_t");
    const uint32_t written = lsfg_android::getRecentPostIntervalsNs(
        reinterpret_cast<int64_t *>(buf), static_cast<uint32_t>(cap));
    env->ReleaseLongArrayElements(outArray, buf, 0);
    return static_cast<jint>(written);""", """    if (cap > 4096) return 0;
    try {
        std::vector<int64_t> nativeValues(static_cast<size_t>(cap));
        const uint32_t written = lsfg_android::getRecentPostIntervalsNs(
            nativeValues.data(), static_cast<uint32_t>(cap));
        if (written > static_cast<uint32_t>(cap)) return 0;
        std::vector<jlong> javaValues(static_cast<size_t>(written));
        for (uint32_t i = 0; i < written; ++i) {
            javaValues[i] = static_cast<jlong>(nativeValues[i]);
        }
        if (written != 0) {
            env->SetLongArrayRegion(outArray, 0, static_cast<jsize>(written), javaValues.data());
        }
        return env->ExceptionCheck() ? 0 : static_cast<jint>(written);
    } catch (const std::bad_alloc &) {
        return 0;
    }""", "Remove strict-aliasing-unsafe JNI pointer reinterpretation"),
("app/src/main/cpp/lsfg_jni.cpp", """    jlong *buf = env->GetLongArrayElements(outArray, nullptr);
    if (buf == nullptr) return 0;
    static_assert(sizeof(jlong) == sizeof(int64_t), "jlong must be int64_t");
    const uint32_t written = lsfg_android::getProfileWindowNs(
        reinterpret_cast<int64_t *>(buf), static_cast<uint32_t>(cap));
    env->ReleaseLongArrayElements(outArray, buf, 0);
    return static_cast<jint>(written);""", """    if (cap < 6) return 0;
    std::array<int64_t, 6> nativeValues{};
    const uint32_t written = lsfg_android::getProfileWindowNs(nativeValues.data(), 6);
    if (written > nativeValues.size()) return 0;
    std::array<jlong, 6> javaValues{};
    for (uint32_t i = 0; i < written; ++i) {
        javaValues[i] = static_cast<jlong>(nativeValues[i]);
    }
    if (written != 0) {
        env->SetLongArrayRegion(outArray, 0, static_cast<jsize>(written), javaValues.data());
    }
    return env->ExceptionCheck() ? 0 : static_cast<jint>(written);""", "Use typed JNI profile-window conversion"),
("app/src/main/cpp/crash_reporter.cpp", "open(logPath.c_str(), O_WRONLY | O_TRUNC, 0644)", "open(logPath.c_str(), O_WRONLY | O_TRUNC)", "Remove unused open mode argument without O_CREAT"),
]


def replace_once(source: str, old: str, new: str, path: str, reason: str) -> str:
    if new in source:
        return source
    count = source.count(old)
    if count != 1:
        raise RuntimeError(
            f"{path}: expected one match for {reason!r}, found {count}; aborting"
        )
    return source.replace(old, new, 1)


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
    for rel, old, new, reason in PATCHES:
        try:
            target = (root / rel).resolve()
            if root not in target.parents:
                raise RuntimeError(f"Patch path escapes donor: {rel}")
            if target not in staged:
                staged[target] = target.read_text(encoding="utf-8")
            current = staged[target]
            if verify:
                if new not in current:
                    raise RuntimeError(f"{rel}: missing hardening patch: {reason}")
            else:
                updated = replace_once(current, old, new, rel, reason)
                if updated != current:
                    staged[target] = updated
                    changed.add(rel)
        except Exception as exc:
            errors.append(str(exc))

    if errors:
        raise RuntimeError("Preflight found patch conflicts; no files were changed:\n  - " + "\n  - ".join(errors))

    if not verify:
        temps: list[tuple[Path, Path]] = []
        try:
            for target, content in staged.items():
                fd, name = tempfile.mkstemp(prefix=target.name + ".wuwa-", dir=target.parent)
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
        changed = apply(donor, verify=args.verify)
    except Exception as exc:
        print(f"ZeroFG hardening failed: {exc}", file=sys.stderr)
        return 1
    if args.verify:
        print("ZeroFG A55 hardening overlay verified.")
    elif changed:
        print("Applied ZeroFG hardening patches:")
        for item in changed:
            print(f"  - {item}")
    else:
        print("ZeroFG hardening overlay already applied.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
